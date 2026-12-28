mod auth;
mod db;
mod files;
mod hub;
mod links;
mod polls;
mod push;
mod socket;
mod sync;
mod update;

use axum::{
    extract::DefaultBodyLimit,
    http::{header, HeaderMap, HeaderValue, Method, Request, StatusCode, Uri},
    response::{IntoResponse, Response},
    routing::{delete, get, patch, post, put},
    Json, Router,
};
use hyper::{body::Incoming, server::conn::http1};
use hyper_util::{
    rt::{TokioIo, TokioTimer},
    service::TowerToHyperService,
};
use rusqlite::Connection;
use std::{
    io::{Read, Write},
    net::TcpStream,
    os::fd::AsFd,
    path::PathBuf,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex,
    },
    time::Duration,
};
use tokio::{io::AsyncWriteExt, sync::Notify};
use tower::ServiceExt;
use tower_http::{cors::CorsLayer, timeout::RequestBodyTimeoutLayer};

/// How long a connection may wait for the next request, or for the rest of one. Longer than proxies keep theirs open
/// (Caddy 2 minutes, Cloudflare Tunnel 90 seconds), so that they never send a request into a closed one. A WebSocket may
/// be silent for as long.
const IDLE: Duration = Duration::from_secs(150);
/// How long a client may go on sending a request that was refused before all of it was here.
const REFUSED: Duration = Duration::from_secs(60);

pub struct App {
    db: Mutex<Connection>,
    dir: PathBuf,
    hub: hub::Hub,
    /// Fires when the time of a reminder could be earlier than the one that push.rs waits for.
    reminders: Notify,
    tasks: tokio::runtime::Handle,
    limits: auth::Limits,
}

pub struct Error(StatusCode, String);
pub type Result<T> = std::result::Result<T, Error>;

impl Error {
    fn bad(m: &str) -> Self {
        Self(StatusCode::BAD_REQUEST, m.into())
    }
    fn conflict(m: &str) -> Self {
        Self(StatusCode::CONFLICT, m.into())
    }
    fn unauthorized() -> Self {
        Self(StatusCode::UNAUTHORIZED, "Please sign in".into())
    }
    fn not_found() -> Self {
        Self(StatusCode::NOT_FOUND, "Not found".into())
    }
    fn internal(m: String) -> Self {
        eprintln!("error: {m}");
        Self(StatusCode::INTERNAL_SERVER_ERROR, "Something went wrong on the server".into())
    }
}
impl From<rusqlite::Error> for Error {
    fn from(e: rusqlite::Error) -> Self {
        if e.sqlite_error_code() == Some(rusqlite::ErrorCode::DiskFull) {
            return std::io::Error::from(std::io::ErrorKind::StorageFull).into();
        }
        Self::internal(format!("database: {e}"))
    }
}
impl From<std::io::Error> for Error {
    fn from(e: std::io::Error) -> Self {
        if e.kind() == std::io::ErrorKind::StorageFull {
            eprintln!("error: {e}");
            return Self(StatusCode::INSUFFICIENT_STORAGE, "The server's disk is full".into());
        }
        Self::internal(format!("disk: {e}"))
    }
}
impl IntoResponse for Error {
    fn into_response(self) -> Response {
        (self.0, Json(serde_json::json!({ "error": self.1 }))).into_response()
    }
}

#[derive(rust_embed::RustEmbed)]
#[folder = "../web/dist"]
struct Web;

/// The web app, embedded in the binary. Text files also have a .gz twin made by the web build.
async fn web(uri: Uri, headers: HeaderMap) -> Response {
    let path = uri.path().trim_start_matches('/');
    if path.starts_with("api/") {
        return Error::not_found().into_response();
    }
    let path = if path.is_empty() || (!path.contains('.') && Web::get(path).is_none()) { "index.html" } else { path };
    let gzip = headers.get(header::ACCEPT_ENCODING).is_some_and(|v| v.to_str().is_ok_and(|v| v.contains("gzip")));
    let zipped = if gzip { Web::get(&format!("{path}.gz")) } else { None };
    let encoding = zipped.is_some().then(|| HeaderValue::from_static("gzip"));
    let Some(file) = zipped.or_else(|| Web::get(path)) else {
        return Error::not_found().into_response();
    };
    let etag = format!("\"{}\"", &auth::hex(&file.metadata.sha256_hash())[..32]);
    let mime = match path.rsplit('.').next().unwrap_or("") {
        "html" => "text/html; charset=utf-8",
        "js" => "text/javascript",
        "css" => "text/css",
        "svg" => "image/svg+xml",
        "png" => "image/png",
        "webp" => "image/webp",
        "json" => "application/json",
        "webmanifest" => "application/manifest+json",
        _ => "application/octet-stream",
    };
    let cache = if path.starts_with("assets/") { "public, max-age=31536000, immutable" } else { "no-cache" };
    let fresh = headers.get(header::IF_NONE_MATCH).is_some_and(|v| v.as_bytes() == etag.as_bytes());
    let mut res = if fresh { StatusCode::NOT_MODIFIED.into_response() } else { file.data.into_response() };
    let h = res.headers_mut();
    h.insert(header::CONTENT_TYPE, HeaderValue::from_static(mime));
    h.insert(header::CACHE_CONTROL, HeaderValue::from_static(cache));
    h.insert(header::VARY, HeaderValue::from_static("Accept-Encoding"));
    h.insert(header::X_CONTENT_TYPE_OPTIONS, HeaderValue::from_static("nosniff"));
    h.insert(header::REFERRER_POLICY, HeaderValue::from_static("no-referrer"));
    h.insert(
        header::CONTENT_SECURITY_POLICY,
        HeaderValue::from_static(
            "default-src 'self'; script-src 'self' 'wasm-unsafe-eval'; img-src 'self' blob: data:; media-src 'self' blob:; \
             connect-src 'self' https://raw.githubusercontent.com https://tiles.openfreemap.org; \
             style-src 'self' 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'",
        ),
    );
    if let Ok(v) = etag.parse() {
        h.insert(header::ETAG, v);
    }
    if let Some(e) = encoding {
        h.insert(header::CONTENT_ENCODING, e);
    }
    res
}

fn router(app: Arc<App>) -> Router {
    // The desktop app serves its UI from its own origin and signs in with a token. Cookies are not
    // allowed cross-origin, so this gives no access to browser sessions.
    let cors = CorsLayer::new()
        .allow_origin(["tauri://localhost", "http://tauri.localhost", "https://tauri.localhost"].map(HeaderValue::from_static))
        .allow_methods([Method::GET, Method::POST, Method::PUT, Method::PATCH, Method::DELETE])
        .allow_headers([header::AUTHORIZATION, header::CONTENT_TYPE])
        .max_age(Duration::from_secs(86400));
    Router::new()
        .route("/api/status", get(auth::status))
        .route("/api/setup", post(auth::setup))
        .route("/api/login", post(auth::login))
        .route("/api/logout", post(auth::logout))
        .route("/api/me", get(auth::me))
        .route("/api/key", put(auth::put_key))
        .route("/api/password", post(auth::password))
        .route("/api/sessions", get(auth::sessions))
        .route("/api/sessions/{id}", delete(auth::revoke))
        .route("/api/pair", post(auth::pair))
        .route("/api/pair/claim", post(auth::claim))
        .route("/api/users", get(auth::users).post(auth::add_user))
        .route("/api/users/{id}", delete(auth::remove_user))
        .route("/api/events", get(sync::events))
        .route("/api/messages", get(sync::list).put(sync::put).layer(DefaultBodyLimit::max(1_900_000)))
        .route("/api/messages/{id}", patch(sync::edit).delete(sync::delete).layer(DefaultBodyLimit::max(4 << 20)))
        .route("/api/messages/{id}/poll", get(polls::get).put(polls::start))
        .route("/api/messages/{id}/poll/vote", put(polls::vote))
        .route("/api/messages/{id}/poll/options", post(polls::add_option))
        // The ids of up to 10,000 votes
        .route("/api/messages/{id}/poll/options/{n}", delete(polls::remove_option).layer(DefaultBodyLimit::max(1 << 20)))
        .route("/api/push", get(push::status).put(push::subscribe).delete(push::unsubscribe).layer(DefaultBodyLimit::max(2 << 20)))
        .route("/api/files", post(files::create))
        .route("/api/files/{id}", patch(files::upload).layer(DefaultBodyLimit::disable()))
        .route("/api/files/{id}/thumb", put(files::put_thumb).layer(DefaultBodyLimit::max(1 << 20)))
        .route("/api/links", get(links::all))
        .route("/api/links/{target}", get(links::get).put(links::put).layer(DefaultBodyLimit::max(1 << 20)))
        .route("/api/links/{target}/{which}", put(links::create).delete(links::revoke).layer(DefaultBodyLimit::max(1 << 20)))
        .route("/api/shared/{token}", get(links::shared).put(links::put_shared).post(links::post_shared)) // this one and the next two are public
        .route("/api/shared/{token}/file", get(files::shared))
        .route("/api/shared/{token}/live", get(links::live))
        .route("/files/{id}", get(files::get_file))
        .route("/thumbs/{id}", get(files::get_thumb))
        .fallback(web)
        // Whoever isn't signed in can only send little, because it is kept in memory until all of it is here.
        .layer(DefaultBodyLimit::max(64 << 10))
        .layer(RequestBodyTimeoutLayer::new(Duration::from_secs(60)))
        .layer(cors)
        .with_state(app)
}

fn env(name: &str) -> Option<String> {
    std::env::var(name).ok().filter(|v| !v.is_empty())
}

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let port = env("NOTEHEIM_PORT").unwrap_or_else(|| "8080".into());
    let dir = PathBuf::from(env("NOTEHEIM_DATA").unwrap_or_else(|| "/data".into()));
    if args != ["health"] {
        update::resume(&dir, args.is_empty());
    }
    let result = match args.iter().map(String::as_str).collect::<Vec<_>>()[..] {
        [] => tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .max_blocking_threads(16)
            .thread_stack_size(512 * 1024)
            .build()
            .map_err(Error::from)
            .and_then(|rt| rt.block_on(serve(dir, &port))),
        ["health"] => health(&port),
        ["passwd", name] => passwd(dir, name),
        ["erase", name] => erase(dir, name),
        _ => Err(Error::bad("Usage: noteheim [health | passwd <name> | erase <name>]")),
    };
    if let Err(e) = result {
        eprintln!("{}", e.1);
        std::process::exit(1);
    }
}

async fn serve(dir: PathBuf, port: &str) -> Result<()> {
    let mut db = db::open(&dir)?;
    if let (Some(name), Some(password)) = (env("NOTEHEIM_USER"), env("NOTEHEIM_PASSWORD")) {
        if db.query_row("SELECT NOT EXISTS(SELECT 1 FROM user)", [], |r| r.get(0))? {
            let hash = auth::hash_password(&db, &name, &password)?;
            auth::first_user(&mut db, &name, &hash)?;
            println!("Created the account \"{name}\"");
        }
    }
    let app = Arc::new(App {
        db: Mutex::new(db),
        dir,
        hub: hub::Hub::default(),
        reminders: Notify::new(),
        tasks: tokio::runtime::Handle::current(),
        limits: auth::Limits::default(),
    });
    let gc = app.clone();
    tokio::spawn(async move {
        let _ = gc.collect_strays().await;
        loop {
            let _ = gc.collect_abandoned().await;
            tokio::time::sleep(Duration::from_secs(3600)).await;
        }
    });
    tokio::spawn(app.clone().push_reminders());
    tokio::spawn(app.clone().update());
    // Dual-stack where the host has IPv6, IPv4 otherwise.
    let listener = match tokio::net::TcpListener::bind(format!("[::]:{port}")).await {
        Ok(l) => l,
        Err(_) => tokio::net::TcpListener::bind(format!("0.0.0.0:{port}")).await?,
    };
    println!("Noteheim {} is listening on port {port}", env!("CARGO_PKG_VERSION"));
    update::started(&app.dir);
    let mut term = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())?;
    tokio::select! {
        _ = accept(listener, router(app.clone())) => {}
        _ = term.recv() => {}
        _ = tokio::signal::ctrl_c() => {}
    }
    // WebSockets never end by themselves, so stop at once. Committed data is already on disk.
    let _db = app.db.lock();
    std::process::exit(0)
}

/// Like axum::serve, which has no timeouts. Connections that never send anything would stay open forever.
async fn accept(listener: tokio::net::TcpListener, router: Router) {
    let mut http = http1::Builder::new();
    http.timer(TokioTimer::new()).header_read_timeout(IDLE).max_buf_size(64 * 1024);
    loop {
        let Ok((tcp, _)) = listener.accept().await else {
            tokio::time::sleep(Duration::from_millis(100)).await; // too many open files, for example
            continue;
        };
        let _ = tcp.set_nodelay(true); // small events must leave immediately
        let (http, router) = (http.clone(), router.clone());
        tokio::spawn(async move {
            let rest = tcp.as_fd().try_clone_to_owned();
            let upgraded = Arc::new(AtomicBool::new(false));
            let u = upgraded.clone();
            let service = ServiceExt::<Request<Incoming>>::map_response(router, move |res: Response| {
                u.fetch_or(res.status() == StatusCode::SWITCHING_PROTOCOLS, Ordering::Relaxed);
                res
            });
            // An error is only a lost connection.
            let _ = http.serve_connection(TokioIo::new(tcp), TowerToHyperService::new(service)).with_upgrades().await;
            if upgraded.load(Ordering::Relaxed) {
                return; // a WebSocket goes on with it, see socket.rs
            }
            if let Ok(rest) = rest.and_then(|fd| tokio::net::TcpStream::from_std(fd.into())) {
                hang_up(rest).await;
            }
        });
    }
}

/// Closed with something unread, a connection breaks while the client is still sending. It would never see that its
/// request is too large, and send it again and again.
async fn hang_up(mut tcp: tokio::net::TcpStream) {
    let _ = tcp.shutdown().await;
    let _ = tokio::time::timeout(REFUSED, tokio::io::copy(&mut tcp, &mut tokio::io::sink())).await;
}

/// Docker health check: the image has no shell or curl.
fn health(port: &str) -> Result<()> {
    let mut s = TcpStream::connect(format!("127.0.0.1:{port}"))?;
    s.set_read_timeout(Some(Duration::from_secs(3)))?;
    s.write_all(b"GET /api/status HTTP/1.0\r\n\r\n")?;
    let mut buf = [0u8; 12];
    s.read_exact(&mut buf)?;
    if buf.ends_with(b"200") { Ok(()) } else { Err(Error::bad("unhealthy")) }
}

fn passwd(dir: PathBuf, name: &str) -> Result<()> {
    println!("New password for {name} (it is shown while you type):");
    let mut password = String::new();
    std::io::stdin().read_line(&mut password)?;
    let db = db::open(&dir)?;
    let hash = auth::hash_password(&db, name, password.trim_end_matches(['\r', '\n']))?;
    if db.execute("UPDATE user SET password_hash = ? WHERE name = ?", [&hash, name])? == 0 {
        return Err(Error::bad("There is no account with that name"));
    }
    db.execute("DELETE FROM session WHERE user_id = (SELECT id FROM user WHERE name = ?)", [name])?;
    println!("Password changed. Every device has to sign in again.");
    println!("The notes are encrypted and this server can't read them. Sign in first on a device that was signed in");
    println!("until now, it still has their key. If there is none, the notes are lost and `noteheim erase {name}`");
    println!("lets the account start over.");
    Ok(())
}

/// For an account whose password is forgotten and that has no device left.
fn erase(dir: PathBuf, name: &str) -> Result<()> {
    println!("This deletes all notes and files of {name}. Type the name again to continue:");
    let mut answer = String::new();
    std::io::stdin().read_line(&mut answer)?;
    if answer.trim() != name {
        return Err(Error::bad("Nothing was deleted"));
    }
    let mut db = db::open(&dir)?;
    let tx = db.transaction()?;
    let user: i64 = tx
        .query_row("SELECT id FROM user WHERE name = ?", [name], |r| r.get(0))
        .map_err(|_| Error::bad("There is no account with that name"))?;
    let files = files::ids(&tx, "DELETE FROM file WHERE user_id = ? RETURNING id", user)?;
    for table in ["message", "session", "link", "shared"] {
        tx.execute(&format!("DELETE FROM {table} WHERE user_id = ?"), [user])?;
    }
    tx.execute("UPDATE user SET key = NULL, last_seq = 0 WHERE id = ?", [user])?;
    tx.commit()?;
    files.iter().for_each(|f| files::unlink(&dir, f));
    println!("Deleted. The account can sign in again and starts empty.");
    Ok(())
}
