use crate::{
    auth::User,
    db::{next_seq, now},
    files::{check_id, unlink},
    lists, polls, push, App, Error, Result,
};
use axum::{
    body::Body,
    extract::{Path, Query, State},
    http::{header, StatusCode},
    response::{IntoResponse, Response},
    Json,
};
use rusqlite::{params, OptionalExtension, Transaction};
use serde::Deserialize;
use std::{convert::Infallible, sync::Arc, time::Duration};

const HEARTBEAT: Duration = Duration::from_secs(15);
const BATCH: usize = 200;
/// Of the history. A new device shows the first one at once. The rest should take few requests, but apps wait only
/// 15 s for each, and it is kept in memory.
const FIRST_PAGE: usize = 100;
const PAGE: usize = 500;
const PAGE_BYTES: usize = 1_000_000;

/// A message as JSON, built by SQLite so rows go straight to the socket.
const MESSAGE: &str = "json_object(
  'id', m.id, 'thread_id', m.thread_id, 'data', m.data, 'created_at', m.created_at, 'edited_at', m.edited_at,
  'deleted', json(iif(m.deleted_at IS NULL, 'false', 'true')), 'seq', m.seq)";

fn json_response(body: String) -> Response {
    ([(header::CONTENT_TYPE, "application/json")], body).into_response()
}

fn one(tx: &Transaction, id: &str) -> Result<String> {
    Ok(tx.query_row(&format!("SELECT {MESSAGE} FROM message m WHERE m.id = ?"), [id], |r| r.get(0))?)
}

#[derive(Deserialize)]
pub struct NewMessage {
    /// The text and what the files are, encrypted.
    data: String,
    thread_id: Option<i64>,
    #[serde(default)]
    files: Vec<String>,
    /// When it was written, if that was before the device had a server. Otherwise the time is now.
    created_at: Option<i64>,
}

pub async fn put(
    State(app): State<Arc<App>>,
    user: User,
    Path(id): Path<String>,
    Json(m): Json<NewMessage>,
) -> Result<Response> {
    check_id(&id)?;
    if m.data.is_empty() {
        return Err(Error::bad("The message is empty"));
    }
    let a = app.clone();
    let json = app
        .run(move |db| {
            let tx = db.transaction()?;
            // A repeated request (or one already overtaken by a delete) returns what is stored.
            if let Some(owner) = owner(&tx, &id)? {
                return if owner == user.id { one(&tx, &id) } else { Err(Error::conflict("Message id already used")) };
            }
            let thread: i64 = tx
                .query_row(
                    "SELECT id FROM thread WHERE user_id = ?1 AND iif(?2 IS NULL, is_default, id = ?2)",
                    params![user.id, m.thread_id],
                    |r| r.get(0),
                )
                .optional()?
                .ok_or_else(|| Error::bad("Unknown thread"))?;
            for file in &m.files {
                let size: Option<i64> = tx
                    .query_row(
                        "SELECT size FROM file WHERE id = ? AND user_id = ?
                         AND NOT EXISTS (SELECT 1 FROM message_file WHERE file_id = file.id)",
                        params![file, user.id],
                        |r| r.get(0),
                    )
                    .optional()?;
                if size.is_none_or(|size| a.received(file) != size as u64) {
                    return Err(Error::conflict("files_missing")); // the client uploads them again
                }
            }
            let created_at: i64 = match m.created_at {
                // The first free moment from then on, because no two notes of an account have the same time.
                Some(at) => tx.query_row(
                    "WITH RECURSIVE moment(at) AS (VALUES (?2) UNION ALL SELECT at + 1 FROM moment
                       WHERE EXISTS (SELECT 1 FROM message WHERE user_id = ?1 AND created_at = at))
                     SELECT max(at) FROM moment",
                    params![user.id, at.clamp(0, now())],
                    |r| r.get(0),
                )?,
                None => tx.query_row(
                    "SELECT max(?2, 1 + coalesce((SELECT max(created_at) FROM message WHERE user_id = ?1), 0))",
                    params![user.id, now()],
                    |r| r.get(0),
                )?,
            };
            let seq = next_seq(&tx, user.id)?;
            tx.execute(
                "INSERT INTO message (id, user_id, thread_id, data, created_at, seq) VALUES (?, ?, ?, ?, ?, ?)",
                params![id, user.id, thread, m.data, created_at, seq],
            )?;
            let n = tx.last_insert_rowid();
            for (i, file) in m.files.iter().enumerate() {
                tx.execute("INSERT INTO message_file VALUES (?, ?, ?)", params![n, file, i as i64])?;
            }
            let json = one(&tx, &id)?;
            tx.commit()?;
            Ok(json)
        })
        .await?;
    app.changed.send_replace(());
    Ok(json_response(json))
}

fn owner(tx: &Transaction, id: &str) -> Result<Option<i64>> {
    Ok(tx.query_row("SELECT user_id FROM message WHERE id = ?", [id], |r| r.get(0)).optional()?)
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
    copy: Option<lists::Copy>,
    /// A reminder has changed, so apps that are closed have to know now, see push.rs.
    #[serde(default)]
    wake: bool,
}

pub async fn edit(
    State(app): State<Arc<App>>,
    user: User,
    Path(id): Path<String>,
    Json(e): Json<Edit>,
) -> Result<Response> {
    if e.data.is_empty() {
        return Err(Error::bad("The message is empty"));
    }
    let (json, pushes) = app
        .run(move |db| {
            let tx = db.transaction()?;
            if owner(&tx, &id)? != Some(user.id) {
                return Err(Error::not_found());
            }
            let seq = next_seq(&tx, user.id)?;
            let changed = tx.execute(
                "UPDATE message SET data = ?1, body = '', edited_at = iif(?2 IS NULL OR ?6, ?3, edited_at), seq = ?4, push_at = ?7
                 WHERE id = ?5 AND deleted_at IS NULL AND (?2 IS NULL OR seq = ?2)",
                params![e.data, e.seq, now(), seq, id, e.edited, e.push_at],
            )?;
            let mut json = one(&tx, &id)?;
            let pushes = if e.wake && changed == 1 { push::for_apps(&tx, &user, &id, &json)? } else { vec![] };
            if changed == 1 {
                if let Some(linked) = e.copy.map(|c| lists::update(&tx, &id, &c)).transpose()?.flatten() {
                    json.pop();
                    json += &format!(",\"linked\":{linked}}}");
                }
                tx.commit()?;
            }
            Ok((json, pushes))
        })
        .await?;
    app.changed.send_replace(());
    app.send_pushes(pushes);
    Ok(json_response(json))
}

#[derive(Deserialize)]
pub struct Deletion {
    /// The note had a reminder, see [Edit].
    wake: Option<String>,
}

pub async fn delete(State(app): State<Arc<App>>, user: User, Path(id): Path<String>, Query(q): Query<Deletion>) -> Result<StatusCode> {
    check_id(&id)?;
    let a = app.clone();
    let pushes = app.run(move |db| {
        let tx = db.transaction()?;
        match owner(&tx, &id)? {
            Some(owner) if owner != user.id => return Err(Error::not_found()),
            Some(_) => {}
            // Deleted before it ever arrived: leave a tombstone, so a create still on its way loses.
            None => {
                tx.execute(
                    "INSERT INTO message (id, user_id, thread_id, created_at, seq) VALUES (?1, ?2,
                       (SELECT id FROM thread WHERE user_id = ?2 AND is_default = 1),
                       max(?3, 1 + coalesce((SELECT max(created_at) FROM message WHERE user_id = ?2), 0)), ?4)",
                    params![id, user.id, now(), next_seq(&tx, user.id)?],
                )?;
            }
        }
        let gone: bool =
            tx.query_row("SELECT deleted_at IS NOT NULL FROM message WHERE id = ?", [&id], |r| r.get(0))?;
        if gone {
            return Ok(vec![]);
        }
        let files = tx
            .prepare(
                "DELETE FROM file WHERE id IN
                 (SELECT file_id FROM message_file JOIN message ON n = message_n WHERE message.id = ?) RETURNING id",
            )?
            .query_map([&id], |r| r.get::<_, String>(0))?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        let seq = next_seq(&tx, user.id)?;
        tx.execute(
            "UPDATE message SET body = '', data = NULL, push_at = NULL, deleted_at = ?, seq = ? WHERE id = ?",
            params![now(), seq, id],
        )?;
        tx.execute("DELETE FROM note_share WHERE message_n = (SELECT n FROM message WHERE id = ?)", [&id])?;
        tx.execute("DELETE FROM note_copy WHERE message_n = (SELECT n FROM message WHERE id = ?)", [&id])?;
        tx.execute("DELETE FROM poll WHERE message_n = (SELECT n FROM message WHERE id = ?)", [&id])?;
        let pushes = if q.wake.is_some() { push::for_apps(&tx, &user, &id, &one(&tx, &id)?)? } else { vec![] };
        tx.commit()?;
        files.iter().for_each(|f| unlink(&a, f));
        Ok(pushes)
    })
    .await?;
    app.changed.send_replace(());
    app.send_pushes(pushes);
    Ok(StatusCode::NO_CONTENT)
}

#[derive(Deserialize)]
pub struct Page {
    before: Option<i64>,
}

/// History, newest first. `cursor` is read in the same snapshot, so following it with
/// `/api/events?since=cursor` misses nothing.
pub async fn list(State(app): State<Arc<App>>, user: User, Query(p): Query<Page>) -> Result<Response> {
    let body = app
        .run(move |db| {
            let tx = db.transaction()?;
            let cursor: i64 = tx.query_row("SELECT last_seq FROM user WHERE id = ?", [user.id], |r| r.get(0))?;
            let limit = if p.before.is_some() { PAGE } else { FIRST_PAGE };
            let mut history = tx.prepare(&format!(
                "SELECT {MESSAGE} FROM message m WHERE m.user_id = ?1 AND m.created_at < ?2 AND m.data IS NOT NULL
                 ORDER BY m.created_at DESC"
            ))?;
            let mut rows = history.query(params![user.id, p.before.unwrap_or(i64::MAX)])?;
            let (mut messages, mut count, mut more) = (String::new(), 0, false);
            while let Some(row) = rows.next()? {
                if count == limit || messages.len() > PAGE_BYTES {
                    more = true;
                    break;
                }
                if count > 0 {
                    messages.push(',');
                }
                messages.push_str(row.get_ref(0)?.as_str().map_err(rusqlite::Error::from)?);
                count += 1;
            }
            Ok(format!(r#"{{"messages":[{messages}],"cursor":{cursor},"more":{more}}}"#))
        })
        .await?;
    Ok(json_response(body))
}

struct Batch {
    messages: Vec<String>,
    cursor: i64,
    reset: bool,
    /// The public links to checklists.
    lists: String,
    /// What has changed in polls, and the versions this device knows then.
    polls: Vec<serde_json::Value>,
    seen: polls::Seen,
}

/// None when the session no longer exists.
fn batch(db: &mut rusqlite::Connection, user: User, since: i64, seen: Option<polls::Seen>) -> Result<Option<Batch>> {
    let tx = db.transaction()?;
    let last: Option<i64> = tx
        .query_row(
            "SELECT u.last_seq FROM session s JOIN user u ON u.id = s.user_id WHERE s.id = ?",
            [user.session],
            |r| r.get(0),
        )
        .optional()?;
    let Some(last) = last else { return Ok(None) };
    // The client knows more than we do: the database was restored from a backup. It has to start over.
    if since > last {
        return Ok(Some(Batch { messages: vec![], cursor: last, reset: true, lists: String::new(), polls: vec![], seen: polls::Seen::new() }));
    }
    let mut cursor = since;
    let messages = if since == last {
        vec![]
    } else {
        tx.prepare_cached(&format!(
            "SELECT {MESSAGE}, m.seq FROM message m WHERE m.user_id = ? AND m.seq > ?
             AND (m.data IS NOT NULL OR m.deleted_at IS NOT NULL) ORDER BY m.seq LIMIT {BATCH}"
        ))?
        .query_map([user.id, since], |r| {
            cursor = r.get(1)?;
            r.get(0)
        })?
        .collect::<rusqlite::Result<_>>()?
    };
    let lists = lists::of(&tx, user.id)?;
    let (polls, seen) = polls::news(&tx, user.id, seen)?;
    Ok(Some(Batch { messages, cursor, reset: false, lists, polls, seen }))
}

#[derive(Deserialize)]
pub struct Since {
    since: i64,
}

/// Catch-up and live updates in one stream. The wake-up signal carries no data: messages always come
/// from the database, so a missed or merged signal can't lose one.
pub async fn events(State(app): State<Arc<App>>, user: User, Query(Since { since }): Query<Since>) -> Response {
    let stream = async_stream::stream! {
        let mut changed = app.changed.subscribe();
        let mut live = app.live.subscribe();
        let mut cursor = since;
        let mut lists = "[]".to_string();
        let mut seen = None;
        let mut hello = true; // the first batch is sent even when empty: it tells the client it is live
        loop {
            changed.borrow_and_update();
            loop {
                let Ok(Some(b)) = app.run(move |db| batch(db, user, cursor, seen)).await else { return };
                let full = b.messages.len() == BATCH;
                cursor = b.cursor;
                seen = Some(b.seen);
                // After the notes they belong to. Older apps ignore them.
                let mut linked = if full || b.reset || b.lists == lists { String::new() } else { format!(",\"lists\":{}", b.lists) };
                if !b.polls.is_empty() {
                    linked += &format!(",\"polls\":{}", serde_json::Value::from(b.polls));
                }
                if hello || b.reset || !b.messages.is_empty() || !linked.is_empty() {
                    hello = false;
                    yield Ok::<_, Infallible>(format!(
                        "data: {{\"messages\":[{}],\"cursor\":{},\"reset\":{}{linked}}}\n\n",
                        b.messages.join(","), b.cursor, b.reset
                    ));
                }
                if !full { lists = b.lists }
                if b.reset { return }
                if !full { break }
            }
            loop {
                tokio::select! {
                    _ = changed.changed() => break,
                    _ = tokio::time::sleep(HEARTBEAT) => {
                        yield Ok(":\n\n".to_string());
                        break;
                    }
                    Ok(s) = live.recv() => if s.user == user.id && s.session != user.session {
                        yield Ok(format!("data: {{\"messages\":[],\"cursor\":{cursor},\"reset\":false,{}}}\n\n", s.json()));
                    }
                }
            }
        }
    };
    (
        [
            (header::CONTENT_TYPE, "text/event-stream"),
            (header::CACHE_CONTROL, "no-cache, no-transform"),
            (header::HeaderName::from_static("x-accel-buffering"), "no"), // nginx: don't hold events back
        ],
        Body::from_stream(stream),
    )
        .into_response()
}
