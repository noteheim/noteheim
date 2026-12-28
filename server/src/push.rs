//! Reminders for browsers and phones where Noteheim is closed (Web Push). A browser gets them when they are due, so the
//! times are here while somebody has turned that on. Our app gets every change right away and rings by itself. The push
//! carries the note the way the server has it, encrypted with a key only the devices know, and is encrypted once
//! more for the browser, as RFC 8291 requires.
use crate::{
    auth::{Auth, User},
    db::{now, Op},
    App, Error, Result,
};
use axum::{extract::State, http::StatusCode, Json};
use base64ct::{Base64UrlUnpadded as Base64Url, Encoding};
use ring::{
    aead::{Aad, LessSafeKey, Nonce, UnboundKey, AES_128_GCM},
    agreement::{agree_ephemeral, EphemeralPrivateKey, UnparsedPublicKey, ECDH_P256},
    hmac::{Context, Key, HMAC_SHA256},
    rand::SystemRandom,
    signature::{EcdsaKeyPair, KeyPair, ECDSA_P256_SHA256_FIXED_SIGNING},
};
use rusqlite::{params, Connection, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{sync::Arc, time::Duration};

/// Every push has the same size, so it says nothing about the note. Longer ones don't arrive in every browser.
const SIZE: usize = 2820;
/// Seconds before each attempt. In between, the server may be offline.
// ponytail: the attempts are in memory, a restart in between loses the push. Store them if that ever matters.
const ATTEMPTS: [u64; 4] = [0, 60, 600, 3600];

fn signing_key(db: &Connection) -> Result<EcdsaKeyPair> {
    let rng = SystemRandom::new();
    let failed = |_| Error::internal("no key for pushes".into());
    let stored: Option<Vec<u8>> = db.query_row("SELECT push_key FROM server", [], |r| r.get(0))?;
    let key = match stored {
        Some(key) => key,
        None => {
            let key = EcdsaKeyPair::generate_pkcs8(&ECDSA_P256_SHA256_FIXED_SIGNING, &rng).map_err(failed)?.as_ref().to_vec();
            db.execute("UPDATE server SET push_key = ?", [&key])?;
            key
        }
    };
    EcdsaKeyPair::from_pkcs8(&ECDSA_P256_SHA256_FIXED_SIGNING, &key, &rng).map_err(|e| Error::internal(e.to_string()))
}

pub async fn status(State(app): State<Arc<App>>, auth: Auth) -> Result<Json<Value>> {
    app.signed_in(auth, |op| Ok(Json(json!({ "key": Base64Url::encode_string(signing_key(&op.db)?.public_key().as_ref()) })))).await
}

/// Some browser of the account wants to be woken up, so its devices send the times of reminders.
pub fn wanted(db: &Connection, user: i64) -> Result<bool> {
    let mut q = db.prepare_cached("SELECT EXISTS(SELECT 1 FROM session WHERE user_id = ? AND push_endpoint IS NOT NULL AND push_app IS NULL)")?;
    Ok(q.query_row([user], |r| r.get(0))?)
}

/// For everything that changes sessions. The devices hear about it if [`wanted`] is different afterwards.
pub fn changes(op: &Op, f: impl FnOnce() -> Result<usize>) -> Result<()> {
    let before = wanted(&op.db, op.user.id)?;
    f()?;
    let after = wanted(&op.db, op.user.id)?;
    if before != after {
        op.tell(json!({ "push": after }));
        op.after(|app, _| app.reminders.notify_one()); // the times are deleted in due()
    }
    Ok(())
}

#[derive(Deserialize)]
pub struct Subscription {
    endpoint: String,
    p256dh: String,
    auth: String,
    /// Reminders that were set before this was turned on.
    reminders: Vec<Reminder>,
    /// It's our app and not a browser.
    #[serde(default)]
    app: bool,
}

#[derive(Deserialize)]
struct Reminder {
    id: String,
    /// The version of the note that has this time in it.
    seq: i64,
    at: i64,
}

/// The server sends requests only to the browser makers, never to an address of somebody's choice.
fn allowed(endpoint: &str) -> bool {
    if cfg!(debug_assertions) && endpoint.starts_with("http://127.0.0.1:") {
        return true; // for tests
    }
    let Some(host) = endpoint.strip_prefix("https://").and_then(|e| e.split('/').next()) else { return false };
    host.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'.')
        && endpoint.len() < 1000
        && (["fcm.googleapis.com", "updates.push.services.mozilla.com"].contains(&host)
            || [".push.apple.com", ".notify.windows.com"].iter().any(|h| host.ends_with(h)))
}

pub async fn subscribe(State(app): State<Arc<App>>, auth: Auth, Json(s): Json<Subscription>) -> Result<StatusCode> {
    if !allowed(&s.endpoint) {
        return Err(Error::bad("This browser's notifications are not supported"));
    }
    if Base64Url::decode_vec(&s.p256dh).map_or(0, |k| k.len()) != 65 || Base64Url::decode_vec(&s.auth).map_or(0, |a| a.len()) != 16 {
        return Err(Error::bad("Invalid subscription"));
    }
    app.signed_in(auth, move |op| {
        let user = op.user;
        changes(op, || {
            // The same browser may have been signed in before.
            op.db.execute("UPDATE session SET push_endpoint = NULL WHERE push_endpoint = ? AND id <> ?", params![s.endpoint, user.session])?;
            Ok(op.db.execute(
                "UPDATE session SET push_endpoint = ?, push_p256dh = ?, push_auth = ?, push_app = ? WHERE id = ?",
                params![s.endpoint, s.p256dh, s.auth, s.app.then_some(1), user.session],
            )?)
        })?;
        for r in &s.reminders {
            op.db.execute(
                "UPDATE message SET push_at = ?1 WHERE id = ?2 AND user_id = ?3 AND seq = ?4 AND ?1 > ?5 AND deleted_at IS NULL",
                params![r.at, r.id, user.id, r.seq, now()],
            )?;
        }
        op.after(|app, _| app.reminders.notify_one());
        Ok(StatusCode::NO_CONTENT)
    })
    .await
}

fn forget(op: &Op, session: i64) -> Result<()> {
    changes(op, || Ok(op.db.execute("UPDATE session SET push_endpoint = NULL WHERE id = ?", [session])?))
}

pub async fn unsubscribe(State(app): State<Arc<App>>, auth: Auth) -> Result<StatusCode> {
    app.signed_in(auth, |op| forget(op, op.user.session)).await?;
    Ok(StatusCode::NO_CONTENT)
}

pub struct Push {
    user: i64,
    session: i64,
    endpoint: String,
    p256dh: String,
    auth: String,
    text: String,
    /// Seconds for which it waits for a phone that is off.
    ttl: u32,
}

/// Tells the account's other phones about a changed reminder. `note` is the way the app gets it from everywhere else.
pub fn tell_apps(op: &Op, id: &str, note: Vec<u8>) -> Result<()> {
    // The app asks for a note that is too long.
    let text = String::from_utf8(note).ok().filter(|n| n.len() <= SIZE).unwrap_or_else(|| json!({ "id": id }).to_string());
    let user = op.user;
    let apps = op
        .db
        .prepare_cached(
            "SELECT id, push_endpoint, push_p256dh, push_auth FROM session
             WHERE user_id = ? AND push_endpoint IS NOT NULL AND push_app = 1 AND id <> ?",
        )?
        .query_map([user.id, user.session], |r| {
            let text = text.clone();
            Ok(Push { user: user.id, session: r.get(0)?, endpoint: r.get(1)?, p256dh: r.get(2)?, auth: r.get(3)?, text, ttl: 28 * 86_400 })
        })?
        .collect::<rusqlite::Result<_>>()?;
    op.after(|app, _| app.send_pushes(apps));
    Ok(())
}

/// What has to be sent now, when to look again, and a number that changes when another process writes to the database.
fn due(db: &mut Connection) -> Result<(Vec<Push>, Option<i64>, i64)> {
    let tx = db.transaction()?;
    let now = now();
    // Nobody wants them anymore: turned off, signed out or expired. Then the server shouldn't know the times either.
    tx.execute(
        "UPDATE message SET push_at = NULL WHERE push_at IS NOT NULL AND NOT EXISTS
         (SELECT 1 FROM session s WHERE s.user_id = message.user_id AND s.push_endpoint IS NOT NULL AND s.push_app IS NULL)",
        [],
    )?;
    let pushes = tx
        .prepare_cached(
            "SELECT s.id, s.push_endpoint, s.push_p256dh, s.push_auth, m.id, m.data, m.user_id FROM message m
             JOIN session s ON s.user_id = m.user_id AND s.push_endpoint IS NOT NULL AND s.push_app IS NULL
             WHERE m.push_at <= ?",
        )?
        .query_map([now], |r| {
            let (id, data): (String, Option<String>) = (r.get(4)?, r.get(5)?);
            let mut text = json!({ "id": id, "data": data }).to_string();
            if text.len() > SIZE {
                text = json!({ "id": id }).to_string(); // the browser may have the note already
            }
            Ok(Push { user: r.get(6)?, session: r.get(0)?, endpoint: r.get(1)?, p256dh: r.get(2)?, auth: r.get(3)?, text, ttl: 86_400 })
        })?
        .collect::<rusqlite::Result<_>>()?;
    tx.execute("UPDATE message SET push_at = NULL WHERE push_at <= ?", [now])?;
    let next = tx.query_row("SELECT min(push_at) FROM message WHERE push_at IS NOT NULL", [], |r| r.get(0)).optional()?.flatten();
    let version = tx.query_row("PRAGMA data_version", [], |r| r.get(0))?;
    tx.commit()?;
    Ok((pushes, next, version))
}

impl App {
    fn send_pushes(self: &Arc<Self>, pushes: Vec<Push>) {
        for p in pushes {
            self.tasks.spawn(self.clone().deliver(p));
        }
    }

    pub async fn push_reminders(self: Arc<Self>) {
        let mut version: Option<i64> = None;
        loop {
            let (pushes, next, now_at) = self.run(due).await.unwrap_or_default();
            self.send_pushes(pushes);
            // `passwd` or `erase` have signed somebody out, and their connections are still open.
            if version.replace(now_at).is_some_and(|v| v != now_at) {
                self.hub.restart();
            }
            // At least once a minute, because the clock may be changed or the computer may have slept.
            let wait = next.map_or(60_000, |t| (t - now()).clamp(0, 60_000));
            tokio::select! {
                _ = self.reminders.notified() => {}
                _ = tokio::time::sleep(Duration::from_millis(wait as u64)) => {}
            }
        }
    }

    async fn deliver(self: Arc<Self>, p: Push) {
        let p = Arc::new(p);
        for wait in ATTEMPTS {
            tokio::time::sleep(Duration::from_secs(wait)).await;
            let Ok(key) = self.run(|db| signing_key(db)).await else { return };
            let push = p.clone();
            let status = tokio::task::spawn_blocking(move || send(&push, &key)).await.unwrap_or(None);
            match status {
                Some(200..=299) => return,
                Some(404 | 410) => {
                    // The browser has dropped the subscription.
                    let who = p.clone();
                    let who = move |db: &Connection| {
                        let mut q = db.prepare("SELECT last_seq FROM session JOIN user u ON u.id = user_id WHERE session.id = ? AND push_endpoint = ?")?;
                        Ok((User::visitor(who.user), q.query_row(params![who.session, who.endpoint], |r| r.get(0))?, who.session))
                    };
                    let _ = self.act(who, forget).await;
                    return;
                }
                Some(s @ (400..=428 | 430..=499)) => return eprintln!("error: a reminder was refused with status {s}"),
                _ => {}
            }
        }
        eprintln!("error: a reminder couldn't be sent");
    }
}

/// The status, or None if it couldn't be reached.
fn send(p: &Push, key: &EcdsaKeyPair) -> Option<u16> {
    let origin = p.endpoint.splitn(4, '/').take(3).collect::<Vec<_>>().join("/");
    let part = |v: Value| Base64Url::encode_string(v.to_string().as_bytes());
    let claims = json!({ "aud": origin, "exp": now() / 1000 + 12 * 3600, "sub": "https://github.com/noteheim/noteheim" });
    let token = format!("{}.{}", part(json!({ "typ": "JWT", "alg": "ES256" })), part(claims));
    let signature = Base64Url::encode_string(key.sign(&SystemRandom::new(), token.as_bytes()).ok()?.as_ref());
    let request = ureq::AgentBuilder::new()
        .redirects(0)
        .timeout(Duration::from_secs(20))
        .build()
        .post(&p.endpoint)
        .set("Authorization", &format!("vapid t={token}.{signature}, k={}", Base64Url::encode_string(key.public_key().as_ref())))
        .set("Content-Encoding", "aes128gcm")
        .set("Content-Type", "application/octet-stream")
        .set("TTL", &p.ttl.to_string())
        .set("Urgency", "high");
    match request.send_bytes(&encrypt(p)?) {
        Ok(r) | Err(ureq::Error::Status(_, r)) => Some(r.status()),
        Err(_) => None,
    }
}

fn encrypt(p: &Push) -> Option<Vec<u8>> {
    let (rng, theirs) = (SystemRandom::new(), Base64Url::decode_vec(&p.p256dh).ok()?);
    let mut salt = [0; 16];
    getrandom::fill(&mut salt).ok()?;
    let mine = EphemeralPrivateKey::generate(&ECDH_P256, &rng).ok()?;
    let public = mine.compute_public_key().ok()?;
    let mut text = p.text.clone().into_bytes();
    text.push(2); // the text ends here, the rest is padding
    text.resize(SIZE + 1, 0);
    agree_ephemeral(mine, &UnparsedPublicKey::new(&ECDH_P256, &theirs), |secret| {
        seal(secret, &theirs, public.as_ref(), &Base64Url::decode_vec(&p.auth).ok()?, &salt, &text)
    })
    .ok()?
}

fn hmac(key: &[u8], parts: &[&[u8]]) -> [u8; 32] {
    let mut mac = Context::with_key(&Key::new(HMAC_SHA256, key));
    parts.iter().for_each(|p| mac.update(p));
    mac.sign().as_ref().try_into().expect("32 bytes")
}

/// RFC 8291. HKDF for up to 32 bytes is two rounds of HMAC.
fn seal(secret: &[u8], theirs: &[u8], mine: &[u8], auth: &[u8], salt: &[u8; 16], text: &[u8]) -> Option<Vec<u8>> {
    let shared = hmac(&hmac(auth, &[secret]), &[b"WebPush: info\0", theirs, mine, &[1]]);
    let root = hmac(salt, &[&shared]);
    let key = hmac(&root, &[b"Content-Encoding: aes128gcm\0\x01"]);
    let nonce = hmac(&root, &[b"Content-Encoding: nonce\0\x01"])[..12].try_into().ok()?;
    let mut out = salt.to_vec();
    out.extend(4096u32.to_be_bytes());
    out.push(mine.len() as u8);
    out.extend(mine);
    let start = out.len();
    out.extend(text);
    let key = LessSafeKey::new(UnboundKey::new(&AES_128_GCM, &key[..16]).ok()?);
    let tag = key.seal_in_place_separate_tag(Nonce::assume_unique_for_key(nonce), Aad::empty(), &mut out[start..]).ok()?;
    out.extend(tag.as_ref());
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The example from RFC 8291, appendix A.
    #[test]
    fn encryption_follows_the_standard() {
        let b = |s: &str| Base64Url::decode_vec(s).unwrap();
        let sealed = seal(
            &b("kyrL1jIIOHEzg3sM2ZWRHDRB62YACZhhSlknJ672kSs"),
            &b("BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4"),
            &b("BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8"),
            &b("BTBZMqHH6r4Tts7J_aSIgg"),
            &b("DGv6ra1nlYgDCS1FRnbzlw").try_into().unwrap(),
            b"When I grow up, I want to be a watermelon\x02",
        );
        assert_eq!(
            Base64Url::encode_string(&sealed.unwrap()),
            "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A\
             _yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN"
        );
    }

    #[test]
    fn only_browser_makers_get_requests() {
        for ok in ["https://fcm.googleapis.com/fcm/send/a", "https://web.push.apple.com/a", "https://wns2-am3p.notify.windows.com/w/?token=a"] {
            assert!(allowed(ok), "{ok}");
        }
        for bad in ["https://192.168.1.1/", "http://fcm.googleapis.com/", "https://fcm.googleapis.com.evil.example/", "https://a@fcm.googleapis.com/",
            "https://evil.example\\@web.push.apple.com/", "https://fcm.googleapis.com:22/", "https://evilpush.apple.com/", "file:///etc/passwd"] {
            assert!(!allowed(bad), "{bad}");
        }
    }
}
