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
use std::path::Path;

#[cfg(target_os = "linux")]
pub mod linux;
#[cfg(not(target_os = "linux"))]
pub mod tauri;

/// Another address is only for development.
const ADDRESS: &str = match option_env!("NOTEHEIM_UPDATE_URL") {
    Some(url) => url,
    None => "https://app.noteheim.com/api/update",
};

/// What the page gets when there is a newer version.
#[derive(serde::Serialize)]
pub struct Newer {
    version: String,
    /// False in a Flatpak, which is updated together with the other ones on the computer.
    install: bool,
}

/// The app has the same version as the web app in it.
#[cfg(target_os = "linux")]
pub fn version() -> &'static str {
    env!("NOTEHEIM_VERSION")
}

fn turned_off(value: Option<String>) -> bool {
    value.is_some_and(|v| ["off", "false", "no", "0"].contains(&v.trim().to_lowercase().as_str()))
}

/// The "Check for updates automatically" switch. Not in the page's storage, because only a webview can read that.
fn switched_on(dir: &Path) -> bool {
    !turned_off(std::fs::read_to_string(dir.join("updates")).ok())
}

fn switch(dir: &Path, on: bool) -> Result<()> {
    std::fs::create_dir_all(dir)
        .and_then(|()| std::fs::write(dir.join("updates"), if on { "on" } else { "off" }))
        .map_err(|e| e.to_string())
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
