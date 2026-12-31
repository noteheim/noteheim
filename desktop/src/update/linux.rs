//! Downloads the new package and gives it to the package manager.

use super::{id, switch, switched_on, turned_off, Newer, ADDRESS};
use crate::{linux::data_dir, linux::text, Result};
use minisign_verify::{PublicKey, Signature};
use serde::Deserialize;
use std::{io::Read, path::Path, process::Command, sync::Mutex};

#[derive(Deserialize, Clone)]
struct Update {
    version: String,
    url: String,
    signature: String,
}

/// The newest release, whatever it was asked for. Update checks don't tell a Flatpak about it.
const LATEST: &str = "https://github.com/noteheim/noteheim/releases/latest/download/latest.json";

/// What the last check has found.
static FOUND: Mutex<Option<Update>> = Mutex::new(None);

/// How this copy was installed, None when it wasn't.
fn kind() -> Option<&'static str> {
    if cfg!(debug_assertions) {
        None
    } else if std::env::var_os("FLATPAK_ID").is_some() {
        Some("flatpak") // It is only counted: Flatpak updates it from our repository.
    } else {
        // Each package has the file for its own package manager.
        [("deb", "sources"), ("rpm", "repo")].into_iter().find(|(_, file)| Path::new("/usr/share/noteheim/noteheim").with_extension(file).exists()).map(|(kind, _)| kind)
    }
}

/// If the app checks for updates by itself. None when it never checks, because of `NOTEHEIM_UPDATES=off`.
pub fn updates() -> Option<bool> {
    (!turned_off(std::env::var("NOTEHEIM_UPDATES").ok()) && kind().is_some()).then(|| switched_on(&data_dir()))
}

pub fn set(on: bool) -> Result<()> {
    switch(&data_dir(), on)
}

/// The version to update to, None when this is the newest one. `by_hand` also when the app doesn't check by itself.
pub fn check(by_hand: bool) -> Result<Option<Newer>> {
    let Some(kind) = kind().filter(|_| updates().is_some_and(|on| on || by_hand)) else { return Ok(None) };
    if by_hand && kind == "flatpak" {
        let latest: serde_json::Value = serde_json::from_reader(ureq::get(LATEST).call().map_err(text)?.into_reader()).map_err(text)?;
        let version = latest["version"].as_str().ok_or("There is no version")?.to_string();
        return Ok((version != super::version()).then_some(Newer { version, install: false }));
    }
    let address = format!("{ADDRESS}/linux-{}-{kind}/{}", std::env::consts::ARCH, super::version());
    let answer = ureq::get(&address).set("X-Device", &id(&data_dir())?).call().map_err(text)?;
    let found: Option<Update> = if answer.status() == 204 { None } else { Some(serde_json::from_reader(answer.into_reader()).map_err(text)?) };
    let newer = found.as_ref().map(|u| Newer { version: u.version.clone(), install: true });
    *FOUND.lock().unwrap() = found;
    Ok(newer)
}

pub fn install() -> Result<()> {
    let update = FOUND.lock().unwrap().clone().ok_or("There is no update")?;
    let mut package = Vec::new();
    // Somewhere else, where nobody needs the number of the device.
    ureq::get(&update.url).call().map_err(text)?.into_reader().read_to_end(&mut package).map_err(text)?;
    verify(&package, &update.signature)?;
    let rpm = kind() == Some("rpm");
    let file = data_dir().join(if rpm { "update.rpm" } else { "update.deb" });
    std::fs::write(&file, package).map_err(text)?;
    // rpm 6 refuses packages that have no signature of their own, and ours is checked already.
    let how: &[&str] = if rpm { &["rpm", "-U", "--nosignature"] } else { &["apt-get", "install", "-y", "--allow-downgrades"] };
    let done = Command::new("pkexec").args(how).arg(&file).status();
    let _ = std::fs::remove_file(&file);
    if done.map_err(text)?.success() { Ok(()) } else { Err("The package wasn't installed".into()) }
}

/// Both the key and the signature are as `tauri signer` writes them: whole files of minisign, in base64.
fn verify(package: &[u8], signature: &str) -> Result<()> {
    let config: serde_json::Value = serde_json::from_str(include_str!("../../tauri.conf.json")).map_err(text)?;
    verify_with(package, signature, config["plugins"]["updater"]["pubkey"].as_str().unwrap_or_default())
}

fn verify_with(package: &[u8], signature: &str, key: &str) -> Result<()> {
    use base64::{prelude::BASE64_STANDARD, Engine};
    let read = |s: &str| BASE64_STANDARD.decode(s.trim()).map_err(text).and_then(|b| String::from_utf8(b).map_err(text));
    let key = PublicKey::decode(&read(key)?).map_err(text)?;
    key.verify(package, &Signature::decode(&read(signature)?).map_err(text)?, true).map_err(text)
}
