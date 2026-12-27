//! Pictures of the map, and on a Mac also where it is, because its webview has no location.

use crate::Result;
use std::{
    io::Read,
    path::Path,
    time::{Duration, SystemTime},
};

const TILES: &str = "https://tile.openstreetmap.org";
/// What the rules of OpenStreetMap ask for: an app that says who it is and keeps pictures for a week.
const AGENT: &str = concat!("Noteheim/", env!("CARGO_PKG_VERSION"), " (+https://github.com/noteheim/noteheim)");
const FRESH: Duration = Duration::from_secs(7 * 24 * 3600);
const KEPT: Duration = Duration::from_secs(30 * 24 * 3600);

/// "15/18162/11333", and nothing else that could lead somewhere else on the disk or the server.
fn tile_name(path: &str) -> Option<String> {
    let parts: Vec<u32> = path.split('/').map(|n| n.parse().ok()).collect::<Option<_>>()?;
    let [z, x, y] = parts[..] else { return None };
    (z <= 19 && x < 1 << z && y < 1 << z).then(|| format!("{z}/{x}/{y}"))
}

/// An older picture is better than none when there is no internet.
pub fn tile(cache: &Path, path: &str) -> Result<Vec<u8>> {
    let name = tile_name(path).ok_or("Not a part of the map")?;
    let file = cache.join(name.replace('/', "-"));
    if age(&file).is_some_and(|a| a < FRESH) {
        return std::fs::read(&file).map_err(|e| e.to_string());
    }
    download(&name).inspect(|png| drop(std::fs::create_dir_all(cache).and_then(|()| std::fs::write(&file, png)))).or_else(|e| std::fs::read(&file).map_err(|_| e))
}

fn download(name: &str) -> Result<Vec<u8>> {
    let res = ureq::get(&format!("{TILES}/{name}.png")).set("User-Agent", AGENT).timeout(Duration::from_secs(20)).call().map_err(|e| e.to_string())?;
    let mut png = Vec::new();
    res.into_reader().take(1024 * 1024).read_to_end(&mut png).map_err(|e| e.to_string())?;
    if png.starts_with(b"\x89PNG") { Ok(png) } else { Err("Not a picture".into()) }
}

fn age(file: &Path) -> Option<Duration> {
    SystemTime::now().duration_since(file.metadata().ok()?.modified().ok()?).ok()
}

/// Where somebody has looked shouldn't stay on the disk forever.
pub fn forget_old(cache: &Path) {
    for file in std::fs::read_dir(cache).into_iter().flatten().flatten() {
        if age(&file.path()).is_some_and(|a| a > KEPT) {
            let _ = std::fs::remove_file(file.path());
        }
    }
}

#[derive(serde::Serialize)]
pub struct Fix {
    lat: f64,
    lon: f64,
    acc: f64,
}

/// The page asks again and again while it needs it, and once with `on: false`. "denied" is the only answer that waiting
/// won't change.
#[tauri::command(async)]
#[cfg(target_os = "macos")]
pub fn locate(app: tauri::AppHandle, on: bool) -> Result<Fix> {
    let (send, receive) = std::sync::mpsc::channel();
    app.run_on_main_thread(move || drop(send.send(mac::locate(on)))).map_err(|e| e.to_string())?;
    receive.recv().map_err(|e| e.to_string())?
}
#[tauri::command(async)]
#[cfg(not(target_os = "macos"))]
pub fn locate(on: bool) -> Result<Fix> {
    let _ = on;
    Err("Not needed on this system".into())
}

#[cfg(target_os = "macos")]
mod mac {
    use super::{Fix, Result};
    use objc2::rc::Retained;
    use objc2_core_location::{CLAuthorizationStatus, CLLocationManager};
    use objc2_foundation::NSDate;
    use std::cell::RefCell;

    thread_local! {
        /// Belongs to the main thread, because it needs a run loop.
        static MANAGER: RefCell<Option<(Retained<CLLocationManager>, f64)>> = const { RefCell::new(None) };
    }

    pub fn locate(on: bool) -> Result<Fix> {
        MANAGER.with_borrow_mut(|started| {
            if !on {
                if let Some((manager, _)) = started.take() {
                    // SAFETY: a plain call on the thread that has made it. The same goes for the others below.
                    unsafe { manager.stopUpdatingLocation() };
                }
                return Err("off".into());
            }
            let (manager, since) = started.get_or_insert_with(|| {
                let manager = unsafe { CLLocationManager::new() };
                unsafe {
                    manager.requestWhenInUseAuthorization();
                    manager.startUpdatingLocation();
                }
                (manager, NSDate::now().timeIntervalSince1970())
            });
            let status = unsafe { manager.authorizationStatus() };
            if status == CLAuthorizationStatus::Denied || status == CLAuthorizationStatus::Restricted {
                *started = None; // it may be allowed when the page asks the next time
                return Err("denied".into());
            }
            let place = unsafe { manager.location() }.ok_or("waiting")?;
            let (at, acc) = unsafe { (place.timestamp().timeIntervalSince1970(), place.horizontalAccuracy()) };
            // The first one can be where the Mac was yesterday.
            if at < *since - 60.0 || acc < 0.0 {
                return Err("waiting".into());
            }
            let c = unsafe { place.coordinate() };
            Ok(Fix { lat: c.latitude, lon: c.longitude, acc })
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_parts_of_the_map_are_loaded() {
        assert_eq!(tile_name("15/18162/11333").as_deref(), Some("15/18162/11333"));
        for bad in ["15/18162", "15/1/2/3", "../../a", "1/2/0", "20/1/1", "15/-1/2", "40/1/1", "15//2", ""] {
            assert_eq!(tile_name(bad), None, "{bad}");
        }
    }

    #[test]
    fn pictures_from_this_week_need_no_internet() {
        let dir = std::env::temp_dir().join(format!("noteheim-tiles-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("1-0-1"), "kept").unwrap();
        assert_eq!(tile(&dir, "1/0/1").unwrap(), b"kept");
        forget_old(&dir);
        assert!(dir.join("1-0-1").exists());
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
