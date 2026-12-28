//! Public links to checklists and snippets: one to look and one to change. Whoever has a link has its key, but not the key of the
//! notes, so they see and change a copy. The devices of the account bring the changes into the note, because only they
//! can read both. Both links have the same key, so it is up to the server that the first one can't change anything.

use crate::{
    auth::{random_hex, User},
    db::now,
    App, Error, Result,
};
use axum::{
    body::Body,
    extract::{Path, State},
    http::{header, StatusCode},
    response::{IntoResponse, Response},
    Json,
};
use rusqlite::{params, Connection, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{convert::Infallible, sync::Arc, time::Duration};
use tokio::time::{sleep, timeout_at, Instant};

/// Encrypted, when others can change it. Together with the rest of a request it fits into what somebody without an account may send.
const MAX_LIST: usize = 48 * 1024;
/// Encrypted, when others can only look.
const MAX_COPY: usize = 512 * 1024;
/// Then the browser connects again. It keeps connections that were lost without a goodbye from staying forever.
const VISIT: Duration = Duration::from_secs(300);
const HEARTBEAT: Duration = Duration::from_secs(15);

/// The links of a note as its account sees them, with the copy if there are any. None if there is no such note.
fn links(db: &Connection, user: i64, id: &str) -> Result<Option<Value>> {
    Ok(db
        .query_row(
            "SELECT l.data, version, l.seq, read_token, write_token FROM message m LEFT JOIN note_copy l ON message_n = n
             WHERE m.id = ? AND user_id = ? AND deleted_at IS NULL",
            params![id, user],
            |r| {
                Ok(json!({ "data": r.get::<_, Option<String>>(0)?, "version": r.get::<_, Option<i64>>(1)?,
                    "seq": r.get::<_, Option<i64>>(2)?, "read": r.get::<_, Option<String>>(3)?, "write": r.get::<_, Option<String>>(4)? }))
            },
        )
        .optional()?)
}

pub async fn get(State(app): State<Arc<App>>, user: User, Path(id): Path<String>) -> Result<Json<Value>> {
    app.run(move |db| links(db, user.id, &id)?.map(Json).ok_or_else(Error::not_found)).await
}

fn check(data: &str, write: bool) -> Result<()> {
    if data.is_empty() {
        return Err(Error::bad("Invalid copy"));
    }
    let (max, text) = if write {
        (MAX_LIST, "This checklist is too long for a link that can change it")
    } else {
        (MAX_COPY, "This note is too long for a public link")
    };
    if data.len() > max { Err(Error(StatusCode::PAYLOAD_TOO_LARGE, text.into())) } else { Ok(()) }
}

fn columns(kind: &str) -> Result<(&'static str, &'static str)> {
    match kind {
        "read" => Ok(("read_token", "read_at")),
        "write" => Ok(("write_token", "write_at")),
        _ => Err(Error::not_found()),
    }
}

#[derive(Deserialize)]
pub struct Copy {
    data: String,
    /// The version that was changed. Not needed for a new link.
    #[serde(default)]
    version: i64,
    #[serde(default)]
    seq: i64,
}

/// Makes one of the links. The copy stays as it is if the other link is there already, it may have changes in it.
pub async fn create(State(app): State<Arc<App>>, user: User, Path((id, kind)): Path<(String, String)>, Json(c): Json<Copy>) -> Result<Json<Value>> {
    let (token, at) = columns(&kind)?;
    let made = app
        .run(move |db| {
            let known = links(db, user.id, &id)?.ok_or_else(Error::not_found)?;
            check(known["data"].as_str().unwrap_or(&c.data), kind == "write")?;
            db.execute(
                &format!(
                    "INSERT INTO note_copy (message_n, data, version, seq, {token}, {at}) SELECT n, ?, 1, ?, ?, ? FROM message
                     WHERE id = ? AND user_id = ? AND deleted_at IS NULL
                     ON CONFLICT (message_n) DO UPDATE SET {token} = excluded.{token}, {at} = excluded.{at} WHERE {token} IS NULL"
                ),
                params![c.data, c.seq, random_hex::<16>(), now(), id, user.id],
            )?;
            links(db, user.id, &id)?.ok_or_else(Error::not_found)
        })
        .await?;
    app.changed.send_replace(());
    Ok(Json(made))
}

/// Ends one of the links and returns the copy as it was then, so that no change made until now is lost.
pub async fn revoke(State(app): State<Arc<App>>, user: User, Path((id, kind)): Path<(String, String)>) -> Result<Json<Value>> {
    let (token, at) = columns(&kind)?;
    let last = app
        .run(move |db| {
            let tx = db.transaction()?;
            let last = links(&tx, user.id, &id)?.ok_or_else(Error::not_found)?;
            tx.execute(
                &format!("UPDATE note_copy SET {token} = NULL, {at} = NULL WHERE message_n = (SELECT n FROM message WHERE id = ? AND user_id = ?)"),
                params![id, user.id],
            )?;
            tx.execute("DELETE FROM note_copy WHERE read_token IS NULL AND write_token IS NULL", [])?;
            tx.commit()?;
            Ok(last)
        })
        .await?;
    app.changed.send_replace(());
    Ok(Json(last))
}

/// A device brings the copy up to date with the note. The answer is how it is now, and 409 if it wasn't what the device has seen.
pub async fn put(State(app): State<Arc<App>>, user: User, Path(id): Path<String>, Json(c): Json<Copy>) -> Result<Response> {
    let (changed, now) = app
        .run(move |db| {
            check(&c.data, !links(db, user.id, &id)?.ok_or_else(Error::not_found)?["write"].is_null())?;
            let changed = db.execute(
                "UPDATE note_copy SET data = ?, version = version + 1, seq = ?
                 WHERE message_n = (SELECT n FROM message WHERE id = ? AND user_id = ?) AND version = ?",
                params![c.data, c.seq, id, user.id, c.version],
            )?;
            Ok((changed == 1, links(db, user.id, &id)?.ok_or_else(Error::not_found)?))
        })
        .await?;
    app.changed.send_replace(());
    Ok((if changed { StatusCode::OK } else { StatusCode::CONFLICT }, Json(now)).into_response())
}

/// The note was changed just now, and the copy says the same if it is still the one the device knows. Otherwise the device
/// has to look at it first.
pub fn update(db: &Connection, id: &str, c: &Copy) -> Result<Option<Value>> {
    Ok(db
        .query_row(
            "UPDATE note_copy SET data = ?1, version = version + 1, seq = m.seq FROM (SELECT n, seq FROM message WHERE id = ?2) m
             WHERE message_n = m.n AND version = ?3 AND note_copy.seq <> 0 AND length(?1) BETWEEN 1 AND iif(write_token IS NULL, ?4, ?5)
             RETURNING version, seq",
            params![c.data, id, c.version, MAX_COPY as i64, MAX_LIST as i64],
            |r| Ok(json!({ "id": id, "version": r.get::<_, i64>(0)?, "seq": r.get::<_, i64>(1)? })),
        )
        .optional()?)
}

/// What is behind a link. It never says that there is another one.
pub fn behind(db: &Connection, token: &str) -> Result<Option<(i64, Value)>> {
    Ok(db
        .query_row(
            "SELECT version, data, write_token IS ?1 FROM note_copy WHERE read_token = ?1 OR write_token = ?1",
            [token],
            |r| {
                let version = r.get(0)?;
                Ok((version, json!({ "data": r.get::<_, String>(1)?, "version": version, "write": r.get::<_, bool>(2)? })))
            },
        )
        .optional()?)
}

/// Public. Changes the copy and nothing else, and only with the link that may.
pub async fn change(app: Arc<App>, token: String, c: Copy) -> Result<Response> {
    check(&c.data, true)?;
    let a = app.clone();
    let (changed, now) = app
        .run(move |db| {
            let (_, copy) = behind(db, &token)?.ok_or_else(Error::not_found)?;
            if copy["write"] != true {
                return Err(Error(StatusCode::FORBIDDEN, "This link is only for looking".into()));
            }
            a.limits.write(&token)?;
            let changed = db.execute(
                "UPDATE note_copy SET data = ?, version = version + 1, seq = 0 WHERE write_token = ? AND version = ?",
                params![c.data, token, c.version],
            )?;
            Ok((changed == 1, behind(db, &token)?.ok_or_else(Error::not_found)?.1))
        })
        .await?;
    if changed {
        app.changed.send_replace(());
    }
    let status = if changed { StatusCode::OK } else { StatusCode::CONFLICT };
    Ok((status, [(header::CACHE_CONTROL, "no-store")], Json(now)).into_response())
}

/// Public. The copy as it is now, and again after every change.
pub fn follow(app: Arc<App>, token: String) -> Response {
    let mut changed = app.changed.subscribe();
    let stream = async_stream::stream! {
        let end = Instant::now() + VISIT;
        let mut last = Value::Null;
        yield Ok::<_, Infallible>("retry: 2000\n\n".to_string());
        loop {
            changed.borrow_and_update();
            let link = token.clone();
            let Ok(copy) = app.run(move |db| behind(db, &link)).await else { return };
            let Some((_, copy)) = copy else {
                yield Ok("data: {\"over\":true}\n\n".to_string());
                return;
            };
            if copy != last {
                yield Ok(format!("data: {}\n\n", json!({ "list": copy })));
                last = copy;
            } else {
                yield Ok(":\n\n".to_string());
            }
            let next = timeout_at(end, async {
                tokio::select! {
                    _ = changed.changed() => {}
                    _ = sleep(HEARTBEAT) => {}
                }
            });
            if next.await.is_err() { return }
        }
    };
    let headers = [
        (header::CONTENT_TYPE, "text/event-stream"),
        (header::CACHE_CONTROL, "no-store, no-transform"),
        (header::HeaderName::from_static("x-accel-buffering"), "no"),
    ];
    (headers, Body::from_stream(stream)).into_response()
}

/// For the devices of an account: which of its notes have a copy, and whether it says the same as the note.
// ponytail: reads all rows of the server, which are few and short without the copies. An index by account if that changes.
pub fn of(db: &Connection, user: i64) -> Result<String> {
    // CROSS makes SQLite start with the few links. Otherwise it goes through all notes of the user.
    Ok(db.prepare_cached(
        "SELECT coalesce(json_group_array(json_object('id', m.id, 'version', version, 'seq', l.seq)), '[]')
         FROM note_copy l CROSS JOIN message m ON n = message_n WHERE user_id = ?",
    )?
    .query_row([user], |r| r.get(0))?)
}
