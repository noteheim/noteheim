//! The app on Windows and macOS: the web app in a window made by Tauri.

use crate::{
    files::{known_link, opens_safely, range, to_webp, write_new, Source},
    place, preview,
    update::tauri as update,
    Result,
};
use std::{
    io::Write,
    path::PathBuf,
    sync::atomic::{AtomicBool, Ordering},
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

struct Started(Instant);

/// The window is in full screen only because a picture is open in it.
#[derive(Default)]
pub struct Viewing(pub AtomicBool);

/// Plays a video or a sound while it is downloading. The page puts the Source as JSON in the address.
fn stream(request: Request<Vec<u8>>) -> Result<HttpResponse<Vec<u8>>> {
    let path = request.uri().path().trim_start_matches('/');
    let json = percent_encoding::percent_decode_str(path).decode_utf8().map_err(|e| e.to_string())?;
    let file: Source = serde_json::from_str(&json).map_err(|e| e.to_string())?;
    if !file.mime.starts_with("video/") && !file.mime.starts_with("audio/") {
        return Err("Not a video or a sound".into());
    }
    let header = request.headers().get("range").and_then(|h| h.to_str().ok());
    let (from, to) = range(header, file.size, 4 * 1024 * 1024).ok_or("Invalid range")?;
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
    let _ = app.opener().reveal_item_in_dir(path);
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
    if !known_link(&url) {
        return Err("Unsupported address".into());
    }
    app.opener().open_url(url, None::<&str>).map_err(|e| e.to_string())
}

/// The title and description of a page, for a note that is only a link.
#[tauri::command(async)]
fn preview(url: String) -> Result<Option<preview::Preview>> {
    preview::fetch(&url, preview::public_only)
}

/// The page sends the RGBA pixels, and the rest in the headers.
#[tauri::command(async)]
fn encode_webp(request: tauri::ipc::Request) -> Result<Response> {
    let tauri::ipc::InvokeBody::Raw(pixels) = request.body() else { return Err("Not a picture".into()) };
    let header = |name| request.headers().get(name).and_then(|v| v.to_str().ok()?.parse().ok()).unwrap_or_default();
    to_webp(pixels, header("width"), header("height"), header("quality")).map(Response::new)
}

/// Called when the page has put the messages on screen. `NOTEHEIM_TIMING=1` prints how long opening took.
#[tauri::command]
fn ready(started: State<Started>) {
    if std::env::var_os("NOTEHEIM_TIMING").is_some() {
        println!("messages on screen after {} ms", started.0.elapsed().as_millis());
    }
}

#[tauri::command]
fn fullscreen(app: AppHandle, on: bool) {
    view(&app, on);
}

/// Covers the screen for a picture, and gives the window its size back. On a Mac without a space of its own, which takes
/// long to open. A window that was in full screen before stays there.
fn view(app: &AppHandle, on: bool) {
    let Some(w) = app.get_webview_window("main") else { return };
    let viewing = &app.state::<Viewing>().0;
    if on == viewing.load(Ordering::Relaxed) || on && w.is_fullscreen().unwrap_or(false) {
        return;
    }
    viewing.store(on, Ordering::Relaxed);
    let _ = w.set_simple_fullscreen(on);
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
    use objc2_service_management::SMAppService;
    let exe = std::env::current_exe()?;
    let home = app.path().home_dir()?;
    if !exe.starts_with("/Applications") && !exe.starts_with(home.join("Applications")) {
        return Ok(());
    }
    let added = app.path().app_data_dir()?.join("login-item-added");
    if added.exists() {
        return Ok(());
    }
    // SAFETY: plain calls without arguments.
    unsafe { SMAppService::mainAppService().registerAndReturnError() }.map_err(|e| e.localizedDescription().to_string())?;
    std::fs::create_dir_all(app.path().app_data_dir()?)?;
    std::fs::write(&added, "")?;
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

pub fn run() {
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
    // Older versions had the frame of the system on Windows, and it would come back.
    let remembered = StateFlags::all() - StateFlags::VISIBLE - StateFlags::DECORATIONS;
    tauri::Builder::default()
        .plugin(tauri_plugin_single_instance::init(|app, _, _| show(app)))
        .plugin(tauri_plugin_opener::init())
        .plugin(tauri_plugin_updater::Builder::new().build())
        .plugin(tauri_plugin_window_state::Builder::default().with_state_flags(remembered).build())
        .manage(started)
        .manage(Viewing::default())
        .manage(update::Found::default())
        .invoke_handler(tauri::generate_handler![save_file, open_file, local_file, open_link, preview, encode_webp, ready, fullscreen, notify, place::locate, update::updates, update::set_updates, update::check_update, update::install_update])
        // The system still asks where it has its own question.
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
                .visible(!cfg!(windows) && !warm && !hidden)
                .background_throttling(BackgroundThrottlingPolicy::Disabled) // reminders ring while it's hidden
                .on_page_load(move |window, page| {
                    crate::shell::refresh(&window);
                    if warm && page.event() == PageLoadEvent::Finished {
                        window.app_handle().exit(0);
                    }
                });
            // The page receives dropped files itself, exactly as in a browser.
            let window = window.disable_drag_drop_handler();
            #[cfg(target_os = "macos")]
            let window = window.title_bar_style(tauri::TitleBarStyle::Overlay).hidden_title(true);
            #[cfg(windows)]
            let window = window
                .scroll_bar_style(tauri::webview::ScrollBarStyle::FluentOverlay)
                .browser_accelerator_keys(false) // F5, Ctrl+P
                .decorations(false)
                .min_inner_size(400.0, 400.0); // the window buttons take a third of it
            // The page is transparent there, see web/src/shell.css. Windows 10 has nothing to put behind it.
            #[cfg(windows)]
            let window = if windows_version::OsVersion::current().build >= 22000 {
                use tauri::window::{Color, Effect, EffectsBuilder};
                window
                    .transparent(true)
                    .background_color(Color(0, 0, 0, 0)) // white without it
                    .effects(EffectsBuilder::new().effect(Effect::Mica).build())
                    // Before the page is first painted, which is before its own scripts run.
                    .initialization_script("new MutationObserver((_, o) => document.documentElement && (document.documentElement.classList.add('mica', 'windows'), o.disconnect())).observe(document, { childList: true })")
            } else {
                window
            };
            let window = window.center().build()?;
            if let Err(e) = crate::shell::dress(&window) {
                eprintln!("The window keeps its plain frame: {e}");
            }
            // Only now does it have its material. Until then one could see through it.
            #[cfg(windows)]
            if !warm && !hidden {
                window.show()?;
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
            tauri::WindowEvent::Resized(_) => {
                if let Some(window) = window.get_webview_window("main") {
                    crate::shell::refresh(&window);
                }
            }
            // Stays in the Dock or the tray when its window closes, so opening it again is instant.
            #[cfg(any(target_os = "macos", feature = "tray"))]
            tauri::WindowEvent::CloseRequested { api, .. } => {
                api.prevent_close();
                view(window.app_handle(), false);
                let _ = window.hide();
            }
            _ => {}
        })
        .build(tauri::generate_context!())
        .expect("Noteheim could not start")
        .run(|app, event| match event {
            // Otherwise the next start would have the size of the screen.
            tauri::RunEvent::ExitRequested { .. } => view(app, false),
            #[cfg(target_os = "macos")]
            tauri::RunEvent::Reopen { .. } => show(app),
            _ => {}
        });
}
