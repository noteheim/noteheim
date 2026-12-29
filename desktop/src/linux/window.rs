//! The window around the web view, with the header bar. Everything under it is the web app.

use super::{app, data_dir, quit, send, ID};
use adw::prelude::*;
use gtk::{gdk, gio, glib};
use serde::Deserialize;

#[derive(Deserialize, Default)]
#[serde(default)]
pub struct Header {
    /// Under the title, for example "Offline".
    status: String,
    /// The version that this one can be updated to.
    update: String,
    updating: bool,
    /// The chat is there, and not the sign-in.
    chat: bool,
}

pub struct Window {
    pub window: adw::ApplicationWindow,
    pub everything: adw::ToolbarView,
    title: adw::WindowTitle,
    banner: adw::Banner,
    /// They need the chat, and no dialog over it.
    actions: [gio::SimpleAction; 2],
    chat: std::cell::Cell<bool>,
    /// It's in full screen only because a picture is open in it.
    viewing: std::cell::Cell<bool>,
}

pub fn load_style() {
    let style = gtk::CssProvider::new();
    style.load_from_string(include_str!("style.css"));
    let display = gdk::Display::default().expect("there is a screen");
    gtk::style_context_add_provider_for_display(&display, &style, gtk::STYLE_PROVIDER_PRIORITY_APPLICATION);
    gtk::Window::set_default_icon_name(ID);
    // The icon comes with the package. `cargo run` finds it here.
    if cfg!(debug_assertions) {
        gtk::IconTheme::for_display(&display).add_search_path(concat!(env!("CARGO_MANIFEST_DIR"), "/packages"));
    }
}

impl Window {
    pub fn new(gtk: &adw::Application, web: &webkit::WebView) -> Window {
        let title = adw::WindowTitle::new("Noteheim", "");
        let search = gtk::Button::builder().icon_name("system-search-symbolic").tooltip_text("Search").action_name("app.search").build();
        let menu = gio::Menu::new();
        menu.append(Some("Settings"), Some("app.settings"));
        menu.append(Some("About Noteheim"), Some("app.about"));
        menu.append(Some("Quit"), Some("app.quit"));
        let menu = gtk::MenuButton::builder().icon_name("open-menu-symbolic").tooltip_text("Main Menu").primary(true).menu_model(&menu).build();
        let logo = gtk::Image::builder().icon_name(ID).pixel_size(20).accessible_role(gtk::AccessibleRole::Presentation).build();
        let named = gtk::Box::new(gtk::Orientation::Horizontal, 0);
        named.append(&logo);
        named.append(&title);
        let header = adw::HeaderBar::builder().title_widget(&named).build();
        header.pack_start(&search);
        header.pack_end(&menu);
        let banner = adw::Banner::new("");
        banner.connect_button_clicked(|_| tell("install"));

        let everything = adw::ToolbarView::builder().content(web).build();
        everything.add_top_bar(&header);
        everything.add_top_bar(&banner);
        let window = adw::ApplicationWindow::builder().application(gtk).title("Noteheim").content(&everything).width_request(360).height_request(400).build();
        // Keeps running when its window closes, so opening it again is instant and reminders ring.
        window.set_hide_on_close(true);
        remember_size(&window);

        let add = |name: &str, keys: &[&str], run: fn()| {
            let action = gio::SimpleAction::new(name, None);
            action.connect_activate(move |_, _| run());
            gtk.add_action(&action);
            gtk.set_accels_for_action(&format!("app.{name}"), keys);
            action
        };
        add("about", &[], about);
        add("quit", &["<Control>q"], quit);
        gtk.set_accels_for_action("window.close", &["<Control>w"]);
        let actions = [add("search", &["<Control>f"], || tell("search")), add("settings", &["<Control>comma"], || tell("settings"))];
        let window = Window { window, everything, title, banner, actions, chat: Default::default(), viewing: Default::default() };
        window.cover(false);
        window
    }

    pub fn show(&self, header: Header) {
        self.title.set_subtitle(&header.status);
        self.banner.set_title(&format!("Noteheim {} is here", header.update));
        self.banner.set_button_label(Some(if header.updating { "Updating…" } else { "Update" }));
        self.banner.set_sensitive(!header.updating);
        self.banner.set_revealed(!header.update.is_empty());
        self.chat.set(header.chat);
        self.cover(app().covered.get());
    }

    /// A picture covers the whole screen. A window that was in full screen before stays there.
    pub fn view(&self, on: bool) {
        self.everything.set_reveal_top_bars(!on);
        if on && !self.window.is_fullscreen() {
            self.viewing.set(true);
            self.window.fullscreen();
        } else if !on && self.viewing.take() {
            self.window.unfullscreen();
        }
    }

    /// A dialog of the page dims the notes, so the bar above them is dimmed too.
    pub fn cover(&self, on: bool) {
        let dark = adw::StyleManager::default().is_dark();
        self.everything.set_css_classes(if !on { &[] } else if dark { &["covered", "dark"] } else { &["covered"] });
        self.actions.iter().for_each(|a| a.set_enabled(self.chat.get() && !on));
    }
}

/// What was chosen in the header bar, the page does it.
fn tell(what: &str) {
    app().web.grab_focus();
    send("header", what.into());
}

/// `window-place` had the position too, but on Wayland the desktop decides about that.
fn remember_size(window: &adw::ApplicationWindow) {
    let file = data_dir().join("window-place");
    let saved = std::fs::read_to_string(&file).unwrap_or_default();
    let place: Vec<i32> = saved.split_whitespace().filter_map(|n| n.parse().ok()).collect();
    let (width, height) = place.first().zip(place.get(1)).map_or((560, 760), |(w, h)| (*w, *h));
    window.set_default_size(width.max(360), height.max(400));
    window.set_maximized(place.get(2) == Some(&1) && place.len() == 3);
    window.connect_close_request(move |window| {
        let (width, height) = window.default_size();
        let _ = file.parent().map(std::fs::create_dir_all);
        let _ = std::fs::write(&file, format!("{width} {height} {}", i32::from(window.is_maximized())));
        glib::Propagation::Proceed
    });
}

fn about() {
    adw::AboutDialog::builder()
        .application_name("Noteheim")
        .application_icon(ID)
        .version(crate::update::version())
        .developer_name("PoppyCake s. r. o.")
        .comments("A chat with yourself, on every device")
        .website("https://noteheim.com")
        .issue_url("https://github.com/noteheim/noteheim/issues")
        .license_type(gtk::License::Gpl30Only)
        .build()
        .present(Some(&app().window.window));
}
