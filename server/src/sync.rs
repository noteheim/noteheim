use crate::{
    auth::{me_json, Auth, User},
    db::{now, Op},
    files::{self, check_id, unlink},
    links, push,
    socket::{self, End, Event, Next, Socket, UNEXPECTED},
    App, Error, Result,
};
use axum::{
    body::Bytes,
    extract::{Path, Query, Request, State},
    http::{header, StatusCode},
    response::{IntoResponse, Response},
    Json,
};
use rusqlite::{params, OptionalExtension, Row, Rows};
use serde::Deserialize;
use serde_json::json;
use std::{convert::Infallible, io::Write, sync::Arc};

/// Notes in one message of a socket, and the most that somebody may send in one request.
const BATCH: usize = 200;
/// Of the history. A new device shows the first one at once. The rest should take few requests, but apps wait only
/// 15 s for each, and it is kept in memory.
const FIRST_PAGE: usize = 100;
const PAGE: usize = 500;
/// For both, unless a single note is longer.
const BYTES: usize = 1_000_000;

/// The data is the last one, see schema.sql.
const NOTE: &str = "SELECT id, seq, created_at, edited_at, deleted_at IS NOT NULL, data FROM message";

/// A note the way devices get it. Written straight from the database into what is sent, because it can be long.
fn write_note(out: &mut Vec<u8>, r: &Row) -> Result<()> {
    write!(out, r#"{{"id":"{}","seq":{},"created_at":{}"#, r.get_ref(0)?.as_str().unwrap_or_default(), r.get::<_, i64>(1)?, r.get::<_, i64>(2)?)?;
    if let Some(at) = r.get::<_, Option<i64>>(3)? {
        write!(out, r#","edited_at":{at}"#)?;
    }
    if r.get(4)? {
        out.extend(br#","deleted":true"#);
    } else {
        out.extend(br#","data":"#);
        serde_json::to_writer(&mut *out, r.get_ref(5)?.as_str().unwrap_or_default()).map_err(std::io::Error::from)?;
    }
    out.push(b'}');
    Ok(())
}

/// As many as fit. Returns the number of the last one, and whether there are more.
fn write_notes(out: &mut Vec<u8>, mut rows: Rows, limit: usize) -> Result<(Option<i64>, bool)> {
    let (start, mut last) = (out.len(), None);
    for n in 0.. {
        let Some(row) = rows.next()? else { break };
        if n == limit || out.len() - start > BYTES {
            return Ok((last, true));
        }
        if n > 0 {
            out.push(b',');
        }
        write_note(out, row)?;
        last = Some(row.get(1)?);
    }
    Ok((last, false))
}

fn one(op: &Op, id: &str) -> Result<Vec<u8>> {
    let mut out = vec![];
    let mut q = op.db.prepare_cached(&format!("{NOTE} WHERE id = ?"))?;
    write_note(&mut out, q.query([id])?.next()?.ok_or_else(Error::not_found)?)?;
    Ok(out)
}

fn json_response(body: Vec<u8>) -> Response {
    ([(header::CONTENT_TYPE, "application/json")], body).into_response()
}

/// What a client calls one of its sockets. It's kept for a moment, so it has to be short.
fn tag(s: Option<String>) -> Option<String> {
    s.filter(|s| (8..=32).contains(&s.len()) && s.bytes().all(|b| b.is_ascii_digit() || b.is_ascii_lowercase()))
}

#[derive(Deserialize)]
pub struct NewNotes {
    messages: Vec<NewNote>,
    /// The socket that doesn't need to hear about them.
    from: Option<String>,
}

#[derive(Deserialize)]
struct NewNote {
    id: String,
    /// The text and what the files are, encrypted.
    #[serde(default)]
    data: String,
    #[serde(default)]
    files: Vec<String>,
    /// When it was written, if that was before the device had a server. Otherwise the time is now.
    created_at: Option<i64>,
}

pub async fn put(State(app): State<Arc<App>>, auth: Auth, Json(new): Json<NewNotes>) -> Result<Response> {
    if new.messages.len() > BATCH {
        return Err(Error::bad("Too many notes at once"));
    }
    let body = app
        .signed_in(auth, move |op| {
            op.from.set(tag(new.from));
            let mut out = br#"{"messages":["#.to_vec();
            for (i, m) in new.messages.iter().enumerate() {
                if i > 0 {
                    out.push(b',');
                }
                match create(op, m) {
                    Ok(answer) => out.extend(answer),
                    // The others are saved without it.
                    Err(Error(status, error)) if status.is_client_error() => {
                        write!(out, "{}", json!({ "id": m.id, "status": status.as_u16(), "error": error }))?
                    }
                    Err(e) => return Err(e),
                }
            }
            out.extend(b"]}");
            Ok(out)
        })
        .await?;
    Ok(json_response(body))
}

fn create(op: &Op, m: &NewNote) -> Result<Vec<u8>> {
    check_id(&m.id)?;
    // A repeated request (or one already overtaken by a delete) returns what is stored.
    if let Some(owner) = owner(op, &m.id)? {
        return if owner == op.user.id { one(op, &m.id) } else { Err(Error::conflict("Message id already used")) };
    }
    if m.data.is_empty() {
        return Err(Error::bad("The message is empty"));
    }
    for file in &m.files {
        let size: Option<i64> = op
            .db
            .prepare_cached("SELECT size FROM file WHERE id = ? AND user_id = ? AND message_n IS NULL")?
            .query_row(params![file, op.user.id], |r| r.get(0))
            .optional()?;
        if size.is_none_or(|size| op.app.received(file) != size as u64) {
            return Err(Error::conflict("files_missing")); // the client uploads them again
        }
    }
    let created_at: i64 = match m.created_at {
        // The first free moment from then on, because no two notes of an account have the same time.
        Some(at) => op
            .db
            .prepare_cached(
                "WITH RECURSIVE moment(at) AS (VALUES (?2) UNION ALL SELECT at + 1 FROM moment
                   WHERE EXISTS (SELECT 1 FROM message WHERE user_id = ?1 AND created_at = at))
                 SELECT max(at) FROM moment",
            )?
            .query_row([op.user.id, at.clamp(0, now())], |r| r.get(0))?,
        None => latest(op)?,
    };
    let seq = op.next_seq();
    op.db
        .prepare_cached("INSERT INTO message (id, user_id, created_at, seq, data) VALUES (?, ?, ?, ?, ?)")?
        .execute(params![m.id, op.user.id, created_at, seq, m.data])?;
    let n = op.db.last_insert_rowid();
    for file in &m.files {
        op.db.prepare_cached("UPDATE file SET message_n = ? WHERE id = ?")?.execute(params![n, file])?;
    }
    Ok(json!({ "id": m.id, "created_at": created_at, "seq": seq }).to_string().into())
}

/// Now, or right after the newest note.
fn latest(op: &Op) -> Result<i64> {
    Ok(op
        .db
        .prepare_cached("SELECT max(?2, 1 + coalesce((SELECT max(created_at) FROM message WHERE user_id = ?1), 0))")?
        .query_row([op.user.id, now()], |r| r.get(0))?)
}

fn owner(op: &Op, id: &str) -> Result<Option<i64>> {
    Ok(op.db.prepare_cached("SELECT user_id FROM message WHERE id = ?")?.query_row([id], |r| r.get(0)).optional()?)
}

#[derive(Deserialize)]
pub struct Edit {
    data: String,
    /// The version that was changed. If there is a newer one, nothing happens and the device gets that one.
    seq: Option<i64>,
    /// The text has changed, and not only the link preview or the reminder. Without `seq` it always counts as an edit.
    #[serde(default)]
    edited: bool,
    /// When to wake browsers up for the reminder. Only sent if one of them asked for it, see push.rs.
    push_at: Option<i64>,
    /// What is behind the public link has to say the same. It would be two more requests otherwise.
    copy: Option<links::Copy>,
    /// The live location is over, and so are its links.
    #[serde(default)]
    unlink: bool,
    /// A reminder has changed, so apps that are closed have to know now, see push.rs.
    #[serde(default)]
    wake: bool,
    /// See [`NewNotes`].
    from: Option<String>,
}

/// The answer has the text only if there is a newer version.
pub async fn edit(State(app): State<Arc<App>>, auth: Auth, Path(id): Path<String>, Json(e): Json<Edit>) -> Result<Response> {
    if e.data.is_empty() {
        return Err(Error::bad("The message is empty"));
    }
    let body = app
        .signed_in(auth, move |op| {
            let (version, deleted): (i64, bool) = op
                .db
                .prepare_cached("SELECT seq, deleted_at IS NOT NULL FROM message WHERE id = ? AND user_id = ?")?
                .query_row(params![id, op.user.id], |r| Ok((r.get(0)?, r.get(1)?)))
                .optional()?
                .ok_or_else(Error::not_found)?;
            if deleted || e.seq.is_some_and(|s| s != version) {
                return one(op, &id);
            }
            op.from.set(tag(e.from));
            let edited = e.seq.is_none() || e.edited;
            let push_at = if e.push_at.is_some() && push::wanted(&op.db, op.user.id)? { e.push_at } else { None };
            let seq = op.next_seq();
            let mut saved = op
                .db
                .prepare_cached(
                    "UPDATE message SET data = ?, edited_at = iif(?, ?, edited_at), seq = ?, push_at = ? WHERE id = ? RETURNING created_at, edited_at",
                )?
                .query_row(params![e.data, edited, now(), seq, push_at, id], |r| {
                    let mut saved = json!({ "id": id, "created_at": r.get::<_, i64>(0)?, "seq": seq });
                    if let Some(at) = r.get::<_, Option<i64>>(1)? {
                        saved["edited_at"] = at.into();
                    }
                    Ok(saved)
                })?;
            if e.unlink {
                links::end(op, &id, None)?;
            } else if let Some(linked) = e.copy.map(|c| links::follow(op, &id, seq, c)).transpose()?.flatten() {
                saved["linked"] = linked;
            }
            if push_at.is_some() {
                op.after(|app, _| app.reminders.notify_one());
            }
            if e.wake {
                push::tell_apps(op, &id, one(op, &id)?)?;
            }
            Ok(saved.to_string().into())
        })
        .await?;
    Ok(json_response(body))
}

#[derive(Deserialize)]
pub struct Deletion {
    /// The note had a reminder, see [Edit].
    wake: Option<String>,
}

pub async fn delete(State(app): State<Arc<App>>, auth: Auth, Path(id): Path<String>, Query(q): Query<Deletion>) -> Result<StatusCode> {
    check_id(&id)?;
    app.signed_in(auth, move |op| {
        let user = op.user.id;
        let found: Option<(i64, i64, bool)> = op
            .db
            .query_row("SELECT user_id, n, deleted_at IS NOT NULL FROM message WHERE id = ?", [&id], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))
            .optional()?;
        match found {
            Some((owner, ..)) if owner != user => return Err(Error::not_found()),
            Some((.., true)) => return Ok(StatusCode::NO_CONTENT),
            Some((_, n, _)) => {
                let files = files::ids(&op.db, "DELETE FROM file WHERE message_n = ? RETURNING id", n)?;
                for target in files.iter().chain([&id]) {
                    links::end(op, target, None)?;
                }
                op.after(move |app, _| files.iter().for_each(|f| unlink(&app.dir, f)));
                op.db.execute("DELETE FROM poll WHERE message_n = ?", [n])?;
                op.db.execute("UPDATE message SET data = NULL, push_at = NULL, deleted_at = ?, seq = ? WHERE n = ?", [now(), op.next_seq(), n])?;
            }
            // Deleted before it ever arrived: leave a tombstone, so a create still on its way loses.
            None => {
                op.db.execute(
                    "INSERT INTO message (id, user_id, created_at, deleted_at, seq) VALUES (?, ?, ?, ?, ?)",
                    params![id, user, latest(op)?, now(), op.next_seq()],
                )?;
            }
        }
        if q.wake.is_some() {
            push::tell_apps(op, &id, one(op, &id)?)?;
        }
        Ok(StatusCode::NO_CONTENT)
    })
    .await
}

#[derive(Deserialize)]
pub struct Page {
    before: Option<i64>,
}

/// History, newest first. `cursor` is read in the same snapshot, so following it with
/// `/api/events?since=cursor` misses nothing.
pub async fn list(State(app): State<Arc<App>>, auth: Auth, Query(p): Query<Page>) -> Result<Response> {
    let body = app
        .signed_in(auth, move |op| {
            let mut out = br#"{"messages":["#.to_vec();
            let mut history = op.db.prepare_cached(&format!(
                "{NOTE} WHERE user_id = ? AND created_at < ? AND deleted_at IS NULL ORDER BY created_at DESC"
            ))?;
            let rows = history.query([op.user.id, p.before.unwrap_or(i64::MAX)])?;
            let (_, more) = write_notes(&mut out, rows, if p.before.is_some() { PAGE } else { FIRST_PAGE })?;
            write!(out, r#"],"cursor":{},"more":{more}}}"#, op.seq())?;
            Ok(out)
        })
        .await?;
    Ok(json_response(body))
}

struct Batch {
    frame: Bytes,
    cursor: i64,
    more: bool,
    reset: bool,
}

/// The notes that have changed since then. The `first` one says everything else a device has to know too.
fn batch(op: &Op, since: i64, first: bool) -> Result<Batch> {
    let user = op.user.id;
    // The client knows more than we do: the database was restored from a backup. It has to start over.
    let reset = since > op.seq();
    let mut out = socket::start();
    out.extend(br#"{"messages":["#);
    let (mut cursor, mut more) = (op.seq(), false);
    if since < op.seq() {
        let mut q = op.db.prepare_cached(&format!("{NOTE} WHERE user_id = ? AND seq > ? ORDER BY seq"))?;
        let (last, rest) = write_notes(&mut out, q.query([user, since])?, BATCH)?;
        more = rest;
        cursor = last.filter(|_| more).unwrap_or(cursor);
    }
    write!(out, r#"],"cursor":{cursor},"reset":{reset},"more":{more}"#)?;
    if first {
        write!(out, r#","me":{},"push":{},"lists":{}"#, me_json(&op.db, user)?, push::wanted(&op.db, user)?, links::lists(&op.db, user)?)?;
    }
    out.push(b'}');
    Ok(Batch { frame: socket::finish(out), cursor, more, reset })
}

#[derive(Deserialize)]
pub struct Since {
    since: i64,
    #[serde(rename = "as")]
    tag: Option<String>,
}

/// Catch-up and live updates in one stream. The signal carries no notes: they always come from the database, so a
/// merged signal can't lose one.
pub async fn events(State(app): State<Arc<App>>, Query(q): Query<Since>, req: Request) -> Result<Response> {
    let auth = Auth::socket(req.headers());
    socket::open(req, move |mut socket| async move {
        let Err(end) = follow(&app, &mut socket, auth, q).await;
        socket.close(end).await;
    })
}

async fn follow(app: &Arc<App>, socket: &mut Socket, auth: Result<Auth>, Since { since, tag: name }: Since) -> std::result::Result<Infallible, End> {
    let (auth, name) = (auth?, tag(name));
    let first = move |op: &Op| {
        let queue = op.app.hub.device(op.user.id, op.user.session);
        Ok((op.user, queue, batch(op, since, true)?))
    };
    let (user, mut queue, mut next) = app.signed_in(auth.clone(), first).await?;
    loop {
        socket.send(&next.frame).await?;
        if next.reset {
            return Err(End(1000, "Start over".into()));
        }
        let (mut cursor, more) = (next.cursor, next.more);
        drop(next); // it can be long, and the next one may take days
        loop {
            match socket.next(&mut queue).await? {
                // Only now, so that a slow device can't fill the memory.
                Next::Said(m) if more && m == "more" => break,
                Next::Said(m) => relay(app, &user, &m).ok_or(UNEXPECTED)?,
                Next::Event(Event::Notes { before, last, from }) => {
                    if more || last <= cursor {
                        continue;
                    }
                    if name.is_none() || from.as_deref() != name.as_deref() || before != cursor {
                        break;
                    }
                    cursor = last;
                    socket.send(&socket::text(&json!({ "messages": [], "cursor": cursor, "reset": false, "more": false }))).await?;
                }
                Next::Event(Event::Text(message)) => socket.send(&message).await?,
                Next::Event(Event::Close(..)) => {} // the socket ends by itself
            }
        }
        next = app.signed_in(auth.clone(), move |op| batch(op, cursor, false)).await?;
    }
}

/// Live locations. The device that shares its location only sends it while somebody looks, so whoever does has to say
/// it. The positions are encrypted, and nothing of this is kept.
#[derive(Deserialize)]
#[serde(rename_all = "lowercase")]
enum Relay {
    /// The first time they don't have the newest position yet.
    Watch {
        id: String,
        #[serde(default)]
        first: bool,
    },
    Live {
        id: String,
        data: String,
    },
}

/// For the other devices of the account, and whoever has the public link open.
fn relay(app: &App, user: &User, message: &str) -> Option<()> {
    let relay = serde_json::from_str(message).ok()?;
    let (Relay::Watch { id, .. } | Relay::Live { id, .. }) = &relay;
    check_id(id).ok()?;
    let message = match &relay {
        Relay::Watch { id, first } => json!({ "watch": { "id": id, "first": first } }),
        Relay::Live { id, data } => {
            if data.is_empty() || data.len() > links::POSITION {
                return None;
            }
            app.hub.tell(user.id, id, &socket::text(&json!({ "live": data })));
            json!({ "live": { "id": id, "data": data } })
        }
    };
    let message = socket::text(&message);
    app.hub.each(user.id, "", |p| (p.session != user.session).then(|| Event::Text(message.clone())));
    Some(())
}
