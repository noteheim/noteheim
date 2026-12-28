use crate::{
    db::{create_user, now, Op},
    files, push, App, Error, Result,
};
use argon2::{Algorithm, Argon2, Params, Version};
use axum::{
    extract::{FromRequestParts, Path, State},
    http::{header, request::Parts, HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    Json,
};
use ring::{
    digest::{digest, SHA256},
    hmac,
};
use rusqlite::{params, Connection, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    collections::{HashMap, HashSet},
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};

const PAIR_TTL: Duration = Duration::from_secs(300);
const COOKIE_AGE: u32 = 400 * 24 * 3600; // the longest browsers accept
const MAX_FAILS: u32 = 5;
/// A minute, for one link.
const MAX_WRITES: u32 = 120;
const LOCKOUT: Duration = Duration::from_secs(30);
/// How exactly the list of devices knows when one was here. Writing it down every time would wear out the disk.
const SEEN: i64 = 600_000;

#[derive(Default)]
pub struct Limits {
    pairs: Mutex<HashMap<String, Pair>>,
    fails: Mutex<HashMap<String, (u32, Instant)>>,
    writes: Mutex<HashMap<String, (u32, Instant)>>,
    /// Token hashes that were right once. Whoever has one may send long requests. What happens then is checked again.
    known: Mutex<HashSet<String>>,
}

struct Pair {
    user: i64,
    session: i64,
    at: Instant,
    key: String,
}

impl Limits {
    /// Counts a guess before it is checked, so parallel ones can't slip past the limit. An account that exists is
    /// always counted. Other names only up to a point, otherwise anyone could fill the memory with them.
    // ponytail: counted per name, because the client address is unreliable behind a proxy. Someone
    // could keep a name locked for new logins; devices already signed in are not affected.
    fn attempt(&self, key: String, exists: bool) -> Result<()> {
        let mut fails = self.fails.lock().unwrap();
        fails.retain(|_, (_, at)| at.elapsed() < LOCKOUT);
        if !exists && fails.len() >= 1000 {
            return Ok(());
        }
        let f = fails.entry(key).or_insert((0, Instant::now()));
        if f.0 >= MAX_FAILS {
            return Err(Error(StatusCode::TOO_MANY_REQUESTS, "Too many attempts. Wait 30 seconds.".into()));
        }
        *f = (f.0 + 1, Instant::now());
        Ok(())
    }

    /// Somebody without an account changes a checklist. Only for links that exist, so the memory can't be filled.
    pub fn write(&self, token: &str) -> Result<()> {
        let mut writes = self.writes.lock().unwrap();
        writes.retain(|_, (_, since)| since.elapsed() < Duration::from_secs(60));
        let w = writes.entry(token.into()).or_insert((0, Instant::now()));
        if w.0 >= MAX_WRITES {
            return Err(Error(StatusCode::TOO_MANY_REQUESTS, "Too many changes. Wait a minute.".into()));
        }
        w.0 += 1;
        Ok(())
    }

    fn succeeded(&self, key: &str) {
        self.fails.lock().unwrap().remove(key);
    }
}

pub fn random_hex<const N: usize>() -> String {
    let mut b = [0u8; N];
    getrandom::fill(&mut b).expect("system randomness");
    hex(&b)
}

pub fn hex(b: &[u8]) -> String {
    b.iter().map(|b| format!("{b:02x}")).collect()
}

fn token_hash(token: &str) -> String {
    hex(digest(&SHA256, token.as_bytes()).as_ref())
}

/// Devices stretch the password with Argon2id and send a key derived from it, so a fast hash is enough here.
fn auth_hash(auth: &str) -> Result<String> {
    if auth.len() != 64 || !auth.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f')) {
        return Err(Error::bad("Invalid sign-in"));
    }
    Ok(token_hash(auth))
}

/// Goes into every password's salt, so that the same name and password give another key on another server.
fn server_id(db: &Connection) -> Result<String> {
    Ok(db.query_row("SELECT id FROM server", [], |r| r.get(0))?)
}

/// What a device sends instead of the password, see web/src/lib/crypto.ts.
// ponytail: devices also apply Unicode NFC. Terminals and .env files give composed letters already.
fn auth_from_password(server: &str, name: &str, password: &str) -> Result<String> {
    let salt = digest(&SHA256, format!("noteheim\n{server}\n{}", name.trim().to_ascii_lowercase()).as_bytes());
    let mut root = [0u8; 32];
    Argon2::new(Algorithm::Argon2id, Version::V0x13, Params::new(65536, 3, 1, None).expect("valid params"))
        .hash_password_into(password.as_bytes(), salt.as_ref(), &mut root)
        .map_err(|e| Error::internal(e.to_string()))?;
    Ok(hex(hmac::sign(&hmac::Key::new(hmac::HMAC_SHA256, &root), b"auth").as_ref()))
}

/// For passwords typed on the server.
pub fn hash_password(db: &Connection, name: &str, password: &str) -> Result<String> {
    if password.chars().count() < 8 {
        return Err(Error::bad("The password needs at least 8 characters"));
    }
    auth_hash(&auth_from_password(&server_id(db)?, name, password)?)
}

fn check_name(name: &str) -> Result<String> {
    let name = name.trim();
    if name.is_empty() || name.chars().count() > 64 {
        return Err(Error::bad("The name needs 1 to 64 characters"));
    }
    Ok(name.to_string())
}

/// The signed-in account, from the web cookie or a native app's bearer token.
#[derive(Clone, Copy)]
pub struct User {
    pub id: i64,
    pub session: i64,
    is_admin: bool,
}

impl User {
    /// Of a public link of this account.
    pub fn visitor(id: i64) -> Self {
        Self { id, session: 0, is_admin: false }
    }
}

/// The token next to our name. Browsers can't send other headers with a WebSocket.
pub fn protocol(headers: &HeaderMap) -> Option<&str> {
    headers.get(header::SEC_WEBSOCKET_PROTOCOL)?.to_str().ok()?.strip_prefix("noteheim,").map(str::trim)
}

fn token(headers: &HeaderMap) -> Option<&str> {
    if let Some(v) = headers.get(header::AUTHORIZATION) {
        return v.to_str().ok()?.strip_prefix("Bearer ");
    }
    protocol(headers).or_else(|| cookie_token(headers))
}

fn cookie_token(headers: &HeaderMap) -> Option<&str> {
    headers
        .get_all(header::COOKIE)
        .iter()
        .filter_map(|v| v.to_str().ok())
        .flat_map(|v| v.split(';'))
        .find_map(|c| c.trim().strip_prefix("noteheim="))
}

/// What a request is signed in with. [`App::signed_in`] looks who it is, together with everything else.
#[derive(Clone)]
pub struct Auth {
    column: &'static str,
    value: String,
}

impl Auth {
    fn token(token: &str) -> Self {
        Self { column: "token_hash", value: token_hash(token) }
    }

    /// For a WebSocket. Other pages can open one with the cookie of a browser and read what comes, so it has to be ours.
    pub fn socket(headers: &HeaderMap) -> Result<Self> {
        let auth = Self::token(token(headers).ok_or_else(Error::unauthorized)?);
        let host = |name| headers.get(name).and_then(|v| v.to_str().ok());
        let page = host("origin").and_then(|o| o.split_once("://")).map(|(_, host)| host);
        if headers.contains_key(header::AUTHORIZATION)
            || protocol(headers).is_some()
            || page.is_some() && (page == host("host") || page == host("x-forwarded-host"))
        {
            return Ok(auth);
        }
        Err(Error(StatusCode::FORBIDDEN, "The proxy in front of the server has to pass on the Host header".into()))
    }

    fn find(&self, db: &Connection) -> Result<(User, i64, i64)> {
        db.prepare_cached(&format!(
            "SELECT u.id, s.id, is_admin, last_seq, last_seen FROM session s JOIN user u ON u.id = user_id WHERE {} = ?",
            self.column
        ))?
        .query_row([&self.value], |r| Ok((User { id: r.get(0)?, session: r.get(1)?, is_admin: r.get(2)? }, r.get(3)?, r.get(4)?)))
        .optional()?
        .ok_or_else(Error::unauthorized)
    }
}

impl FromRequestParts<Arc<App>> for Auth {
    type Rejection = Error;
    async fn from_request_parts(parts: &mut Parts, app: &Arc<App>) -> Result<Self> {
        let auth = Self::token(token(&parts.headers).ok_or_else(Error::unauthorized)?);
        if !app.limits.known.lock().unwrap().contains(&auth.value) {
            let a = auth.clone();
            app.run(move |db| a.find(db)).await?;
            app.limits.known.lock().unwrap().insert(auth.value.clone());
        }
        Ok(auth)
    }
}

/// Whoever may read media: a signed-in account, or a media key in the URL.
pub struct MediaAuth(pub Auth);

impl FromRequestParts<Arc<App>> for MediaAuth {
    type Rejection = Error;
    async fn from_request_parts(parts: &mut Parts, _: &Arc<App>) -> Result<Self> {
        let key = parts.uri.query().and_then(|q| q.split('&').find_map(|p| p.strip_prefix("k=")));
        Ok(Self(match key {
            Some(key) => Auth { column: "media_key", value: key.into() },
            None => Auth::token(token(&parts.headers).ok_or_else(Error::unauthorized)?),
        }))
    }
}

impl App {
    /// Something a signed-in account does, see [`Op`].
    pub async fn signed_in<T: Send + 'static>(self: &Arc<Self>, auth: Auth, f: impl FnOnce(&Op) -> Result<T> + Send + 'static) -> Result<T> {
        let who = move |db: &Connection| {
            let (user, seq, seen) = auth.find(db)?;
            Ok((user, seq, seen))
        };
        self.act(who, move |op, seen| {
            if now() - seen > SEEN {
                op.db.execute("UPDATE session SET last_seen = ? WHERE id = ?", [now(), op.user.session])?;
            }
            f(op)
        })
        .await
    }
}

#[derive(Deserialize)]
pub struct Credentials {
    name: String,
    /// Derived from the password, which never leaves the device.
    auth: String,
    #[serde(flatten)]
    device: Device,
}

#[derive(Deserialize)]
pub struct Device {
    #[serde(default)]
    device: String,
    /// Native apps get the token in the response, browsers get an HttpOnly cookie.
    #[serde(default)]
    native: bool,
}

fn cookie(headers: &HeaderMap, value: &str, age: u32) -> String {
    let https = headers.get("x-forwarded-proto").is_some_and(|v| v.as_bytes().starts_with(b"https"));
    let secure = if https { "; Secure" } else { "" };
    format!("noteheim={value}; Path=/; HttpOnly; SameSite=Strict; Max-Age={age}{secure}")
}

/// `key` is the account's key, encrypted. Null until a device creates it.
async fn start_session(app: &Arc<App>, headers: &HeaderMap, user: i64, device: Device, key: Option<String>) -> Result<Response> {
    let (token, media_key) = (random_hex::<32>(), random_hex::<16>());
    let (hash, media) = (token_hash(&token), media_key.clone());
    let name: String = device.device.chars().take(64).collect();
    let me = app
        .run(move |db| {
            // A random id is never used again. SQLite would give the id of a deleted session to the next one, and whatever
            // the old one still has open would go on. 53 bits, because JavaScript can't count further.
            db.execute(
                "INSERT INTO session (id, token_hash, media_key, user_id, device_name, created_at, last_seen)
                 VALUES (random() & 0x1fffffffffffff, ?1, ?2, ?3, ?4, ?5, ?5)",
                params![hash, media, user, name, now()],
            )?;
            me_json(db, user)
        })
        .await?;
    if device.native {
        return Ok(Json(json!({ "user": me, "key": key, "token": token, "media_key": media_key })).into_response());
    }
    let cookie = cookie(headers, &token, COOKIE_AGE);
    Ok(([(header::SET_COOKIE, cookie)], Json(json!({ "user": me, "key": key }))).into_response())
}

pub fn me_json(db: &Connection, user: i64) -> Result<Value> {
    Ok(db.query_row("SELECT name, is_admin FROM user WHERE id = ?", [user], |r| {
        Ok(json!({ "id": user, "name": r.get::<_, String>(0)?, "is_admin": r.get::<_, bool>(1)? }))
    })?)
}

pub async fn status(State(app): State<Arc<App>>) -> Result<Json<Value>> {
    let (setup, id) = app
        .run(|db| Ok((db.query_row("SELECT NOT EXISTS(SELECT 1 FROM user)", [], |r| r.get::<_, bool>(0))?, server_id(db)?)))
        .await?;
    // `api`: goes up when older apps can't work with this server anymore.
    Ok(Json(json!({ "app": "noteheim", "id": id, "version": env!("CARGO_PKG_VERSION"), "needs_setup": setup, "api": 1 })))
}

pub async fn setup(State(app): State<Arc<App>>, headers: HeaderMap, Json(c): Json<Credentials>) -> Result<Response> {
    let (name, hash) = (check_name(&c.name)?, auth_hash(&c.auth)?);
    let user = app.run(move |db| first_user(db, &name, &hash)).await?;
    start_session(&app, &headers, user, c.device, None).await
}

pub fn first_user(db: &mut Connection, name: &str, hash: &str) -> Result<i64> {
    let tx = db.transaction()?;
    if tx.query_row("SELECT EXISTS(SELECT 1 FROM user)", [], |r| r.get(0))? {
        return Err(Error::conflict("Noteheim is already set up. Please sign in."));
    }
    let id = create_user(&tx, name, hash, true)?;
    tx.commit()?;
    Ok(id)
}

pub async fn login(State(app): State<Arc<App>>, headers: HeaderMap, Json(c): Json<Credentials>) -> Result<Response> {
    let (name, hash) = (check_name(&c.name)?, auth_hash(&c.auth)?);
    let key = name.to_lowercase();
    let found: Option<(i64, String, Option<String>)> = app
        .run(move |db| {
            Ok(db
                .query_row("SELECT id, password_hash, key FROM user WHERE name = ?", [name], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))
                .optional()?)
        })
        .await?;
    app.limits.attempt(key.clone(), found.is_some())?;
    let wrong = || Error(StatusCode::UNAUTHORIZED, "Wrong name or password".into());
    let (user, stored, wrapped) = found.ok_or_else(wrong)?;
    if stored != hash {
        return Err(wrong());
    }
    app.limits.succeeded(&key);
    start_session(&app, &headers, user, c.device, wrapped).await
}

#[derive(Deserialize)]
pub struct NewKey {
    key: String,
    /// The one it was made from. Two devices signing in for the first time can't overwrite each other's key.
    replaces: Option<String>,
}

fn check_key(key: &str) -> Result<()> {
    (!key.is_empty() && key.len() <= 200).then_some(()).ok_or_else(|| Error::bad("Invalid key"))
}

pub async fn put_key(State(app): State<Arc<App>>, auth: Auth, Json(k): Json<NewKey>) -> Result<StatusCode> {
    check_key(&k.key)?;
    app.signed_in(auth, move |op| {
        if op.db.execute("UPDATE user SET key = ? WHERE id = ? AND key IS ?", params![k.key, op.user.id, k.replaces])? == 0 {
            return Err(Error::conflict("Another device was signing in at the same time. Please try again."));
        }
        Ok(StatusCode::NO_CONTENT)
    })
    .await
}

pub async fn me(State(app): State<Arc<App>>, auth: Auth, headers: HeaderMap) -> Result<Response> {
    let mut res = Json(app.signed_in(auth, |op| me_json(&op.db, op.user.id)).await?).into_response();
    // Renews the cookie, so a device in regular use never gets signed out.
    if let (None, Some(t)) = (headers.get(header::AUTHORIZATION), cookie_token(&headers)) {
        if let Ok(v) = cookie(&headers, t, COOKIE_AGE).parse() {
            res.headers_mut().insert(header::SET_COOKIE, v);
        }
    }
    Ok(res)
}

/// Signs devices of the account out: this one, or all others.
fn sign_out(op: &Op, session: i64, others: bool) -> Result<()> {
    let user = op.user.id;
    push::changes(op, || {
        Ok(op.db.execute("DELETE FROM session WHERE user_id = ? AND (id = ?) <> ?", params![user, session, others])?)
    })?;
    op.after(move |app, _| app.hub.sign_out(user, |s| (s == session) != others));
    Ok(())
}

pub async fn logout(State(app): State<Arc<App>>, auth: Auth, headers: HeaderMap) -> Result<Response> {
    app.signed_in(auth, |op| sign_out(op, op.user.session, false)).await?;
    Ok(([(header::SET_COOKIE, cookie(&headers, "", 0))], StatusCode::NO_CONTENT).into_response())
}

pub async fn sessions(State(app): State<Arc<App>>, auth: Auth) -> Result<Json<Vec<Value>>> {
    app.signed_in(auth, |op| {
        let mut q = op.db.prepare("SELECT id, device_name, last_seen FROM session WHERE user_id = ? ORDER BY last_seen DESC")?;
        let rows = q.query_map([op.user.id], |r| {
            let id: i64 = r.get(0)?;
            Ok(json!({ "id": id, "device": r.get::<_, String>(1)?, "last_seen": r.get::<_, i64>(2)?, "current": id == op.user.session }))
        })?;
        Ok(Json(rows.collect::<rusqlite::Result<_>>()?))
    })
    .await
}

pub async fn revoke(State(app): State<Arc<App>>, auth: Auth, Path(id): Path<i64>) -> Result<StatusCode> {
    app.signed_in(auth, move |op| sign_out(op, id, false)).await?;
    Ok(StatusCode::NO_CONTENT)
}

#[derive(Deserialize)]
pub struct NewPassword {
    old: String,
    new: String,
    /// The account's key, encrypted with the new password.
    key: String,
}

pub async fn password(State(app): State<Arc<App>>, auth: Auth, Json(p): Json<NewPassword>) -> Result<StatusCode> {
    check_key(&p.key)?;
    let (old, new) = (auth_hash(&p.old)?, auth_hash(&p.new)?);
    app.signed_in(auth, move |op| {
        // Otherwise a stolen session could guess the password here, without the limit for signing in. No name has a line
        // break at the start, so this is never the same key.
        let key = format!("\n{}", op.user.id);
        op.app.limits.attempt(key.clone(), true)?;
        let changed = op.db.execute(
            "UPDATE user SET password_hash = ?, key = ? WHERE id = ? AND password_hash = ?",
            params![new, p.key, op.user.id, old],
        )?;
        if changed == 0 {
            return Err(Error::bad("The current password is wrong"));
        }
        op.app.limits.succeeded(&key);
        sign_out(op, op.user.session, true)
    })
    .await?;
    Ok(StatusCode::NO_CONTENT)
}

#[derive(Deserialize)]
pub struct NewPair {
    /// The account's key, encrypted with a secret that is only in the QR code.
    key: String,
}

pub async fn pair(State(app): State<Arc<App>>, auth: Auth, Json(p): Json<NewPair>) -> Result<Json<Value>> {
    check_key(&p.key)?;
    app.signed_in(auth, |op| {
        let (code, user) = (random_hex::<16>(), op.user);
        let mut pairs = op.app.limits.pairs.lock().unwrap();
        pairs.retain(|_, p| p.user != user.id && p.at.elapsed() < PAIR_TTL);
        pairs.insert(code.clone(), Pair { user: user.id, session: user.session, at: Instant::now(), key: p.key });
        Ok(Json(json!({ "code": code, "expires_in": PAIR_TTL.as_secs() })))
    })
    .await
}

#[derive(Deserialize)]
pub struct Claim {
    code: String,
    #[serde(flatten)]
    device: Device,
}

pub async fn claim(State(app): State<Arc<App>>, headers: HeaderMap, Json(c): Json<Claim>) -> Result<Response> {
    let expired = || Error(StatusCode::GONE, "This code has expired. Create a new one in Settings.".into());
    let found = app.limits.pairs.lock().unwrap().remove(&c.code);
    let p = found.filter(|p| p.at.elapsed() < PAIR_TTL).ok_or_else(expired)?;
    // A device that was signed out in the meantime must not get back in with a code it made before.
    let valid = app
        .run(move |db| Ok(db.query_row("SELECT EXISTS(SELECT 1 FROM session WHERE id = ?)", [p.session], |r| r.get::<_, bool>(0))?))
        .await?;
    if !valid {
        return Err(expired());
    }
    start_session(&app, &headers, p.user, c.device, Some(p.key)).await
}

fn admin(op: &Op) -> Result<()> {
    op.user.is_admin.then_some(()).ok_or_else(|| Error(StatusCode::FORBIDDEN, "Only the admin can do this".into()))
}

pub async fn users(State(app): State<Arc<App>>, auth: Auth) -> Result<Json<Vec<Value>>> {
    app.signed_in(auth, |op| {
        admin(op)?;
        let mut q = op.db.prepare("SELECT id, name, is_admin FROM user ORDER BY id")?;
        let rows = q.query_map([], |r| {
            Ok(json!({ "id": r.get::<_, i64>(0)?, "name": r.get::<_, String>(1)?, "is_admin": r.get::<_, bool>(2)? }))
        })?;
        Ok(Json(rows.collect::<rusqlite::Result<_>>()?))
    })
    .await
}

#[derive(Deserialize)]
pub struct NewUser {
    name: String,
    auth: String,
}

pub async fn add_user(State(app): State<Arc<App>>, auth: Auth, Json(n): Json<NewUser>) -> Result<StatusCode> {
    app.signed_in(auth, move |op| {
        admin(op)?;
        create_user(&op.db, &check_name(&n.name)?, &auth_hash(&n.auth)?, false)?;
        Ok(StatusCode::CREATED)
    })
    .await
}

pub async fn remove_user(State(app): State<Arc<App>>, auth: Auth, Path(id): Path<i64>) -> Result<StatusCode> {
    app.signed_in(auth, move |op| {
        admin(op)?;
        if id == op.user.id {
            return Err(Error::bad("You can't remove your own account"));
        }
        let files = files::ids(&op.db, "DELETE FROM file WHERE user_id = ? RETURNING id", id)?;
        op.db.execute("DELETE FROM user WHERE id = ?", [id])?;
        op.after(move |app, _| {
            app.hub.forget(id);
            app.reminders.notify_one();
            files.iter().for_each(|f| files::unlink(&app.dir, f));
        });
        Ok(StatusCode::NO_CONTENT)
    })
    .await
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The same values are checked in web/tests/crypto.spec.ts and in the Android tests.
    #[test]
    fn formats_match_the_apps() {
        assert_eq!(
            auth_from_password("00112233445566778899aabbccddeeff", " Me", "password1").ok().unwrap(),
            "3cd67768c8a005a40614344513667b554c7226eaceae78c3a82987aded4274c4"
        );
    }
}
