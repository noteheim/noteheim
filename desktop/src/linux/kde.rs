//! KDE Plasma draws the frame of the window by itself, and its colors are the ones that the user has chosen there.
//! The portal has them, so they are the same in a Flatpak.

use gtk::{gdk, gio, glib, prelude::*};
use std::{cell::Cell, collections::HashMap};

/// Name in the stylesheets, group and key in the settings of KDE. Without them the values of Breeze stay, see kde.css and web/src/shell.css.
/// The later one of two with the same name wins, not every color scheme has it.
const COLORS: [(&str, &str, &str); 13] = [
    ("title", "WM", "activeBackground"),
    ("title-inactive", "WM", "inactiveBackground"),
    ("title", "Colors:Header", "BackgroundNormal"),
    ("title-inactive", "Colors:Header", "BackgroundAlternate"),
    ("window", "Colors:Window", "BackgroundNormal"),
    ("text", "Colors:Window", "ForegroundNormal"),
    ("quiet", "Colors:Window", "ForegroundInactive"),
    ("negative", "Colors:Window", "ForegroundNegative"),
    ("link", "Colors:View", "ForegroundLink"),
    ("view", "Colors:View", "BackgroundNormal"),
    ("view-text", "Colors:View", "ForegroundNormal"),
    ("button", "Colors:Button", "BackgroundNormal"),
    ("focus", "Colors:Button", "DecorationFocus"),
];
const PORTAL: (&str, &str, &str) = ("org.freedesktop.portal.Desktop", "/org/freedesktop/portal/desktop", "org.freedesktop.portal.Settings");
const SETTINGS: &str = "org.kde.kdeglobals";

pub fn here() -> bool {
    std::env::var("XDG_CURRENT_DESKTOP").is_ok_and(|d| d.split(':').any(|d| d == "KDE"))
}

type Settings = HashMap<String, HashMap<String, glib::Variant>>;

fn colors(bus: &gio::DBusConnection) -> Vec<(&'static str, String)> {
    let (name, path, interface) = PORTAL;
    let which = (vec![format!("{SETTINGS}.*")],).to_variant();
    let all = bus.call_sync(Some(name), path, interface, "ReadAll", Some(&which), None, gio::DBusCallFlags::NONE, 1000, gio::Cancellable::NONE);
    let Some((all,)) = all.ok().and_then(|all| all.get::<(Settings,)>()) else { return vec![] };
    let color = |group: &str, key: &str| rgb(all.get(&format!("{SETTINGS}.{group}"))?.get(key)?.str()?);
    COLORS.iter().filter_map(|(name, group, key)| Some((*name, color(group, key)?))).collect()
}

/// "239,240,241" or "#eff0f1", as KDE writes them.
fn rgb(value: &str) -> Option<String> {
    let color = if value.starts_with('#') { value.to_string() } else { format!("rgb({value})") };
    gdk::RGBA::parse(&color).ok().map(|c| c.to_str().into())
}

/// Gives the window the colors of KDE, and the page a stylesheet with them. Again each time they change.
pub fn follow_colors(page: impl Fn(String) + 'static) {
    let display = gdk::Display::default().expect("there is a screen");
    let add = |style: &gtk::CssProvider| gtk::style_context_add_provider_for_display(&display, style, gtk::STYLE_PROVIDER_PRIORITY_APPLICATION + 1);
    let (look, chosen) = (gtk::CssProvider::new(), gtk::CssProvider::new());
    look.load_from_string(include_str!("kde.css"));
    add(&look);
    add(&chosen);
    let Ok(bus) = gio::bus_get_sync(gio::BusType::Session, gio::Cancellable::NONE) else { return page(String::new()) };
    let apply = {
        let bus = bus.clone();
        move || {
            let colors = colors(&bus);
            chosen.load_from_string(&colors.iter().map(|(name, color)| format!("@define-color kde-{name} {color};\n")).collect::<String>());
            page(format!(":root {{ {} }}", colors.iter().map(|(name, color)| format!("--kde-{name}: {color};")).collect::<String>()));
        }
    };
    apply();

    // Another color scheme changes many settings at once.
    let (apply, waiting) = (std::rc::Rc::new(apply), std::rc::Rc::new(Cell::new(false)));
    let (name, path, interface) = PORTAL;
    let changed = bus.subscribe_to_signal(Some(name), Some(interface), Some("SettingChanged"), Some(path), None, gio::DBusSignalFlags::NONE, move |signal| {
        let ours = signal.parameters.child_value(0).str().is_some_and(|group| group.starts_with(SETTINGS) || group == "org.freedesktop.appearance");
        if ours && !waiting.replace(true) {
            let (apply, waiting) = (apply.clone(), waiting.clone());
            glib::timeout_add_local_once(std::time::Duration::from_millis(100), move || {
                waiting.set(false);
                apply();
            });
        }
    });
    std::mem::forget(changed); // for as long as the app runs
}

#[cfg(test)]
mod tests {
    #[test]
    fn colors_of_kde() {
        assert_eq!(super::rgb("239,240,241").as_deref(), Some("rgb(239,240,241)"));
        assert_eq!(super::rgb("#eff0f1").as_deref(), Some("rgb(239,240,241)"));
        assert_eq!(super::rgb("1,2,3); } * { color: red"), None);
    }
}
