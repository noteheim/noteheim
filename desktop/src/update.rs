//! New versions of the app. Tauri downloads and installs them, and only when they are signed with the release key.
//!
//! A new version doesn't have to be a Tauri app. For an app that replaces this one:
//! - Release it under the same platform names (see `platform`), signed with the same key (`tauri signer sign`): on macOS
//!   an .app in a .tar.gz (made with COPYFILE_DISABLE=1, or the hidden `._` files break it), on Windows an installer
//!   that replaces the old app and takes `/P /R /UPDATE /ARGS`, on Linux a package with the same name that keeps the
//!   path of the program, because that is what gets started after an update.
//! - Check like `check_update`: GET <ADDRESS>/<platform>/<version> with the id in `X-Device` answers with JSON
//!   {version, url, signature}, or with 204 when there is nothing newer.
//! - Keep using `update-id` and `updates` in the app's data folder, so the id and the switch stay as they were.
use crate::Result;
use std::{
    path::{Path, PathBuf},
    sync::Mutex,
};
use tauri::{
    utils::{config::BundleType, platform::bundle_type},
    AppHandle, Manager, State,
};
use tauri_plugin_updater::{Update, UpdaterExt};

/// Another address is only for development.
const ADDRESS: &str = match option_env!("NOTEHEIM_UPDATE_URL") {
    Some(url) => url,
    None => "https://app.noteheim.com/api/update",
};

/// What the last check has found.
#[derive(Default)]
pub struct Found(Mutex<Option<Update>>);

/// How this copy was installed, None when it wasn't.
fn platform() -> Option<String> {
    let arch = std::env::consts::ARCH;
    if cfg!(debug_assertions) {
        return None;
    }
    // Made from the .deb, so it would look like one. It is only counted: Flatpak updates it from our repository.
    if std::env::var_os("FLATPAK_ID").is_some() {
        return Some(format!("linux-{arch}-flatpak"));
    }
    match bundle_type()? {
        BundleType::Deb => Some(format!("linux-{arch}-deb")),
        BundleType::Rpm => Some(format!("linux-{arch}-rpm")),
        BundleType::Nsis => Some("windows-x86_64".into()),
        BundleType::App => Some("darwin-universal".into()),
        _ => None,
    }
}

fn turned_off(value: Option<String>) -> bool {
    value.is_some_and(|v| ["off", "false", "no", "0"].contains(&v.trim().to_lowercase().as_str()))
}

fn folder(app: &AppHandle) -> Result<PathBuf> {
    app.path().app_data_dir().map_err(|e| e.to_string())
}

/// The "Check for updates" switch. Not in the page's storage, because only a webview can read that.
fn switched_on(dir: &Path) -> bool {
    !turned_off(std::fs::read_to_string(dir.join("updates")).ok())
}

fn switch(dir: &Path, on: bool) -> Result<()> {
    std::fs::create_dir_all(dir)
        .and_then(|()| std::fs::write(dir.join("updates"), if on { "on" } else { "off" }))
        .map_err(|e| e.to_string())
}

/// If the app checks for updates. None when that can't be changed, because of `NOTEHEIM_UPDATES=off`.
#[tauri::command]
pub fn updates(app: AppHandle) -> Result<Option<bool>> {
    if turned_off(std::env::var("NOTEHEIM_UPDATES").ok()) || platform().is_none() {
        return Ok(None);
    }
    Ok(Some(switched_on(&folder(&app)?)))
}

#[tauri::command]
pub fn set_updates(app: AppHandle, on: bool) -> Result<()> {
    switch(&folder(&app)?, on)
}

/// A random number that says nothing about the device or the account.
fn id(dir: &Path) -> Result<String> {
    let path = dir.join("update-id");
    if let Ok(id) = std::fs::read_to_string(&path) {
        return Ok(id);
    }
    let id = uuid::Uuid::new_v4().to_string();
    std::fs::create_dir_all(dir).and_then(|()| std::fs::write(path, &id)).map_err(|e| e.to_string())?;
    Ok(id)
}

/// The version to update to, None when this is the newest one.
#[tauri::command]
pub async fn check_update(app: AppHandle, found: State<'_, Found>) -> Result<Option<String>> {
    let Some(platform) = platform().filter(|_| updates(app.clone()) == Ok(Some(true))) else { return Ok(None) };
    let id = id(&folder(&app)?)?;
    let address = format!("{ADDRESS}/{platform}/{}", app.package_info().version).parse().map_err(|_| "Invalid address")?;
    let check = || app.updater_builder().endpoints(vec![address])?.header("X-Device", id)?.build();
    let update = check().map_err(|e| e.to_string())?.check().await.map_err(|e| e.to_string())?;
    let version = update.as_ref().map(|u| u.version.clone());
    *found.0.lock().unwrap() = update.map(|mut u| {
        u.headers.clear(); // the download is somewhere else, where nobody needs the number
        u
    });
    Ok(version)
}

/// Not with Tauri: rpm 6 refuses packages that have no signature of their own, and ours is checked already.
fn install_rpm(file: &Path, content: &[u8]) -> Result<()> {
    std::fs::write(file, content).map_err(|e| e.to_string())?;
    let done = std::process::Command::new("pkexec").args(["rpm", "-U", "--nosignature"]).arg(file).status();
    let _ = std::fs::remove_file(file);
    if done.map_err(|e| e.to_string())?.success() { Ok(()) } else { Err("The package wasn't installed".into()) }
}

#[tauri::command]
pub async fn install_update(app: AppHandle, found: State<'_, Found>) -> Result<()> {
    let update = found.0.lock().unwrap().clone().ok_or("There is no update")?;
    // Fails when the signature is wrong.
    let content = update.download(|_, _| {}, || {}).await.map_err(|e| e.to_string())?;
    if bundle_type() == Some(BundleType::Rpm) {
        let file = folder(&app)?.join("update.rpm");
        tauri::async_runtime::spawn_blocking(move || install_rpm(&file, &content)).await.map_err(|e| e.to_string())??;
    } else {
        update.install(content).map_err(|e| e.to_string())?;
    }
    app.restart() // on Windows the installer does it
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_id_stays_the_same() {
        let dir = std::env::temp_dir().join(format!("noteheim-id-{}", std::process::id()));
        let first = id(&dir).unwrap();
        assert_eq!((first.len(), id(&dir).unwrap()), (36, first));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn the_switch_is_remembered() {
        let dir = std::env::temp_dir().join(format!("noteheim-switch-{}", std::process::id()));
        assert!(switched_on(&dir));
        for on in [false, true] {
            switch(&dir, on).unwrap();
            assert_eq!(switched_on(&dir), on);
        }
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn can_be_turned_off() {
        for off in ["off", "OFF", "false", "0"] {
            assert!(turned_off(Some(off.into())), "{off}");
        }
        assert!(!turned_off(None) && !turned_off(Some(String::new())) && !turned_off(Some("on".into())));
    }
}
