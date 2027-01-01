//! The app on Linux: the web app in a window of GTK and libadwaita. The header bar and what the web view can't do by itself
//! are here, everything else is the same page as on the other systems.

mod kde;
mod media;
mod transfer;
mod window;

use crate::{
    files::{known_link, opens_safely, to_webp, write_new, Source},
    preview,
    update::linux as update,
    Result,
};
use adw::prelude::*;
use gtk::{gdk, gio, glib};
use serde_json::{json, Value};
use std::{
    cell::{Cell, OnceCell},
    io::Write,
    path::PathBuf,
    time::Instant,
};
use webkit::prelude::*;

pub const ID: &str = "com.noteheim.desktop";
/// The same address as in the versions made with Tauri. The notes on this device are stored under it.
const PAGE: &str = "tauri://localhost/";
const DIST: &[(&str, &[u8])] = include!(concat!(env!("OUT_DIR"), "/dist.rs"));

/// Lives as long as the program.
pub struct App {
    window: window::Window,
    web: webkit::WebView,
    /// How many dialogs of the page are open.
    covered: Cell<u64>,
    transfer: transfer::Transfer,
    /// Only the page gets it, so that nothing else in the web view can give commands.
    key: String,
    /// Where the page gets videos and sounds, see media.rs. Empty when there is no way to do it.
    media: String,
    started: Instant,
}

thread_local!(static APP: OnceCell<&'static App> = const { OnceCell::new() });

pub fn app() -> &'static App {
    APP.with(|a| *a.get().expect("the window is open"))
}

pub fn run() {
    let started = Instant::now();
    // A file is chosen in the dialog of KDE and not in the one of GTK. In a Flatpak it's always so.
    if kde::here() && std::env::var_os("GDK_DEBUG").is_none() {
        std::env::set_var("GDK_DEBUG", "portals");
    }
    let gtk = adw::Application::builder().application_id(ID).build();
    gtk.connect_activate(move |gtk| match gtk.active_window() {
        // A system update can replace the app while it only runs in the background.
        Some(window) if !window.is_visible() && replaced() => restart(),
        Some(window) => window.present(),
        None => open(gtk, started),
    });
    let reminder = gio::SimpleAction::new("reminder", Some(glib::VariantTy::STRING));
    reminder.connect_activate(|_, id| {
        app().window.window.present();
        send("reminder", id.and_then(|id| id.str()).into());
    });
    gtk.add_action(&reminder);
    gtk.run();
}

pub fn data_dir() -> PathBuf {
    glib::user_data_dir().join(ID)
}

fn cache_dir() -> PathBuf {
    glib::user_cache_dir().join(ID)
}

/// Files that were only opened. They are deleted when the app starts.
fn opened_dir() -> PathBuf {
    cache_dir().join("opened")
}

fn open(gtk: &adw::Application, started: Instant) {
    window::load_style();
    let _ = std::fs::remove_dir_all(opened_dir());
    let _ = std::fs::remove_dir_all(media::held_dir());
    let key = uuid::Uuid::new_v4().simple().to_string();
    let web = web_view(&key);
    let app: &'static App = Box::leak(Box::new(App {
        window: window::Window::new(gtk, &web),
        web,
        covered: Default::default(),
        transfer: Default::default(),
        media: media::listen(&uuid::Uuid::new_v4().simple().to_string()).unwrap_or_default(),
        key,
        started,
    }));
    APP.with(|a| a.set(app).ok().expect("there is only one window"));
    transfer::connect(app);
    app.web.load_uri(PAGE);
    app.window.window.present();
}

/* ---------- The web view ---------- */

fn web_view(key: &str) -> webkit::WebView {
    let context = webkit::WebContext::new();
    if let Some(security) = context.security_manager() {
        security.register_uri_scheme_as_secure("tauri");
        security.register_uri_scheme_as_cors_enabled("tauri");
    }
    context.register_uri_scheme("tauri", serve);
    let dir = |path: PathBuf| path.to_string_lossy().into_owned();
    let session = webkit::NetworkSession::new(Some(&dir(data_dir())), Some(&dir(cache_dir())));

    let scripts = webkit::UserContentManager::new();
    let bridge = include_str!("linux/bridge.js").replace("KEY", key);
    let (frames, time) = (webkit::UserContentInjectedFrames::TopFrame, webkit::UserScriptInjectionTime::Start);
    scripts.add_script(&webkit::UserScript::new(&bridge, frames, time, &["tauri://localhost/*"], &[]));

    // Only GTK knows which font the desktop has.
    let font = gtk::Settings::default().and_then(|s| s.gtk_font_name()).map(|f| gtk::pango::FontDescription::from_string(&f));
    let family = font.as_ref().and_then(|f| f.family()).map(|f| format!("--system-font: '{}';", f.replace(['\'', '\\'], "")));
    let size = font.filter(|f| f.size() > 0 && !f.is_size_absolute()).map(|f| format!("--system-size: {}pt;", f64::from(f.size()) / f64::from(gtk::pango::SCALE)));
    let font = format!(":root {{ {} {} }}", family.unwrap_or_default(), size.unwrap_or_default());
    let style = move |css: &str| webkit::UserStyleSheet::new(css, frames, webkit::UserStyleLevel::Author, &[], &[]);
    if kde::here() {
        scripts.add_script(&webkit::UserScript::new("document.documentElement.classList.add('kde')", frames, time, &[], &[]));
        let scripts = scripts.clone();
        kde::follow_colors(move |colors| {
            scripts.remove_all_style_sheets();
            scripts.add_style_sheet(&style(&font));
            scripts.add_style_sheet(&style(&colors));
        });
    } else {
        scripts.add_style_sheet(&style(&font));
    }

    let settings = webkit::Settings::new();
    settings.set_enable_media_stream(true);
    settings.set_enable_mediasource(true);
    settings.set_media_playback_requires_user_gesture(false);
    settings.set_enable_back_forward_navigation_gestures(false);
    // Lists in GTK go straight to the new place with every step of the wheel. The animation of WebKit lags behind and still moves
    // when the wheel has stopped.
    settings.set_enable_smooth_scrolling(false);
    settings.set_enable_developer_extras(cfg!(debug_assertions));
    settings.set_enable_write_console_messages_to_stdout(cfg!(debug_assertions));

    let web = webkit::WebView::builder()
        .web_context(&context)
        .network_session(&session)
        .user_content_manager(&scripts)
        .settings(&settings)
        .hexpand(true)
        .vexpand(true)
        .build();
    web.set_background_color(&gdk::RGBA::TRANSPARENT);
    web.connect_permission_request(|_, request| {
        // The system still asks where it has its own question.
        let microphone = request.downcast_ref::<webkit::UserMediaPermissionRequest>().is_some_and(|r| r.is_for_audio_device() && !r.is_for_video_device());
        if microphone || request.is::<webkit::GeolocationPermissionRequest>() {
            request.allow();
        } else {
            request.deny();
        }
        true
    });
    // Nothing but the app itself is ever shown here. Links open in the browser.
    web.connect_decide_policy(|_, decision, kind| {
        let Some(action) = decision.downcast_ref::<webkit::NavigationPolicyDecision>().and_then(|d| d.navigation_action()) else { return false };
        let url = action.request().and_then(|r| r.uri()).unwrap_or_default();
        if kind == webkit::PolicyDecisionType::NavigationAction && (url.starts_with(PAGE) || !action.is_user_gesture()) {
            return false;
        }
        decision.ignore();
        let _ = open_link(&url);
        true
    });
    web.connect_context_menu(|_, menu, _| {
        use webkit::ContextMenuAction as A;
        let useful = [A::Copy, A::Cut, A::Paste, A::PasteAsPlainText, A::Delete, A::SelectAll, A::CopyLinkToClipboard, A::SpellingGuess];
        let inspect = |action| cfg!(debug_assertions) && action == A::InspectElement;
        for item in menu.items() {
            if !useful.contains(&item.stock_action()) && !inspect(item.stock_action()) {
                menu.remove(&item);
            }
        }
        menu.n_items() == 0
    });
    web.connect_web_process_terminated(|web, _| {
        app().window.view(false);
        web.load_uri(PAGE);
    });
    web
}

fn config() -> Value {
    serde_json::from_str(include_str!("../tauri.conf.json")).expect("it is valid JSON")
}

/// The files of the web app, and under /ipc/ the commands that it gives.
fn serve(request: &webkit::URISchemeRequest) {
    let path = request.path().unwrap_or_default();
    if let Some(command) = path.strip_prefix("/ipc/") {
        let (request, command) = (request.clone(), command.to_string());
        glib::spawn_future_local(async move {
            match answer(&request, &command).await {
                Ok(Reply::Json(value)) => respond(&request, 200, "application/json", glib::Bytes::from_owned(value.to_string())),
                Ok(Reply::Bytes(bytes)) => respond(&request, 200, "application/octet-stream", bytes),
                Err(e) => respond(&request, 500, "text/plain", glib::Bytes::from_owned(e)),
            }
        });
        return;
    }
    let path = if path == "/" { "/index.html" } else { &path };
    match DIST.iter().find(|(name, _)| *name == path) {
        Some((_, content)) => respond(request, 200, mime(path), glib::Bytes::from_static(content)),
        None => respond(request, 404, "text/plain", glib::Bytes::from_static(b"")),
    }
}

fn mime(path: &str) -> &'static str {
    match path.rsplit('.').next().unwrap_or_default() {
        "html" => "text/html",
        "js" => "text/javascript",
        "css" => "text/css",
        "json" | "webmanifest" => "application/json",
        "svg" => "image/svg+xml",
        "png" => "image/png",
        "webp" => "image/webp",
        "wasm" => "application/wasm",
        _ => "application/octet-stream",
    }
}

fn respond(request: &webkit::URISchemeRequest, status: u32, mime: &str, content: glib::Bytes) {
    thread_local!(static CSP: String = config()["app"]["security"]["csp"].as_str().expect("there is one").into());
    let size = content.len() as i64;
    let response = webkit::URISchemeResponse::new(&gio::MemoryInputStream::from_bytes(&content), size);
    response.set_status(status, None);
    response.set_content_type(mime);
    let headers = webkit::soup::MessageHeaders::new(webkit::soup::MessageHeadersType::Response);
    CSP.with(|csp| headers.append("Content-Security-Policy", csp));
    headers.append("Content-Type", mime);
    headers.append("Cache-Control", "no-store");
    response.set_http_headers(headers);
    request.finish_with_response(&response);
}

/* ---------- What the page asks for ---------- */

enum Reply {
    Json(Value),
    Bytes(glib::Bytes),
}

async fn answer(request: &webkit::URISchemeRequest, command: &str) -> Result<Reply> {
    let app = app();
    let headers = request.http_headers().ok_or("There are no headers")?;
    let header = |name| {
        let value = headers.one(name).unwrap_or_default();
        percent_encoding::percent_decode_str(&value).decode_utf8_lossy().into_owned()
    };
    if header("X-Key") != app.key {
        return Err("Not allowed".into());
    }
    let body = match request.http_body() {
        Some(stream) => {
            let all = gio::MemoryOutputStream::new_resizable();
            let close = gio::OutputStreamSpliceFlags::CLOSE_SOURCE | gio::OutputStreamSpliceFlags::CLOSE_TARGET;
            all.splice_future(&stream, close, glib::Priority::DEFAULT).await.map_err(text)?;
            all.steal_as_bytes()
        }
        None => glib::Bytes::from_static(b""),
    };
    let args: Value = serde_json::from_slice(&body).unwrap_or_default();
    let string = |name: &str| args[name].as_str().unwrap_or_default().to_string();
    let nothing = Reply::Json(Value::Null);
    match command {
        "header" => app.window.show(serde_json::from_value(args).map_err(text)?),
        "covered" => {
            app.covered.set(args["by"].as_u64().unwrap_or(0));
            app.window.cover(app.covered.get());
        }
        "fullscreen" => app.window.view(args["on"] == true),
        "save_file" | "open_file" => {
            let file: Source = serde_json::from_value(args["file"].clone()).map_err(text)?;
            let open = command == "open_file" && opens_safely(&file.name);
            let dir = if open { opened_dir() } else { downloads_dir() };
            show_file(&blocking(move || file.download(&dir)).await?, open).await?;
        }
        // Without a server only the page has the file. It sends the content, and the rest in the headers.
        "local_file" => {
            let name = header("name");
            let open = header("open") == "true" && opens_safely(&name);
            let dir = if open { opened_dir() } else { downloads_dir() };
            show_file(&write(dir, name, body).await?, open).await?;
        }
        "encode_webp" => {
            let number = |name| header(name).parse().unwrap_or_default();
            let (width, height, quality) = (number("width"), number("height"), number("quality"));
            let webp = blocking(move || to_webp(&body, width, height, quality)).await?;
            return Ok(Reply::Bytes(glib::Bytes::from_owned(webp)));
        }
        "media" => return Ok(Reply::Json(json!(app.media))),
        "hold" => {
            let (id, offset) = (header("id"), header("offset").parse().map_err(text)?);
            blocking(move || media::hold(&id, offset, &body)).await?;
        }
        "release" => media::release(&string("id"))?,
        "look" => {
            let id = string("id");
            return Ok(Reply::Json(blocking(move || media::look(&id)).await?));
        }
        "convert" => {
            let wish: media::Wish = serde_json::from_value(args).map_err(text)?;
            let id = wish.id.clone();
            let progress = move |part: f64| {
                let id = id.clone();
                glib::MainContext::default().invoke(move || send("converting", json!({ "id": id, "part": part })));
            };
            return Ok(Reply::Json(json!(blocking(move || media::convert(wish, progress)).await?)));
        }
        "read_file" => return Ok(Reply::Bytes(app.transfer.take(&string("path")).await?)),
        "copy" => app.web.clipboard().set_text(&string("text")),
        "copy_image" => app.web.clipboard().set_texture(&gdk::Texture::from_bytes(&body).map_err(text)?),
        "open_link" => open_link(&string("url"))?,
        "preview" => {
            let url = string("url");
            let page = blocking(move || preview::fetch(&url, preview::public_only)).await?;
            return Ok(Reply::Json(serde_json::to_value(page).map_err(text)?));
        }
        // The notes are on screen.
        "ready" => {
            if std::env::var_os("NOTEHEIM_TIMING").is_some() {
                println!("messages on screen after {} ms", app.started.elapsed().as_millis());
            }
        }
        "notify" => {
            let reminder = gio::Notification::new("Reminder");
            reminder.set_body(Some(&string("text")));
            reminder.set_priority(gio::NotificationPriority::High);
            reminder.set_default_action_and_target_value("app.reminder", Some(&string("id").to_variant()));
            app.window.window.application().ok_or("There is no app")?.send_notification(Some(&string("id")), &reminder);
        }
        "updates" => return Ok(Reply::Json(json!(update::updates()))),
        "set_updates" => update::set(args["on"] == true)?,
        "check_update" => {
            let by_hand = args["byHand"] == true;
            return Ok(Reply::Json(json!(blocking(move || update::check(by_hand)).await?)));
        }
        "install_update" => {
            blocking(update::install).await?;
            restart();
        }
        _ => return Err(format!("There is no {command}")),
    }
    Ok(nothing)
}

pub fn text(e: impl ToString) -> String {
    e.to_string()
}

async fn blocking<T: Send + 'static>(f: impl FnOnce() -> Result<T> + Send + 'static) -> Result<T> {
    gio::spawn_blocking(f).await.map_err(|_| "It has stopped working")?
}

async fn write(dir: PathBuf, name: String, content: glib::Bytes) -> Result<PathBuf> {
    blocking(move || write_new(&dir, &name, |file| file.write_all(&content).map_err(text))).await
}

fn downloads_dir() -> PathBuf {
    glib::user_special_dir(glib::UserDirectory::Downloads).unwrap_or_else(glib::home_dir)
}

/// Opens it in the system's default app, or shows it in its folder.
async fn show_file(path: &std::path::Path, open: bool) -> Result<()> {
    let launcher = gtk::FileLauncher::new(Some(&gio::File::for_path(path)));
    let window = &app().window.window;
    if open {
        return launcher.launch_future(Some(window)).await.map_err(text);
    }
    // Not every desktop can show a file in its folder. It is saved either way.
    if launcher.open_containing_folder_future(Some(window)).await.is_err() {
        send("say", "Saved to Downloads".into());
    }
    Ok(())
}

pub fn open_link(url: &str) -> Result<()> {
    if !known_link(url) {
        return Err("Unsupported address".into());
    }
    gtk::UriLauncher::new(url).launch(Some(&app().window.window), gio::Cancellable::NONE, |_| {});
    Ok(())
}

/// There is a newer version on the disk than the one that is running.
fn replaced() -> bool {
    // Flatpak makes this file in the sandbox of the old version.
    std::path::Path::new("/app/.updated").exists() || std::env::current_exe().is_ok_and(|p| p.to_string_lossy().ends_with(" (deleted)"))
}

/// As the new version, which is at the same path.
fn restart() {
    if std::env::var_os("FLATPAK_ID").is_some() {
        // This sandbox only has the old version, and everything in it ends together with the app.
        let _ = std::process::Command::new("flatpak-spawn").args(["--latest-version", "sh", "-c", "sleep 1; exec noteheim"]).spawn();
        // The portal has to get the request first.
        glib::timeout_add_local_once(std::time::Duration::from_millis(500), quit);
        return;
    }
    // This one has to be gone first, or the new one would only bring its window to the front.
    let program = std::env::current_exe().map(|p| p.to_string_lossy().trim_end_matches(" (deleted)").to_string());
    let script = format!("while kill -0 {}; do sleep 0.1; done 2>/dev/null; exec \"$0\"", std::process::id());
    let _ = program.and_then(|program| std::process::Command::new("sh").args(["-c", &script, &program]).spawn());
    quit();
}

/// Closing the window only hides it.
fn quit() {
    let window = &app().window.window;
    if window.is_visible() {
        window.close(); // remembers its size
    }
    if let Some(gtk) = window.application() {
        gtk.quit();
    }
}

pub fn send(name: &str, payload: Value) {
    app().web.evaluate_javascript(&format!("__native({}, {payload})", json!(name)), None, None, gio::Cancellable::NONE, |_| {});
}
