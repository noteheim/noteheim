//! The window's frame. The page draws the bar at the top itself, web/src/shell.css has the looks of both systems.

use tauri::WebviewWindow;

type Result = std::result::Result<(), Box<dyn std::error::Error>>;

/// Adds or removes a class of the page's root element.
fn set_class(window: &WebviewWindow, class: &str, on: bool) {
    let _ = window.eval(format!("document.documentElement.classList.toggle('{class}', {on})"));
}

/// An empty toolbar makes the system use the taller bar and the rounder corners of a window with a toolbar.
#[cfg(target_os = "macos")]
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
#[cfg(target_os = "macos")]
pub fn refresh(window: &WebviewWindow) {
    let full = window.is_fullscreen().unwrap_or(false);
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

/// The buttons that the desktop wants on each side, for example "appmenu:close".
#[cfg(target_os = "linux")]
pub fn buttons_script() -> String {
    use gtk::prelude::GtkSettingsExt;
    let layout = gtk::Settings::default().and_then(|s| s.gtk_decoration_layout());
    format!("window.__BUTTONS__ = {}", serde_json::json!(layout.as_deref().unwrap_or(":close")))
}

/// GTK 3 draws only the shadow and the edges for resizing, with the values of libadwaita 1.10. The titlebar has to be
/// replaced before the window is shown for the first time.
#[cfg(target_os = "linux")]
pub fn dress(window: &WebviewWindow) -> Result {
    use gtk::prelude::*;
    let win = window.gtk_window()?;
    let bar = gtk::Box::new(gtk::Orientation::Horizontal, 0);
    bar.set_no_show_all(true); // stays hidden, themes give even an empty one the height of a title bar
    win.set_titlebar(Some(&bar));
    let css = gtk::CssProvider::new();
    css.load_from_data(
        b"window.csd:not(.popup):not(.solid-csd) decoration {
            border-radius: 15px;
            box-shadow: 0 0 14px 5px rgba(0,0,0,.15), 0 0 5px 2px rgba(0,0,0,.1), 0 0 0 1px rgba(0,0,0,.05);
        }
        window.csd:not(.popup):not(.solid-csd) decoration:backdrop {
            box-shadow: 0 0 14px 5px transparent, 0 0 10px 5px rgba(0,0,0,.08), 0 0 0 1px rgba(0,0,0,.05);
        }
        window.csd.tiled decoration, window.csd.tiled-top decoration, window.csd.tiled-right decoration,
        window.csd.tiled-bottom decoration, window.csd.tiled-left decoration {
            border-radius: 0;
            box-shadow: 0 0 0 1px rgba(0,0,0,.15), 0 0 0 20px transparent;
        }
        window.csd.maximized decoration, window.csd.fullscreen decoration { border-radius: 0; box-shadow: none; }",
    )?;
    if let Some(screen) = GtkWindowExt::screen(&win) {
        gtk::StyleContext::add_provider_for_screen(&screen, &css, gtk::STYLE_PROVIDER_PRIORITY_APPLICATION);
    }
    let saved = place_file(window).and_then(|f| std::fs::read_to_string(f).ok()).unwrap_or_default();
    let place: Vec<i32> = saved.split_whitespace().filter_map(|n| n.parse().ok()).collect();
    win.set_position(gtk::WindowPosition::Center);
    if let [width, height, x, y] = place[..] {
        win.resize(width.max(1), height.max(1));
        // Only where it can be seen, that screen may be gone. Wayland places windows by itself.
        let center = (x + width / 2, y + 20);
        let on_screen = |m: gtk::gdk::Monitor| {
            let g = m.geometry();
            (g.x()..g.x() + g.width()).contains(&center.0) && (g.y()..g.y() + g.height()).contains(&center.1)
        };
        let display = win.display();
        if (0..display.n_monitors()).filter_map(|i| display.monitor(i)).any(on_screen) {
            win.move_(x, y);
        }
    }
    let window = window.clone();
    win.connect_window_state_event(move |_, _| {
        refresh(&window);
        gtk::glib::Propagation::Proceed
    });
    Ok(())
}

#[cfg(target_os = "linux")]
fn place_file(window: &WebviewWindow) -> Option<std::path::PathBuf> {
    use tauri::Manager;
    Some(window.path().app_config_dir().ok()?.join("window-place"))
}

/// Remembers the size and position. The window-state plugin would count the shadow as a part of the window, and the
/// window would grow with every start.
#[cfg(target_os = "linux")]
pub fn remember(window: &WebviewWindow) {
    use gtk::prelude::*;
    let (Ok(win), Some(file)) = (window.gtk_window(), place_file(window)) else { return };
    if touches_edges(&win) {
        return;
    }
    let ((width, height), (x, y)) = (win.size(), win.position());
    let _ = file.parent().map(std::fs::create_dir_all);
    let _ = std::fs::write(file, format!("{width} {height} {x} {y}"));
}

#[cfg(target_os = "linux")]
fn touches_edges(win: &gtk::ApplicationWindow) -> bool {
    use gtk::{gdk::WindowState, prelude::*};
    let edges = WindowState::MAXIMIZED
        | WindowState::FULLSCREEN
        | WindowState::TILED
        | WindowState::TOP_TILED
        | WindowState::RIGHT_TILED
        | WindowState::BOTTOM_TILED
        | WindowState::LEFT_TILED;
    win.window().is_some_and(|w| w.state().intersects(edges))
}

/// A window that touches the edges of the screen has square corners, and so has every window without a compositor.
#[cfg(target_os = "linux")]
pub fn refresh(window: &WebviewWindow) {
    use gtk::prelude::*;
    let Ok(win) = window.gtk_window() else { return };
    let composited = GtkWindowExt::screen(&win).is_some_and(|s| s.is_composited() && s.rgba_visual().is_some());
    set_class(window, "square", touches_edges(&win) || !composited);
}
