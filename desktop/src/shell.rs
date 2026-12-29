//! The window's frame on macOS. The page draws the bar at the top itself, its look is in web/src/shell.css.

use tauri::{Manager, WebviewWindow};

type Result = std::result::Result<(), Box<dyn std::error::Error>>;

/// Adds or removes a class of the page's root element.
fn set_class(window: &WebviewWindow, class: &str, on: bool) {
    let _ = window.eval(format!("document.documentElement.classList.toggle('{class}', {on})"));
}

/// An empty toolbar makes the system use the taller bar and the rounder corners of a window with a toolbar.
pub fn dress(window: &WebviewWindow) -> Result {
    use objc2_app_kit::{NSToolbar, NSWindow, NSWindowToolbarStyle};
    let main = objc2::MainThreadMarker::new().ok_or("not on the main thread")?;
    // SAFETY: Tauri returns its own NSWindow, which lives at least as long as `window`.
    let ns: &NSWindow = unsafe { &*window.ns_window()?.cast() };
    ns.setToolbar(Some(&NSToolbar::new(main)));
    ns.setToolbarStyle(NSWindowToolbarStyle::Unified);
    Ok(())
}

/// In full screen there are no window buttons to leave room for, and the empty toolbar would cover the page's own bar.
pub fn refresh(window: &WebviewWindow) {
    let viewing = window.state::<crate::app::Viewing>().0.load(std::sync::atomic::Ordering::Relaxed);
    let full = viewing || window.is_fullscreen().unwrap_or(false);
    if let Ok(ns) = window.ns_window() {
        // SAFETY: as above. Window events arrive on the main thread.
        let ns: &objc2_app_kit::NSWindow = unsafe { &*ns.cast() };
        if let Some(toolbar) = ns.toolbar() {
            if toolbar.isVisible() == full {
                toolbar.setVisible(!full);
            }
        }
    }
    set_class(window, "fullscreen", full);
}
