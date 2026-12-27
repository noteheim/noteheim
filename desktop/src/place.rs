//! Where a Mac is, because its webview has no location.

use crate::Result;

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
