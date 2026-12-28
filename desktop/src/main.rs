#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod place;
mod preview;
#[cfg(any(target_os = "macos", target_os = "linux"))]
mod shell;
mod update;

use aes_gcm::{aead::Aead, Aes256Gcm, KeyInit, Nonce};
use std::{
    collections::HashSet,
    fs::File,
    io::{Read, Write},
    path::{Path, PathBuf},
    sync::Mutex,
    time::{Duration, Instant},
};
use tauri::{
    http::{Request, Response as HttpResponse},
    ipc::Response,
    utils::config::BackgroundThrottlingPolicy,
    webview::{PageLoadEvent, PermissionKind, PermissionResponse},
    AppHandle, Emitter, Manager, State, WebviewUrl, WebviewWindowBuilder,
};
use tauri_plugin_opener::OpenerExt;
use tauri_plugin_window_state::StateFlags;

type Result<T> = std::result::Result<T, String>;

/// Files the user dropped on the window. The page may read these and nothing else on the disk.
#[derive(Default)]
struct Dropped(Mutex<HashSet<PathBuf>>);

struct Started(Instant);

/// The name comes from the server, so it must not be able to choose a folder.
fn safe_name(name: &str) -> String {
    let clean: String = name
        .chars()
        .map(|c| if c.is_control() || r#"/\:*?"<>|"#.contains(c) { '_' } else { c })
        .collect();
    let clean = clean.trim_matches(['.', ' ']).to_string();
    if clean.is_empty() { "file".into() } else { clean }
}

/// "photo.jpg", then "photo (1).jpg", and so on.
fn free_path(dir: &Path, name: &str) -> PathBuf {
    let name = safe_name(name);
    let (stem, ext) = match name.rsplit_once('.') {
        Some((s, e)) if !s.is_empty() => (s.to_string(), format!(".{e}")),
        _ => (name.clone(), String::new()),
    };
    (0..)
        .map(|i| dir.join(if i == 0 { name.clone() } else { format!("{stem} ({i}){ext}") }))
        .find(|p| !p.exists())
        .expect("endless iterator")
}

const FRAME: u64 = 64 * 1024;
const SEALED_FRAME: u64 = FRAME + 16;

/// A file on the server and what is needed to decrypt it. The format is described in web/src/lib/crypto.ts.
#[derive(serde::Deserialize)]
struct Source {
    url: String,
    key: String,
    size: u64,
    mime: String,
    name: String,
}

impl Source {
    /// Writes the part from `start` to `end`. Fails if anything was changed or is missing.
    fn read(&self, start: u64, end: u64, out: &mut impl Write) -> Result<()> {
        if !self.url.starts_with("https://") && !self.url.starts_with("http://") {
            return Err("Unsupported address".into());
        }
        let end = end.min(self.size);
        if start >= end {
            return Ok(());
        }
        let first = start / FRAME;
        let sealed_size = self.size + self.size.div_ceil(FRAME) * 16;
        let last_byte = (end.div_ceil(FRAME) * SEALED_FRAME).min(sealed_size) - 1;
        let range = format!("bytes={}-{last_byte}", first * SEALED_FRAME);
        let body = ureq::get(&self.url).set("Range", &range).call().map_err(|e| e.to_string())?.into_reader();
        self.decrypt(body, start, end, out)
    }

    /// `sealed` begins with the frame that contains `start`.
    fn decrypt(&self, mut sealed: impl Read, start: u64, end: u64, out: &mut impl Write) -> Result<()> {
        let cipher = Aes256Gcm::new(&key_from_hex(&self.key).ok_or("Invalid key")?.into());
        let mut frame = Vec::with_capacity(SEALED_FRAME as usize);
        for i in start / FRAME..end.div_ceil(FRAME) {
            let at = i * FRAME;
            let len = FRAME.min(self.size - at);
            frame.clear();
            sealed.by_ref().take(len + 16).read_to_end(&mut frame).map_err(|e| e.to_string())?;
            let mut nonce = [0; 12];
            nonce[8..].copy_from_slice(&u32::try_from(i).map_err(|e| e.to_string())?.to_be_bytes());
            let plain = cipher.decrypt(&Nonce::from(nonce), &frame[..]).map_err(|_| "The file is damaged")?;
            if plain.len() as u64 != len {
                return Err("The file is not complete".into());
            }
            let part = start.saturating_sub(at) as usize..(end - at).min(len) as usize;
            out.write_all(&plain[part]).map_err(|e| e.to_string())?;
        }
        Ok(())
    }

    fn download(&self, dir: &Path) -> Result<PathBuf> {
        write_new(dir, &self.name, |file| self.read(0, self.size, file))
    }
}

/// Leaves nothing behind when it fails.
fn write_new(dir: &Path, name: &str, write: impl FnOnce(&mut File) -> Result<()>) -> Result<PathBuf> {
    std::fs::create_dir_all(dir).map_err(|e| e.to_string())?;
    let path = free_path(dir, name);
    let mut file = File::create(&path).map_err(|e| e.to_string())?;
    if let Err(e) = write(&mut file) {
        let _ = std::fs::remove_file(&path);
        return Err(e);
    }
    Ok(path)
}

fn key_from_hex(s: &str) -> Option<[u8; 32]> {
    let mut key = [0; 32];
    if s.len() != 64 || !s.bytes().all(|b| b.is_ascii_hexdigit()) {
        return None;
    }
    for (i, b) in key.iter_mut().enumerate() {
        *b = u8::from_str_radix(&s[2 * i..2 * i + 2], 16).ok()?;
    }
    Some(key)
}

/// The first and last byte a player asks for with "bytes=0-" or "bytes=0-1", at most 4 MiB. It asks again for the rest.
fn range(header: Option<&str>, size: u64) -> Option<(u64, u64)> {
    let (from, to) = header.unwrap_or("bytes=0-").strip_prefix("bytes=")?.split_once('-')?;
    let (from, to) = match (from, to) {
        ("", n) => (size.checked_sub(n.parse().ok()?)?, size),
        (n, "") => (n.parse().ok()?, size),
        (a, b) => (a.parse().ok()?, b.parse::<u64>().ok()?.checked_add(1)?.min(size)),
    };
    (from < to).then(|| (from, to.min(from + 4 * 1024 * 1024) - 1))
}

/// Plays a video or a sound while it is downloading. The page puts the Source as JSON in the address.
fn stream(request: Request<Vec<u8>>) -> Result<HttpResponse<Vec<u8>>> {
    let path = request.uri().path().trim_start_matches('/');
    let json = percent_encoding::percent_decode_str(path).decode_utf8().map_err(|e| e.to_string())?;
    let file: Source = serde_json::from_str(&json).map_err(|e| e.to_string())?;
    if !file.mime.starts_with("video/") && !file.mime.starts_with("audio/") {
        return Err("Not a video or a sound".into());
    }
    let header = request.headers().get("range").and_then(|h| h.to_str().ok());
    let (from, to) = range(header, file.size).ok_or("Invalid range")?;
    let mut body = Vec::with_capacity((to + 1 - from) as usize);
    file.read(from, to + 1, &mut body)?;
    HttpResponse::builder()
        .status(206)
        .header("Content-Type", &file.mime)
        .header("Accept-Ranges", "bytes")
        .header("Content-Range", format!("bytes {from}-{to}/{}", file.size))
        .header("Content-Length", body.len())
        .body(body)
        .map_err(|e| e.to_string())
}

/// Saves to the Downloads folder and shows the file there.
#[tauri::command(async)]
fn save_file(app: AppHandle, file: Source) -> Result<()> {
    let path = file.download(&downloads(&app)?)?;
    reveal(&app, path);
    Ok(())
}

fn downloads(app: &AppHandle) -> Result<PathBuf> {
    app.path().download_dir().map_err(|e| e.to_string())
}

fn reveal(app: &AppHandle, path: PathBuf) {
    // Not every Linux desktop can show a file in its folder. It is saved either way.
    let _ = app.opener().reveal_item_in_dir(path);
}

/// The system decides by the extension what to do with a file, and some start a program: Windows runs a .js, whose type
/// is text/javascript. The type comes from whoever made the note, so it doesn't count here.
fn opens_safely(name: &str) -> bool {
    const SAFE: &[&str] = &[
        "pdf", "txt", "md", "log", "csv", "json", "xml", "html", "htm", "svg", "png", "jpg", "jpeg", "gif", "webp", "avif", "heic", "bmp",
        "tif", "tiff", "mp4", "m4v", "mov", "webm", "mkv", "avi", "mp3", "m4a", "aac", "ogg", "opus", "wav", "flac",
    ];
    safe_name(name).rsplit_once('.').is_some_and(|(_, e)| SAFE.contains(&e.to_ascii_lowercase().as_str()))
}

/// Opens PDFs, text, web pages and media in the system's default app. Everything else is only saved.
#[tauri::command(async)]
fn open_file(app: AppHandle, file: Source) -> Result<()> {
    if !opens_safely(&file.name) {
        return save_file(app, file);
    }
    let path = file.download(&opened(&app)?)?;
    open_path(&app, path)
}

fn opened(app: &AppHandle) -> Result<PathBuf> {
    Ok(app.path().app_cache_dir().map_err(|e| e.to_string())?.join("opened"))
}

fn open_path(app: &AppHandle, path: PathBuf) -> Result<()> {
    app.opener().open_path(path.to_string_lossy(), None::<&str>).map_err(|e| e.to_string())
}

/// Saves or opens a file that isn't on any server. The page sends its content, and the rest in the headers.
#[tauri::command(async)]
fn local_file(app: AppHandle, request: tauri::ipc::Request) -> Result<()> {
    let tauri::ipc::InvokeBody::Raw(content) = request.body() else { return Err("Not a file".into()) };
    let header = |name| request.headers().get(name).and_then(|v| v.to_str().ok()).unwrap_or_default();
    let name = percent_encoding::percent_decode_str(header("name")).decode_utf8_lossy();
    let open = header("open") == "true" && opens_safely(&name);
    let dir = if open { opened(&app)? } else { downloads(&app)? };
    let path = write_new(&dir, &name, |file| file.write_all(content).map_err(|e| e.to_string()))?;
    if open {
        return open_path(&app, path);
    }
    reveal(&app, path);
    Ok(())
}

#[tauri::command(async)]
fn open_link(app: AppHandle, url: String) -> Result<()> {
    if !["https://", "http://", "mailto:"].iter().any(|known| url.starts_with(known)) {
        return Err("Unsupported address".into());
    }
    app.opener().open_url(url, None::<&str>).map_err(|e| e.to_string())
}

/// The title and description of a page, for a note that is only a link.
#[tauri::command(async)]
fn preview(url: String) -> Result<Option<preview::Preview>> {
    preview::fetch(&url, preview::public_only)
}

#[tauri::command(async)]
fn read_file(dropped: State<Dropped>, path: PathBuf) -> Result<Response> {
    if !dropped.0.lock().unwrap().contains(&path) {
        return Err("Not a dropped file".into());
    }
    std::fs::read(path).map(Response::new).map_err(|e| e.to_string())
}

/// The clipboard's image as PNG. WebKitGTK doesn't hand pasted images to web pages.
#[tauri::command(async)]
fn clipboard_image() -> Result<Response> {
    #[cfg(target_os = "linux")]
    {
        let image = arboard::Clipboard::new().and_then(|mut c| c.get_image()).map_err(|e| e.to_string())?;
        let mut out = Vec::new();
        let mut png = png::Encoder::new(&mut out, image.width as u32, image.height as u32);
        png.set_color(png::ColorType::Rgba);
        png.set_depth(png::BitDepth::Eight);
        png.write_header()
            .and_then(|mut w| w.write_image_data(&image.bytes))
            .map_err(|e| e.to_string())?;
        Ok(Response::new(out))
    }
    #[cfg(not(target_os = "linux"))]
    Err("Not needed on this system".into())
}

/// Compresses a picture to WebP where the webview can't, on a Mac. The page sends its RGBA pixels, and the rest in the headers.
#[tauri::command(async)]
fn encode_webp(request: tauri::ipc::Request) -> Result<Response> {
    let tauri::ipc::InvokeBody::Raw(pixels) = request.body() else { return Err("Not a picture".into()) };
    let header = |name| request.headers().get(name).and_then(|v| v.to_str().ok()?.parse().ok()).unwrap_or_default();
    to_webp(pixels, header("width"), header("height"), header("quality")).map(Response::new)
}

fn to_webp(pixels: &[u8], width: u32, height: u32, quality: u32) -> Result<Vec<u8>> {
    // The encoder reads as many pixels as the size says. WebP has at most 16383 on a side.
    if ![width, height].iter().all(|n| (1..=16_383).contains(n)) || pixels.len() != width as usize * height as usize * 4 {
        return Err("Not a picture".into());
    }
    let webp = webp::Encoder::from_rgba(pixels, width, height).encode_simple(false, quality.min(100) as f32);
    webp.map(|w| w.to_vec()).map_err(|e| format!("{e:?}"))
}

/// Called when the page has put the messages on screen. `NOTEHEIM_TIMING=1` prints how long opening took.
#[tauri::command]
fn ready(started: State<Started>) {
    if std::env::var_os("NOTEHEIM_TIMING").is_some() {
        println!("messages on screen after {} ms", started.0.elapsed().as_millis());
    }
}

fn show(app: &AppHandle) {
    if let Some(w) = app.get_webview_window("main") {
        let _ = w.unminimize();
        let _ = w.show();
        let _ = w.set_focus();
    }
}

/// Shows a reminder. The page scrolls to the note when it's pressed.
#[tauri::command]
fn notify(app: AppHandle, id: String, text: String) {
    // Waits until the notification is pressed or closed.
    std::thread::spawn(move || {
        let app_id = &app.config().identifier;
        let mut reminder = notify_rust::Notification::new();
        reminder.summary("Reminder").body(&text).action("default", "Open");
        // The name the installer gave to the shortcut in the Start menu. Critical ones wait on the screen.
        #[cfg(windows)]
        reminder.app_id(app_id).urgency(notify_rust::Urgency::Critical);
        #[cfg(target_os = "macos")]
        {
            let _ = notify_rust::set_application(app_id); // fails when called again
            reminder.sound_name("default");
        }
        #[cfg(target_os = "linux")]
        reminder.appname("Noteheim").icon(if std::env::var_os("FLATPAK_ID").is_some() { app_id } else { "noteheim" });
        match reminder.show() {
            Ok(shown) => {
                let _ = shown.wait_for_response(|response: &notify_rust::NotificationResponse| {
                    if !matches!(response, notify_rust::NotificationResponse::Closed(_)) {
                        show(&app);
                        let _ = app.emit("reminder", id);
                    }
                });
            }
            Err(e) => eprintln!("The reminder couldn't be shown: {e}"),
        }
    });
}

#[cfg(feature = "tray")]
fn tray(app: &tauri::App) -> tauri::Result<()> {
    use tauri::{
        menu::{Menu, MenuItem},
        tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent},
    };
    let open = MenuItem::with_id(app, "open", "Open Noteheim", true, None::<&str>)?;
    let quit = MenuItem::with_id(app, "quit", "Quit", true, None::<&str>)?;
    TrayIconBuilder::new()
        .icon(app.default_window_icon().expect("the bundle has an icon").clone())
        .tooltip("Noteheim")
        .menu(&Menu::with_items(app, &[&open, &quit])?)
        .show_menu_on_left_click(false)
        .on_menu_event(|app, e| if e.id == "quit" { app.exit(0) } else { show(app) })
        .on_tray_icon_event(|tray, e| {
            if let TrayIconEvent::Click { button: MouseButton::Left, button_state: MouseButtonState::Up, .. } = e {
                show(tray.app_handle());
            }
        })
        .build(app)?;
    Ok(())
}

/// Adds the app to "Open at Login" in System Settings, once, the first time it runs from an Applications folder. Whoever
/// removes it there won't get it back.
#[cfg(target_os = "macos")]
fn start_at_login(app: &tauri::App) -> std::result::Result<(), Box<dyn std::error::Error>> {
    use objc2_foundation::{NSString, NSURL};
    use objc2_service_management::{SMAppService, SMAppServiceStatus};
    let exe = std::env::current_exe()?;
    let home = app.path().home_dir()?;
    if !exe.starts_with("/Applications") && !exe.starts_with(home.join("Applications")) {
        return Ok(());
    }
    let agents = home.join("Library/LaunchAgents");
    // Left by 0.1.0. With both entries the app would start twice and show its window.
    let _ = std::fs::remove_file(agents.join("io.github.riki137.noteheim.plist"));
    // Versions up to 0.2.0 used a launch agent, which System Settings shows without the app's icon and as an "Item from
    // unidentified developer".
    let agent = agents.join("com.noteheim.desktop.plist");
    let added = app.path().app_data_dir()?.join("login-item-added");
    let wanted = if agent.exists() {
        let url = NSURL::fileURLWithPath(&NSString::from_str(agent.to_str().ok_or("path is not UTF-8")?));
        // SAFETY: a plain call with a valid file URL.
        let status = unsafe { SMAppService::statusForLegacyURL(&url) };
        status != SMAppServiceStatus::RequiresApproval // turned off in System Settings
    } else {
        !added.exists()
    };
    if wanted {
        // SAFETY: plain calls without arguments.
        unsafe { SMAppService::mainAppService().registerAndReturnError() }.map_err(|e| e.localizedDescription().to_string())?;
    }
    std::fs::create_dir_all(app.path().app_data_dir()?)?;
    std::fs::write(&added, "")?;
    if agent.exists() {
        std::fs::remove_file(&agent)?;
    }
    Ok(())
}

/// macOS can't pass `--hidden` to a login item, but it says so in the event that opens the app. The event is only there
/// while the app is starting, so this has to be called from `setup`.
#[cfg(target_os = "macos")]
fn opened_at_login() -> bool {
    use objc2::{msg_send, rc::Retained};
    use objc2_foundation::{NSAppleEventDescriptor, NSAppleEventManager};
    const PROP_DATA: u32 = u32::from_be_bytes(*b"prdt"); // keyAEPropData
    const LOGIN_ITEM: u32 = u32::from_be_bytes(*b"lgit"); // keyAELaunchedAsLogInItem
    let Some(event) = NSAppleEventManager::sharedAppleEventManager().currentAppleEvent() else { return false };
    // SAFETY: takes an AEKeyword, which is a u32, and returns a descriptor or nil.
    let data: Option<Retained<NSAppleEventDescriptor>> = unsafe { msg_send![&*event, paramDescriptorForKeyword: PROP_DATA] };
    data.is_some_and(|data| data.enumCodeValue() == LOGIN_ITEM)
}

fn main() {
    let started = Started(Instant::now());
    // The Windows installer runs this once. The slowest parts of the first launch, reading the webview from the disk
    // and creating its profile, are then over before anyone opens the app.
    let warm = std::env::args().any(|a| a == "--warm");
    // Started by the system at login. The window is ready but not shown until someone opens the app.
    let hidden = std::env::args().any(|a| a == "--hidden");
    if warm {
        std::thread::spawn(|| {
            std::thread::sleep(Duration::from_secs(30));
            std::process::exit(0); // never holds up the installer
        });
    }
    let mut remembered = StateFlags::all() - StateFlags::VISIBLE;
    if cfg!(target_os = "linux") {
        remembered -= StateFlags::SIZE | StateFlags::POSITION; // shell.rs does it
    }
    tauri::Builder::default()
        .plugin(tauri_plugin_single_instance::init(|app, _, _| show(app)))
        .plugin(tauri_plugin_opener::init())
        .plugin(tauri_plugin_updater::Builder::new().build())
        .plugin(tauri_plugin_window_state::Builder::default().with_state_flags(remembered).build())
        .manage(Dropped::default())
        .manage(started)
        .manage(update::Found::default())
        .invoke_handler(tauri::generate_handler![save_file, open_file, local_file, open_link, preview, read_file, clipboard_image, encode_webp, ready, notify, place::locate, update::updates, update::set_updates, update::check_update, update::install_update])
        // Linux refuses everything nobody answers. The system still asks where it has its own question.
        .on_permission_request(|_, kind| match kind {
            PermissionKind::Microphone | PermissionKind::Geolocation => PermissionResponse::Allow,
            _ => PermissionResponse::Default,
        })
        .register_asynchronous_uri_scheme_protocol("stream", |_, request, responder| {
            std::thread::spawn(move || {
                let failed = |_| HttpResponse::builder().status(400).body(Vec::new()).expect("a valid response");
                responder.respond(stream(request).unwrap_or_else(failed));
            });
        })
        .setup(move |app| {
            #[cfg(target_os = "macos")]
            let hidden = hidden || opened_at_login();
            if let Ok(dir) = app.path().app_cache_dir() {
                let _ = std::fs::remove_dir_all(dir.join("opened"));
            }
            let window = WebviewWindowBuilder::new(app, "main", WebviewUrl::default())
                .title("Noteheim")
                .inner_size(480.0, 760.0)
                .min_inner_size(320.0, 400.0)
                .prevent_overflow() // a 768 px high laptop would hide the text field under the taskbar
                // On Linux it gets its frame first, which GTK can't replace on a window that was already shown.
                .visible(!warm && !hidden && !cfg!(target_os = "linux"))
                .background_throttling(BackgroundThrottlingPolicy::Disabled) // reminders ring while it's hidden
                .on_page_load(move |window, page| {
                    #[cfg(any(target_os = "macos", target_os = "linux"))]
                    shell::refresh(&window);
                    if warm && page.event() == PageLoadEvent::Finished {
                        window.app_handle().exit(0);
                    }
                });
            // Everywhere but Linux the page receives dropped files itself, exactly as in a browser.
            #[cfg(not(target_os = "linux"))]
            let window = window.disable_drag_drop_handler();
            #[cfg(target_os = "macos")]
            let window = window.title_bar_style(tauri::TitleBarStyle::Overlay).hidden_title(true);
            #[cfg(not(target_os = "linux"))]
            let window = window.center();
            #[cfg(target_os = "linux")]
            let window = window.transparent(true).initialization_script(shell::buttons_script());
            let _window = window.build()?;
            #[cfg(any(target_os = "macos", target_os = "linux"))]
            if let Err(e) = shell::dress(&_window) {
                eprintln!("The window keeps its plain frame: {e}");
            }
            #[cfg(target_os = "linux")]
            if !warm && !hidden {
                _window.show()?;
            }
            #[cfg(feature = "tray")]
            if !warm {
                tray(app)?;
            }
            #[cfg(target_os = "macos")]
            if let Err(e) = start_at_login(app) {
                eprintln!("Noteheim won't start at login: {e}");
            }
            Ok(())
        })
        .on_window_event(|window, event| match event {
            tauri::WindowEvent::DragDrop(tauri::DragDropEvent::Drop { paths, .. }) => {
                window.state::<Dropped>().0.lock().unwrap().extend(paths.iter().cloned());
            }
            #[cfg(target_os = "macos")]
            tauri::WindowEvent::Resized(_) => {
                if let Some(window) = window.get_webview_window("main") {
                    shell::refresh(&window);
                }
            }
            #[cfg(target_os = "linux")]
            tauri::WindowEvent::CloseRequested { .. } => {
                if let Some(window) = window.get_webview_window("main") {
                    shell::remember(&window);
                }
            }
            // Stays in the Dock or the tray when its window closes, so opening it again is instant.
            #[cfg(any(target_os = "macos", feature = "tray"))]
            tauri::WindowEvent::CloseRequested { api, .. } => {
                api.prevent_close();
                let _ = window.hide();
            }
            _ => {}
        })
        .build(tauri::generate_context!())
        .expect("Noteheim could not start")
        .run(|_app, _event| {
            #[cfg(target_os = "macos")]
            if let tauri::RunEvent::Reopen { .. } = _event {
                show(_app);
            }
        });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn names_from_the_server_stay_in_the_folder() {
        assert_eq!(safe_name("../../.zshrc"), "_.._.zshrc");
        assert_eq!(safe_name(r"C:\x.exe"), "C__x.exe");
        assert_eq!(safe_name(".."), "file");
        assert_eq!(safe_name("Faktúra 1.pdf"), "Faktúra 1.pdf");
        assert!(free_path(Path::new("/nowhere"), "a/b").starts_with("/nowhere"));
    }

    #[test]
    fn programs_are_not_opened() {
        for ok in ["a.pdf", "Photo.JPG", "a.b.txt"] {
            assert!(opens_safely(ok), "{ok}");
        }
        for bad in ["a.js", "a.txt.exe", "a.exe. ", "a.command", "a.desktop", "a.lnk", "a.pdf:x.exe", "pdf", "", ".."] {
            assert!(!opens_safely(bad), "{bad}");
        }
    }

    #[test]
    fn pictures_become_webp_and_stay_transparent() {
        let pixels: Vec<u8> = (0..64 * 32).flat_map(|i| if i % 64 < 32 { [200, 30, 30, 255] } else { [0, 0, 0, 0] }).collect();
        let webp = to_webp(&pixels, 64, 32, 80).unwrap();
        assert_eq!((&webp[..4], &webp[8..12]), (&b"RIFF"[..], &b"WEBP"[..]));
        let back = webp::Decoder::new(&webp).decode().unwrap();
        assert_eq!((back.width(), back.height(), back.is_alpha()), (64, 32, true));
        assert!(back[0] > 170 && back[3] == 255 && back[63 * 4 + 3] == 0);
        for (width, height) in [(65, 32), (0, 0), (u32::MAX, u32::MAX)] {
            assert!(to_webp(&pixels, width, height, 80).is_err());
        }
        assert!(to_webp(&[], 0, 0, 80).is_err());
    }

    /// The same file is in web/tests/crypto.spec.ts.
    #[test]
    fn files_are_decrypted_from_any_point() {
        use sha2::{Digest, Sha256};
        let plain: Vec<u8> = (0..150_000u32).map(|i| (i % 251) as u8).collect();
        let cipher = Aes256Gcm::new(&[7; 32].into());
        let mut sealed = Vec::new();
        for (i, frame) in plain.chunks(FRAME as usize).enumerate() {
            let mut nonce = [0; 12];
            nonce[11] = i as u8;
            sealed.extend(cipher.encrypt(&Nonce::from(nonce), frame).unwrap());
        }
        let hash: String = Sha256::digest(&sealed).iter().map(|b| format!("{b:02x}")).collect();
        assert_eq!(hash, "c74b51dc2e9c9501456dd003770d8dab3b8945c4c5717e387ad673d4b1b2ae53");

        let file = |size| Source { url: String::new(), key: "07".repeat(32), size, mime: String::new(), name: String::new() };
        let read = |size, sealed: &[u8], from: u64, to: u64| {
            let mut out = Vec::new();
            file(size).decrypt(&sealed[(from / FRAME * SEALED_FRAME) as usize..], from, to, &mut out).map(|()| out)
        };
        for (from, to) in [(0, 150_000), (0, 2), (65_535, 65_537), (65_536, 131_072), (149_999, 150_000)] {
            assert_eq!(read(150_000, &sealed, from, to).unwrap(), plain[from as usize..to as usize], "{from}-{to}");
        }
        assert!(read(150_000, &sealed[..131_104], 0, 150_000).is_err()); // the last piece is missing
        assert!(read(140_000, &sealed, 0, 140_000).is_err());
        assert!(read(150_000, &sealed[SEALED_FRAME as usize..], 0, 10).is_err()); // pieces in another order
    }

    #[test]
    fn ranges() {
        assert_eq!(range(None, 10), Some((0, 9)));
        assert_eq!(range(Some("bytes=0-1"), 10), Some((0, 1)));
        assert_eq!(range(Some("bytes=4-99"), 10), Some((4, 9)));
        assert_eq!(range(Some("bytes=-3"), 10), Some((7, 9)));
        assert_eq!(range(Some("bytes=5-"), 1 << 30), Some((5, 4 * 1024 * 1024 + 4)));
        for bad in ["bytes=10-", "bytes=5-4", "bytes=x-", "bytes=0-18446744073709551615", "items=0-1"] {
            assert_eq!(range(Some(bad), 10), None, "{bad}");
        }
    }
}
