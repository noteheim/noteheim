//! Tauri downloads and installs the new version.

use super::{id, switch, switched_on, turned_off, Newer, ADDRESS};
use crate::Result;
use std::{path::PathBuf, sync::Mutex};
use tauri::{
    utils::{config::BundleType, platform::bundle_type},
    AppHandle, Manager, State,
};
use tauri_plugin_updater::{Update, UpdaterExt};

/// What the last check has found.
#[derive(Default)]
pub struct Found(Mutex<Option<Update>>);

/// How this copy was installed, None when it wasn't.
fn platform() -> Option<String> {
    if cfg!(debug_assertions) {
        return None;
    }
    match bundle_type()? {
        BundleType::Nsis => Some("windows-x86_64".into()),
        BundleType::App => Some("darwin-universal".into()),
        _ => None,
    }
}

fn folder(app: &AppHandle) -> Result<PathBuf> {
    app.path().app_data_dir().map_err(|e| e.to_string())
}

/// If the app checks for updates by itself. None when it never checks, because of `NOTEHEIM_UPDATES=off`.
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

/// The version to update to, None when this is the newest one. `by_hand` also when the app doesn't check by itself.
#[tauri::command]
pub async fn check_update(app: AppHandle, found: State<'_, Found>, by_hand: bool) -> Result<Option<Newer>> {
    let Some(platform) = platform().filter(|_| matches!(updates(app.clone()), Ok(Some(on)) if on || by_hand)) else { return Ok(None) };
    let id = id(&folder(&app)?)?;
    let address = format!("{ADDRESS}/{platform}/{}", app.package_info().version).parse().map_err(|_| "Invalid address")?;
    let check = || app.updater_builder().endpoints(vec![address])?.header("X-Device", id)?.build();
    let update = check().map_err(|e| e.to_string())?.check().await.map_err(|e| e.to_string())?;
    let newer = update.as_ref().map(|u| Newer { version: u.version.clone(), install: true });
    *found.0.lock().unwrap() = update.map(|mut u| {
        u.headers.clear(); // the download is somewhere else, where nobody needs the number
        u
    });
    Ok(newer)
}

#[tauri::command]
pub async fn install_update(app: AppHandle, found: State<'_, Found>) -> Result<()> {
    let update = found.0.lock().unwrap().clone().ok_or("There is no update")?;
    // Fails when the signature is wrong.
    let content = update.download(|_, _| {}, || {}).await.map_err(|e| e.to_string())?;
    update.install(content).map_err(|e| e.to_string())?;
    app.restart() // on Windows the installer does it
}
