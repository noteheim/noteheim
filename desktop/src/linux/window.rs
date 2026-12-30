//! The window around the web view, with the header bar. Everything under it is the web app.

use super::{app, data_dir, kde, quit, send, ID};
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
    pub window: gtk::ApplicationWindow,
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
        let header = adw::HeaderBar::builder().title_widget(&title).build();
        if kde::here() {
            // The title bar above it already has the logo, the name and the buttons of the window.
            header.set_show_start_title_buttons(false);
            header.set_show_end_title_buttons(false);
            title.set_title("");
            let named = gtk::Box::new(gtk::Orientation::Horizontal, 4);
            named.append(&gtk::Image::from_icon_name("system-search-symbolic"));
            named.append(&gtk::Label::new(Some("Search")));
            search.set_child(Some(&named));
            search.set_has_frame(false);
            search.set_tooltip_text(None);
        }
        header.pack_start(&search);
        header.pack_end(&menu);
        let banner = adw::Banner::new("");
        banner.connect_button_clicked(|_| tell("install"));

        let everything = adw::ToolbarView::builder().content(web).build();
        everything.add_top_bar(&header);
        everything.add_top_bar(&banner);
        let window = if kde::here() {
            everything.add_css_class("kde");
            // Not one of libadwaita, which would always draw its own frame.
            gtk::ApplicationWindow::builder().application(gtk).child(&everything).build()
        } else {
            adw::ApplicationWindow::builder().application(gtk).content(&everything).build().upcast()
        };
        window.set_title(Some("Noteheim"));
        window.set_size_request(360, 400);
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
        window.cover(0);
        window
    }

    pub fn show(&self, header: Header) {
        if kde::here() { self.title.set_title(&header.status) } else { self.title.set_subtitle(&header.status) }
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
    pub fn cover(&self, dialogs: u64) {
        let on = dialogs > 0;
        let dark = adw::StyleManager::default().is_dark();
        for (class, on) in [("covered", on), ("twice", dialogs > 1), ("dark", on && dark)] {
            if on { self.everything.add_css_class(class) } else { self.everything.remove_css_class(class) }
        }
        self.actions.iter().for_each(|a| a.set_enabled(self.chat.get() && !on));
    }
}

/// What was chosen in the header bar, the page does it.
fn tell(what: &str) {
    app().web.grab_focus();
    send("header", what.into());
}

/// `window-place` had the position too, but on Wayland the desktop decides about that.
fn remember_size(window: &gtk::ApplicationWindow) {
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
