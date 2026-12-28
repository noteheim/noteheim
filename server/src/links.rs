//! Public links to files, places, checklists, snippets and polls: one to look and, for some of them, one to change.
//! Whoever has a link has its key, but not the key of the notes, so they see and change a copy. The devices of the
//! account bring the changes into the note, because only they can read both. Both links have the same key, so it is up to
//! the server that the first one can't change anything.
use crate::{
    auth::{random_hex, Auth, User},
    db::{now, Op},
    polls::{self, Who},
    socket::{self, End, Event, Next, Socket, UNEXPECTED},
    App, Error, Result,
};
use axum::{
    extract::{Path, Query, Request, State},
    http::{header, StatusCode},
    response::{IntoResponse, Response},
    Json,
};
use rusqlite::{params, Connection, OptionalExtension};
use serde::{de::DeserializeOwned, Deserialize};
use serde_json::{json, Value};
use std::{convert::Infallible, sync::Arc, time::Duration};
use tokio::time::Instant;

/// Everything here is encrypted. First what a file or a place is.
const MAX_SMALL: usize = 16 * 1024;
/// A copy that others can change. Together with the rest of a request it fits into what somebody without an account may send.
const MAX_LIST: usize = 48 * 1024;
/// A copy that others can only look at.
const MAX_COPY: usize = 512 * 1024;
pub const POSITION: usize = 1024;
/// Devices get the list of them after every change.
const LINKED_NOTES: i64 = 200;
/// People with the same link open. More can vote in a poll, they only don't see the votes of others come in.
const VIEWERS: usize = 50;
const POLL_VIEWERS: usize = 1000;
/// Whoever looks at a place says it every 30 seconds.
const LOOKING: Duration = Duration::from_secs(10);

/// What is behind a public link that works.
pub struct Link {
    pub target: String,
    pub write: bool,
    pub kind: String,
    until: Option<i64>,
}

fn too_long(m: &str) -> Error {
    Error(StatusCode::PAYLOAD_TOO_LARGE, m.into())
}

/// The links of a file or note as its account sees them, with the copy if there is one.
fn state(op: &Op, target: &str) -> Result<Value> {
    if note_of(op, target)?.is_none() {
        return Err(Error::not_found());
    }
    let (user, mut state) = (op.user.id, json!({ "data": null, "version": null, "seq": null, "read": null, "write": null }));
    let copy = op
        .db
        .prepare_cached("SELECT version, seq, data FROM shared WHERE user_id = ? AND target = ?")?
        .query_row(params![user, target], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, i64>(1)?, r.get::<_, String>(2)?)))
        .optional()?;
    if let Some((version, seq, data)) = copy {
        (state["version"], state["seq"], state["data"]) = (version.into(), seq.into(), data.into());
    }
    for (kind, token) in tokens(op, target)? {
        state[kind] = token.into();
    }
    Ok(state)
}

/// Those that are there, as "read" and "write".
pub fn tokens(op: &Op, target: &str) -> Result<Vec<(&'static str, String)>> {
    let mut q = op.db.prepare_cached("SELECT write, token FROM link WHERE user_id = ? AND target = ?")?;
    let rows = q.query_map(params![op.user.id, target], |r| Ok((if r.get(0)? { "write" } else { "read" }, r.get(1)?)))?;
    Ok(rows.collect::<rusqlite::Result<_>>()?)
}

/// The note itself, or the one with this file in it.
fn note_of(op: &Op, target: &str) -> Result<Option<String>> {
    Ok(op
        .db
        .prepare_cached(
            "SELECT id FROM message WHERE id = ?1 AND user_id = ?2 AND deleted_at IS NULL
             UNION ALL SELECT m.id FROM file f JOIN message m ON n = message_n WHERE f.id = ?1 AND f.user_id = ?2",
        )?
        .query_row(params![target, op.user.id], |r| r.get(0))
        .optional()?)
}

pub async fn get(State(app): State<Arc<App>>, auth: Auth, Path(target): Path<String>) -> Result<Json<Value>> {
    app.signed_in(auth, move |op| Ok(Json(state(op, &target)?))).await
}

/// All of the account, newest first.
pub async fn all(State(app): State<Arc<App>>, auth: Auth) -> Result<Json<Vec<Value>>> {
    app.signed_in(auth, |op| {
        let mut q = op.db.prepare(
            "SELECT token, coalesce(kind, 'poll'), coalesce(note, target), iif(kind = 'file', target, NULL), write, created_at
             FROM link LEFT JOIN shared USING (user_id, target) WHERE user_id = ? AND coalesce(until > ?, 1) ORDER BY created_at DESC",
        )?;
        let rows = q.query_map([op.user.id, now()], |r| {
            Ok(json!({ "token": r.get::<_, String>(0)?, "kind": r.get::<_, String>(1)?, "message_id": r.get::<_, String>(2)?,
                "file_id": r.get::<_, Option<String>>(3)?, "write": r.get::<_, bool>(4)?, "created_at": r.get::<_, i64>(5)? }))
        })?;
        Ok(Json(rows.collect::<rusqlite::Result<_>>()?))
    })
    .await
}

fn is_write(which: &str) -> Result<bool> {
    match which {
        "read" => Ok(false),
        "write" => Ok(true),
        _ => Err(Error::not_found()),
    }
}

/// Of a checklist or snippet.
fn check(data: &str, write: bool) -> Result<()> {
    match data.len() {
        0 => Err(Error::bad("Invalid copy")),
        n if write && n > MAX_LIST => Err(too_long("This checklist is too long for a link that can change it")),
        n if n > MAX_COPY => Err(too_long("This note is too long for a public link")),
        _ => Ok(()),
    }
}

#[derive(Deserialize)]
pub struct New {
    kind: String,
    #[serde(default)]
    data: String,
    #[serde(default)]
    seq: i64,
    until: Option<i64>,
}

/// Makes a link. One that is there already stays, and so does the copy, it may have changes in it. Only a place is replaced.
pub async fn create(State(app): State<Arc<App>>, auth: Auth, Path((target, which)): Path<(String, String)>, Json(new): Json<New>) -> Result<Json<Value>> {
    let write = is_write(&which)?;
    if !["file", "place", "note", "poll"].contains(&new.kind.as_str()) || write && ["file", "place"].contains(&new.kind.as_str()) {
        return Err(Error::bad("Invalid link"));
    }
    app.signed_in(auth, move |op| {
        let (user, known) = (op.user.id, state(op, &target)?);
        let note = note_of(op, &target)?.ok_or_else(Error::not_found)?;
        // Only what a target can be, so that a link never says something else than it is.
        if (new.kind == "file") != (note != target) || new.kind == "poll" && !polls::exists(op, &target)? {
            return Err(Error::not_found());
        }
        let kept = known["data"].as_str().filter(|_| new.kind != "place" || new.data.is_empty());
        let data = kept.unwrap_or(&new.data);
        match new.kind.as_str() {
            "poll" => {}
            "note" => check(data, write)?,
            _ if data.is_empty() => return Err(Error::bad("Invalid link")),
            _ if data.len() > MAX_SMALL => return Err(too_long("This is too long for a public link")),
            _ => {}
        }
        if new.kind == "note" && kept.is_none() {
            let linked: i64 = op.db.query_row("SELECT count(*) FROM shared WHERE user_id = ? AND kind = 'note'", [user], |r| r.get(0))?;
            if linked >= LINKED_NOTES {
                return Err(Error::conflict(&format!("{LINKED_NOTES} notes have a public link. Revoke some of them first.")));
            }
        }
        if new.kind != "poll" && kept.is_none() {
            op.db.execute(
                "INSERT INTO shared (user_id, target, kind, note, version, seq, until, data) VALUES (?, ?, ?, ?, 1, ?, ?, ?)
                 ON CONFLICT DO UPDATE SET data = excluded.data, until = excluded.until",
                params![user, target, new.kind, note, new.seq, new.until, data],
            )?;
        }
        op.db.execute(
            "INSERT INTO link (token, user_id, target, write, created_at) VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
            params![random_hex::<16>(), user, target, write, now()],
        )?;
        if new.kind == "note" && kept.is_none() {
            listed(op, &target);
        }
        Ok(Json(state(op, &target)?))
    })
    .await
}

/// The answer has the copy as it was until now, so that no change is lost.
pub async fn revoke(State(app): State<Arc<App>>, auth: Auth, Path((target, which)): Path<(String, String)>) -> Result<Json<Value>> {
    let write = is_write(&which)?;
    app.signed_in(auth, move |op| {
        let mut last = state(op, &target)?;
        end(op, &target, Some(write))?;
        last[which] = Value::Null;
        Ok(Json(last))
    })
    .await
}

/// Ends one of the links to a file or note, or both. Votes stay.
pub fn end(op: &Op, target: &str, write: Option<bool>) -> Result<()> {
    let user = op.user.id;
    let ended: Vec<bool> = op
        .db
        .prepare_cached("DELETE FROM link WHERE user_id = ?1 AND target = ?2 AND coalesce(write = ?3, 1) RETURNING write")?
        .query_map(params![user, target, write], |r| r.get(0))?
        .collect::<rusqlite::Result<_>>()?;
    if ended.is_empty() {
        return Ok(());
    }
    let unlisted = op
        .db
        .prepare_cached(
            "DELETE FROM shared WHERE user_id = ?1 AND target = ?2 AND NOT EXISTS (SELECT 1 FROM link WHERE user_id = ?1 AND target = ?2)
             RETURNING kind = 'note'",
        )?
        .query_row(params![user, target], |r| r.get(0))
        .optional()?
        .unwrap_or(false);
    let target = target.to_string();
    op.after(move |app, db| {
        ended.iter().for_each(|write| app.hub.over(user, &target, *write));
        if unlisted {
            tell_list(app, db, user, &target);
        }
    });
    Ok(())
}

/// For a device that connects: which notes of its account have a copy, and whether it says the same as the note. After
/// that it hears only about those that change.
pub fn lists(db: &Connection, user: i64) -> Result<Value> {
    let mut q = db.prepare_cached("SELECT target, version, seq FROM shared WHERE user_id = ? AND kind = 'note'")?;
    let rows = q.query_map([user], |r| Ok(json!({ "id": r.get::<_, String>(0)?, "version": r.get::<_, i64>(1)?, "seq": r.get::<_, i64>(2)? })))?;
    Ok(rows.collect::<rusqlite::Result<_>>()?)
}

/// Version 0 means that there is no copy anymore.
fn tell_list(app: &App, db: &Connection, user: i64, target: &str) {
    if app.hub.anybody(user, "") {
        let now = db
            .prepare_cached("SELECT version, seq FROM shared WHERE user_id = ? AND target = ? AND kind = 'note'")
            .and_then(|mut q| q.query_row(params![user, target], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, i64>(1)?))).optional());
        if let Ok(now) = now {
            let (version, seq) = now.unwrap_or_default();
            app.hub.tell(user, "", &socket::text(&json!({ "lists": [{ "id": target, "version": version, "seq": seq }] })));
        }
    }
}

/// A copy has changed. Tells the devices, and whoever has one of its links open.
fn listed(op: &Op, target: &str) {
    let (user, target) = (op.user.id, target.to_string());
    op.after(move |app, db| {
        tell_list(app, db, user, &target);
        if !app.hub.anybody(user, &target) {
            return;
        }
        let Ok((version, data)) = copy(db, user, &target) else { return };
        let [look, change] = [false, true].map(|write| socket::text(&json!({ "list": { "data": data, "version": version, "write": write } })));
        app.hub.each(user, &target, |p| Some(Event::Text(if p.write { &change } else { &look }.clone())));
    });
}

fn copy(db: &Connection, user: i64, target: &str) -> Result<(i64, String)> {
    let mut q = db.prepare_cached("SELECT version, data FROM shared WHERE user_id = ? AND target = ?")?;
    Ok(q.query_row(params![user, target], |r| Ok((r.get(0)?, r.get(1)?)))?)
}

#[derive(Deserialize)]
pub struct Copy {
    data: String,
    /// The version that was changed.
    version: i64,
    #[serde(default)]
    seq: i64,
}

fn answer(done: bool, now: Value) -> Response {
    let status = if done { StatusCode::OK } else { StatusCode::CONFLICT };
    (status, [(header::CACHE_CONTROL, "no-store")], Json(now)).into_response()
}

/// A device brings the copy up to date with the note. The answer is how it is now, and 409 if it wasn't what the device has seen.
pub async fn put(State(app): State<Arc<App>>, auth: Auth, Path(target): Path<String>, Json(c): Json<Copy>) -> Result<Response> {
    app.signed_in(auth, move |op| {
        let known = state(op, &target)?;
        check(&c.data, !known["write"].is_null())?;
        let changed = op.db.execute(
            "UPDATE shared SET data = ?, version = version + 1, seq = ? WHERE user_id = ? AND target = ? AND version = ? AND kind = 'note'",
            params![c.data, c.seq, op.user.id, target, c.version],
        )?;
        if changed == 0 {
            return Ok(answer(false, known));
        }
        listed(op, &target);
        Ok(answer(true, state(op, &target)?))
    })
    .await
}

/// The note was changed just now, and the copy says the same if it is still the one the device knows. Otherwise the device
/// has to look at it first.
pub fn follow(op: &Op, id: &str, seq: i64, c: Copy) -> Result<Option<Value>> {
    let version: Option<i64> = op
        .db
        .query_row(
            "UPDATE shared SET data = ?1, version = version + 1, seq = ?2
             WHERE user_id = ?3 AND target = ?4 AND version = ?5 AND kind = 'note' AND seq <> 0 AND length(?1) BETWEEN 1 AND
               iif(EXISTS(SELECT 1 FROM link WHERE user_id = ?3 AND target = ?4 AND write), ?6, ?7) RETURNING version",
            params![c.data, seq, op.user.id, id, c.version, MAX_LIST as i64, MAX_COPY as i64],
            |r| r.get(0),
        )
        .optional()?;
    if version.is_some() {
        listed(op, id);
    }
    Ok(version.map(|version| json!({ "id": id, "version": version, "seq": seq })))
}

impl App {
    /// Something that somebody with a public link does. It never says that there is another link.
    pub async fn with_link<T: Send + 'static>(self: &Arc<Self>, token: String, f: impl FnOnce(&Op, Link) -> Result<T> + Send + 'static) -> Result<T> {
        let who = move |db: &Connection| {
            db.prepare_cached(
                "SELECT u.id, last_seq, target, write, coalesce(kind, 'poll'), until FROM link l JOIN user u ON u.id = l.user_id
                 LEFT JOIN shared s USING (user_id, target) WHERE token = ? AND coalesce(until > ?, 1)",
            )?
            .query_row(params![token, now()], |r| {
                Ok((User::visitor(r.get(0)?), r.get(1)?, Link { target: r.get(2)?, write: r.get(3)?, kind: r.get(4)?, until: r.get(5)? }))
            })
            .optional()?
            .ok_or_else(Error::not_found)
        };
        self.act(who, f).await
    }
}

#[derive(Deserialize)]
pub struct Visitor {
    #[serde(default)]
    voter: String,
    #[serde(default)]
    since: i64,
}

impl Visitor {
    fn who(self, link: Link) -> Who {
        let valid = self.voter.len() == 32 && self.voter.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'));
        Who { note: link.target, own: false, write: link.write, voter: if valid { self.voter } else { String::new() } }
    }
}

/// Without the key from the link it is useless.
fn seen(op: &Op, link: Link, visitor: Visitor) -> Result<Value> {
    if link.kind == "poll" {
        let since = visitor.since;
        return Ok(json!({ "poll": visitor.who(link).sees(op, since)? }));
    }
    let (version, data) = copy(&op.db, op.user.id, &link.target)?;
    Ok(if link.kind == "note" { json!({ "data": data, "version": version, "write": link.write }) } else { json!({ "data": data }) })
}

/// Public, like everything below. The token can't be guessed.
pub async fn shared(State(app): State<Arc<App>>, Path(token): Path<String>, Query(visitor): Query<Visitor>) -> Result<Response> {
    Ok(answer(true, app.with_link(token, move |op, link| seen(op, link, visitor)).await?))
}

fn parse<T: DeserializeOwned>(body: Value) -> Result<T> {
    serde_json::from_value(body).map_err(|_| Error::bad("Invalid request"))
}

/// Votes, or changes a checklist. That depends on what is behind the link.
pub async fn put_shared(State(app): State<Arc<App>>, Path(token): Path<String>, Query(visitor): Query<Visitor>, Json(body): Json<Value>) -> Result<Response> {
    let t = token.clone();
    app.with_link(token, move |op, link| match link.kind.as_str() {
        "poll" => polls::cast(op, &visitor.who(link), parse(body)?),
        "note" => {
            let c: Copy = parse(body)?;
            check(&c.data, true)?;
            if !link.write {
                return Err(Error(StatusCode::FORBIDDEN, "This link is only for looking".into()));
            }
            op.app.limits.write(&t)?;
            let changed = op.db.execute(
                "UPDATE shared SET data = ?, version = version + 1, seq = 0 WHERE user_id = ? AND target = ? AND version = ?",
                params![c.data, op.user.id, link.target, c.version],
            )?;
            if changed == 1 {
                listed(op, &link.target);
            }
            Ok(answer(changed == 1, seen(op, link, visitor)?))
        }
        _ => Err(Error::not_found()),
    })
    .await
}

/// Adds an option to a poll.
pub async fn post_shared(State(app): State<Arc<App>>, Path(token): Path<String>, Query(visitor): Query<Visitor>, Json(o): Json<polls::NewOption>) -> Result<Response> {
    app.with_link(token, move |op, link| if link.kind == "poll" { polls::add(op, &visitor.who(link), o) } else { Err(Error::not_found()) }).await
}

/// Every change of a checklist or a poll, or positions as they come.
pub async fn live(State(app): State<Arc<App>>, Path(token): Path<String>, Query(visitor): Query<Visitor>, req: Request) -> Result<Response> {
    socket::open(req, move |mut socket| async move {
        let Err(end) = visit(&app, &mut socket, token, visitor).await;
        socket.close(end).await;
    })
}

async fn visit(app: &Arc<App>, socket: &mut Socket, token: String, visitor: Visitor) -> std::result::Result<Infallible, End> {
    let enter = move |op: &Op, link: Link| {
        let (user, target, write, place) = (op.user.id, link.target.clone(), link.write, link.kind == "place");
        // A file doesn't change, and neither does a place that stays.
        if link.kind == "file" || place && link.until.is_none() {
            return Err(Error::not_found());
        }
        let (mut voter, mut results, mut max, mut first) = (String::new(), false, VIEWERS, None);
        if link.kind == "poll" {
            let who = visitor.who(link);
            max = POLL_VIEWERS;
            (first, results) = who.arrives(op)?;
            voter = who.voter;
        } else if !place {
            first = Some(json!({ "list": seen(op, link, visitor)? }));
        }
        let events = op.app.hub.visitor(user, &target, write, voter, results, max);
        let events = events.ok_or_else(|| Error(StatusCode::TOO_MANY_REQUESTS, "Too many people are looking at this link. Please try again later.".into()))?;
        Ok((user, target, events, first))
    };
    let (user, target, mut events, first) = app.with_link(token.clone(), enter).await?;
    let place = first.is_none();
    if let Some(first) = first {
        socket.send(&socket::text(&first)).await?;
    }
    let mut looked: Option<Instant> = None;
    loop {
        match socket.next(&mut events).await? {
            // The device that shares its location only sends it while somebody looks.
            Next::Said(m) if place && m == "watch" => {
                if looked.is_some_and(|t| t.elapsed() < LOOKING) {
                    continue;
                }
                let message = json!({ "watch": { "id": target, "first": looked.is_none() } });
                looked = Some(Instant::now());
                // The end of a live location comes by itself.
                if app.with_link(token.clone(), |_, _| Ok(())).await.is_err() {
                    socket.send(&socket::text(&json!({ "over": true }))).await?;
                    return Err(End(1000, "Over".into()));
                }
                app.hub.tell(user, "", &socket::text(&message));
            }
            Next::Said(_) => return Err(UNEXPECTED),
            Next::Event(Event::Text(message)) => socket.send(&message).await?,
            Next::Event(_) => {} // the account's notes are none of their business
        }
    }
}
