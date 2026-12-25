//! Installs new versions by itself. The Docker image stays as it is: a newer binary goes to the data folder, and the
//! server goes on as that one, now and after every restart. Only binaries signed with the release key are ever run.
use crate::{env, App};
use base64ct::{Base64, Encoding};
use minisign_verify::{PublicKey, Signature};
use std::{
    fs,
    io::Read,
    os::unix::{fs::DirBuilderExt, fs::PermissionsExt, process::CommandExt},
    path::{Path, PathBuf},
    process::Command,
    sync::Arc,
    time::Duration,
};

const ADDRESS: &str = "https://app.noteheim.com/api/update";
/// The same as in desktop/tauri.conf.json.
const KEY: &str = "dW50cnVzdGVkIGNvbW1lbnQ6IG1pbmlzaWduIHB1YmxpYyBrZXk6IDNDQjY3RTIwOTM4RDFCMkIKUldRckc0MlRJSDYyUE03cjZ6azBSd0h2MTJ1RnVucjJjazVpejhBOHpXL0xoZnhUR1luRVNhejAK";
const VERSION: &str = env!("CARGO_PKG_VERSION");
/// How often a version may fail to start before the previous one goes on without it.
const TRIES: u64 = 3;
const LARGEST: u64 = 100 << 20;
/// Set for the new version, so that a binary with a wrong version in its name can't start itself forever.
const RESUMED: &str = "NOTEHEIM_RESUMED";

type Result<T> = std::result::Result<T, String>;
type Version = (u32, u32, u32);

/// Strict, because it also becomes a file name.
fn parse(v: &str) -> Option<Version> {
    let mut parts = v.split('.').map(|p| p.bytes().all(|b| b.is_ascii_digit()).then(|| p.parse().ok()).flatten());
    let version = (parts.next()??, parts.next()??, parts.next()??);
    parts.next().is_none().then_some(version)
}

fn mine() -> Version {
    parse(VERSION).expect("a version with three numbers")
}

/// Where to ask, or None when nobody should. Compose turns an `off` without quotes into `false`.
fn address() -> Option<String> {
    if env("NOTEHEIM_UPDATES").is_some_and(|v| ["off", "false", "no", "0"].contains(&v.to_lowercase().as_str())) {
        return None;
    }
    if cfg!(debug_assertions) { env("NOTEHEIM_UPDATE_URL") } else { Some(ADDRESS.into()) }
}

fn file(dir: &Path, (a, b, c): Version, end: &str) -> PathBuf {
    dir.join(format!("noteheim-{a}.{b}.{c}{end}"))
}

/// Everything that was downloaded, the newest first.
fn downloaded(dir: &Path) -> Vec<Version> {
    let names = fs::read_dir(dir).into_iter().flatten().flatten().filter_map(|f| f.file_name().into_string().ok());
    let mut all: Vec<_> = names.filter_map(|n| parse(n.strip_prefix("noteheim-")?)).collect();
    all.sort_by(|a, b| b.cmp(a));
    all
}

fn verify(content: &[u8], signature: &str) -> Result<()> {
    let key = if cfg!(debug_assertions) { env("NOTEHEIM_UPDATE_KEY") } else { None }.unwrap_or_else(|| KEY.into());
    let text = |s: &str| Base64::decode_vec(s.trim()).ok().and_then(|b| String::from_utf8(b).ok()).ok_or("the signature is damaged");
    let key = PublicKey::decode(&text(&key)?).map_err(|e| e.to_string())?;
    key.verify(content, &Signature::decode(&text(signature)?).map_err(|e| e.to_string())?, cfg!(debug_assertions)).map_err(|e| e.to_string())
}

/// Goes on as the newest version that was downloaded. Returns when this one is the newest that works. Also when updates
/// are turned off, because an older version may not understand the database anymore.
pub fn resume(data: &Path, serving: bool) {
    let dir = &data.join("update");
    for version in downloaded(dir).into_iter().take_while(|v| *v > mine()) {
        let (path, tried) = (file(dir, version, ""), file(dir, version, ".tried"));
        let name = format!("{}.{}.{}", version.0, version.1, version.2);
        let tries = fs::metadata(&tried).map_or(0, |m| m.len());
        if tries >= TRIES || env(RESUMED).as_ref() == Some(&name) {
            continue;
        }
        let checked = fs::read(&path).map_err(|e| e.to_string()).and_then(|content| {
            verify(&content, &fs::read_to_string(file(dir, version, ".sig")).map_err(|e| e.to_string())?)
        });
        if let Err(e) = checked {
            eprintln!("error: Noteheim {name} can't be used: {e}");
            remove(dir, version);
            continue;
        }
        // Deleted by the new version once it is listening.
        if serving && fs::write(&tried, vec![b'.'; tries as usize + 1]).is_err() {
            continue;
        }
        let e = Command::new(&path).args(std::env::args_os().skip(1)).env(RESUMED, &name).exec();
        eprintln!("error: Noteheim {name} can't be started: {e}");
    }
}

fn remove(dir: &Path, version: Version) {
    for end in ["", ".sig", ".tried"] {
        let _ = fs::remove_file(file(dir, version, end));
    }
}

/// This version is listening, so it works, and the ones before it are not needed anymore.
pub fn started(data: &Path) {
    let dir = &data.join("update");
    let _ = fs::remove_file(file(dir, mine(), ".tried"));
    for old in downloaded(dir).into_iter().filter(|v| *v < mine()) {
        remove(dir, old);
    }
}

/// A random number that says nothing about the server or its accounts.
fn id(dir: &Path) -> Result<String> {
    let path = dir.join("id");
    if let Ok(id) = fs::read_to_string(&path) {
        return Ok(id);
    }
    let mut b = [0; 16];
    getrandom::fill(&mut b).map_err(|e| e.to_string())?;
    b[6] = b[6] & 0x0f | 0x40;
    b[8] = b[8] & 0x3f | 0x80;
    let h = crate::auth::hex(&b);
    let id = format!("{}-{}-{}-{}-{}", &h[..8], &h[8..12], &h[12..16], &h[16..20], &h[20..]);
    fs::write(path, &id).map_err(|e| e.to_string())?;
    Ok(id)
}

#[derive(serde::Deserialize)]
struct Update {
    version: String,
    url: String,
    signature: String,
}

/// Asks for a newer version and downloads it. True when there is one to go on as.
fn fetch(dir: &Path, address: &str) -> Result<bool> {
    fs::DirBuilder::new().recursive(true).mode(0o700).create(dir).map_err(|e| e.to_string())?;
    let http = ureq::AgentBuilder::new().timeout_connect(Duration::from_secs(20)).timeout(Duration::from_secs(900)).build();
    let get = |url: &str, id: &str| {
        let request = http.get(url);
        if id.is_empty() { request } else { request.set("X-Device", id) }.call().map_err(|e| e.to_string())
    };
    let answer = get(&format!("{address}/server-{}/{VERSION}", std::env::consts::ARCH), &id(dir)?)?;
    if answer.status() == 204 {
        return Ok(false);
    }
    let update: Update = serde_json::from_reader(answer.into_reader().take(64 << 10)).map_err(|e| e.to_string())?;
    let version = parse(&update.version).filter(|v| *v > mine()).ok_or("not a newer version")?;
    let path = file(dir, version, "");
    if path.exists() {
        return Ok(true);
    }
    let part = file(dir, version, ".part");
    let mut out = fs::File::create(&part).map_err(|e| e.to_string())?;
    let written = std::io::copy(&mut get(&update.url, "")?.into_reader().take(LARGEST), &mut out)
        .and_then(|_| out.set_permissions(fs::Permissions::from_mode(0o700)))
        .and_then(|()| out.sync_all())
        .and_then(|()| fs::write(file(dir, version, ".sig"), &update.signature));
    drop(out); // a file that is open for writing can't be started
    if let Err(e) = written {
        let _ = fs::remove_file(&part);
        return Err(e.to_string());
    }
    fs::rename(part, path).map_err(|e| e.to_string())?;
    Ok(true)
}

impl App {
    /// Once a day. Not right after the start, so that a server that keeps restarting doesn't ask every time.
    pub async fn update(self: Arc<Self>) {
        let Some(address) = address() else { return };
        if !cfg!(debug_assertions) {
            tokio::time::sleep(Duration::from_secs(300)).await;
        }
        loop {
            let (dir, from) = (self.dir.join("update"), address.clone());
            match tokio::task::spawn_blocking(move || fetch(&dir, &from)).await {
                Ok(Ok(true)) => {
                    let data = self.dir.clone();
                    // With the database locked, so that no write is interrupted. Devices connect again by themselves.
                    let _ = self.run(move |_| Ok(resume(&data, true))).await;
                }
                Ok(Err(e)) => eprintln!("error: checking for updates: {e}"),
                _ => {}
            }
            tokio::time::sleep(Duration::from_secs(24 * 3600)).await;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn versions_are_numbers() {
        assert!(parse("0.10.0") > parse("0.9.9"));
        assert!(parse("1.0.0") > parse("0.99.99"));
        for bad in ["", "1", "1.2", "1.2.3.4", "1.2.x", "1.2.3/../../x", "+1.2.3", "1..3", "0.3.0.sig", "99999999999.0.0"] {
            assert_eq!(parse(bad), None, "{bad}");
        }
    }

    /// The key is one that can be read. A release with a damaged one could never be updated again.
    #[test]
    fn the_key_works() {
        let text = String::from_utf8(Base64::decode_vec(KEY).unwrap()).unwrap();
        PublicKey::decode(&text).unwrap();
    }
}
