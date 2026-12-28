//! Live locations. The server passes the encrypted positions on and keeps none of them. The device that shares its
//! location only sends them while somebody looks, so whoever does has to say it.

use crate::{
    auth::{random_hex, User},
    db::now,
    files::{check_id, MAX_SHARE},
    lists, polls, App, Error, Result,
};
use axum::{
    body::Body,
    extract::{Path, Query, State},
    http::{header, StatusCode},
    response::{IntoResponse, Response},
    Json,
};
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{convert::Infallible, sync::Arc, time::Duration};
use tokio::time::{interval, timeout_at, Instant};

const MAX_POSITION: usize = 1024;
/// The device stops sending 70 seconds after the last sign that somebody looks.
const LOOKING: Duration = Duration::from_secs(30);
/// A visitor whose connection was lost without a goodbye counts as looking until then. Browsers reconnect by themselves.
const VISIT: Duration = Duration::from_secs(300);

/// For the devices of one account, except for the one it's from.
#[derive(Clone)]
pub struct Signal {
    pub user: i64,
    /// 0 for visitors of a public link.
    pub session: i64,
    pub note: String,
    pub what: What,
}

#[derive(Clone)]
pub enum What {
    /// Somebody looks. The first time they don't have the newest position yet.
    Watch { first: bool },
    Position(String),
}

impl Signal {
    /// The rest of an event. Older apps ignore it.
    pub fn json(&self) -> String {
        match &self.what {
            What::Watch { first } => format!(r#""watch":{}"#, json!({ "id": self.note, "first": first })),
            What::Position(data) => format!(r#""live":{}"#, json!({ "id": self.note, "data": data })),
        }
    }
}

#[derive(Deserialize)]
pub struct Watch {
    #[serde(default)]
    first: bool,
}

pub async fn watch(State(app): State<Arc<App>>, user: User, Path(id): Path<String>, Json(w): Json<Watch>) -> Result<StatusCode> {
    check_id(&id)?;
    // An error only means that nobody is connected.
    let _ = app.live.send(Signal { user: user.id, session: user.session, note: id, what: What::Watch { first: w.first } });
    Ok(StatusCode::NO_CONTENT)
}

#[derive(Deserialize)]
pub struct Position {
    data: String,
}

pub async fn position(State(app): State<Arc<App>>, user: User, Path(id): Path<String>, Json(p): Json<Position>) -> Result<StatusCode> {
    check_id(&id)?;
    if p.data.is_empty() || p.data.len() > MAX_POSITION {
        return Err(Error::bad("Invalid position"));
    }
    let _ = app.live.send(Signal { user: user.id, session: user.session, note: id, what: What::Position(p.data) });
    Ok(StatusCode::NO_CONTENT)
}

#[derive(Deserialize)]
pub struct NewShare {
    data: String,
    until: Option<i64>,
}

/// Makes a public link to a note, or changes what is behind it. A note has at most one.
pub async fn share(State(app): State<Arc<App>>, user: User, Path(id): Path<String>, Json(s): Json<NewShare>) -> Result<Json<Value>> {
    if s.data.is_empty() || s.data.len() > MAX_SHARE {
        return Err(Error::bad("Invalid link"));
    }
    let token = app
        .run(move |db| {
            db.query_row(
                "INSERT INTO note_share SELECT ?, n, ?, ?, ? FROM message WHERE id = ? AND user_id = ? AND deleted_at IS NULL
                 ON CONFLICT (message_n) DO UPDATE SET data = excluded.data, until = excluded.until RETURNING token",
                params![random_hex::<16>(), s.data, s.until, now(), id, user.id],
                |r| r.get::<_, String>(0),
            )
            .optional()?
            .ok_or_else(Error::not_found)
        })
        .await?;
    app.changed.send_replace(()); // visitors notice a new end
    Ok(Json(json!({ "token": token })))
}

pub async fn unshare(State(app): State<Arc<App>>, user: User, Path(id): Path<String>) -> Result<StatusCode> {
    app.run(move |db| {
        db.execute(
            "DELETE FROM note_share WHERE message_n = (SELECT n FROM message WHERE id = ? AND user_id = ?)",
            params![id, user.id],
        )?;
        // For apps that don't know links to checklists. They show them all as links to notes.
        db.execute("DELETE FROM list_share WHERE message_n = (SELECT n FROM message WHERE id = ? AND user_id = ?)", params![id, user.id])?;
        // The same for polls. The votes stay.
        db.execute(
            "UPDATE poll SET read_token = NULL, read_at = NULL, write_token = NULL, write_at = NULL
             WHERE message_n = (SELECT n FROM message WHERE id = ? AND user_id = ?)",
            params![id, user.id],
        )?;
        Ok(())
    })
    .await?;
    app.changed.send_replace(());
    Ok(StatusCode::NO_CONTENT)
}

/// The account and the note behind a link, until it is revoked or over.
async fn behind(app: &Arc<App>, token: &str) -> Result<Option<(i64, String)>> {
    let token = token.to_string();
    app.run(move |db| {
        Ok(db
            .query_row(
                "SELECT m.user_id, m.id FROM note_share JOIN message m ON n = message_n WHERE token = ? AND until > ?",
                params![token, now()],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?)
    })
    .await
}

/// Public. The changes of a checklist or a poll, or positions as they come. An open one means that somebody looks.
pub async fn follow(State(app): State<Arc<App>>, Path(token): Path<String>, Query(visitor): Query<polls::Visitor>) -> Result<Response> {
    if let Some(poll) = polls::follow(&app, &token, visitor).await? {
        return Ok(poll);
    }
    let link = token.clone();
    if app.run(move |db| lists::behind(db, &link)).await?.is_some() {
        return Ok(lists::follow(app, token));
    }
    let (mut live, mut changed) = (app.live.subscribe(), app.changed.subscribe());
    let (user, note) = behind(&app, &token).await?.ok_or_else(Error::not_found)?;
    let stream = async_stream::stream! {
        let end = Instant::now() + VISIT;
        let mut looking = interval(LOOKING);
        let mut first = true;
        yield Ok::<_, Infallible>("retry: 2000\n\n".to_string());
        loop {
            let next = timeout_at(end, async {
                tokio::select! {
                    s = live.recv() => s.ok(),
                    _ = changed.changed() => None,
                    _ = looking.tick() => {
                        let _ = app.live.send(Signal { user, session: 0, note: note.clone(), what: What::Watch { first: std::mem::take(&mut first) } });
                        None
                    }
                }
            });
            match next.await {
                Err(_) => return,
                Ok(Some(Signal { user: u, note: n, what: What::Position(data), .. })) if u == user && n == note => {
                    yield Ok(format!("data: {}\n\n", json!({ "live": data })));
                }
                Ok(Some(_)) => {}
                Ok(None) => {
                    if !matches!(behind(&app, &token).await, Ok(Some(_))) {
                        yield Ok("data: {\"over\":true}\n\n".to_string());
                        return;
                    }
                    yield Ok(":\n\n".to_string());
                }
            }
        }
    };
    let headers = [
        (header::CONTENT_TYPE, "text/event-stream"),
        (header::CACHE_CONTROL, "no-store, no-transform"),
        (header::HeaderName::from_static("x-accel-buffering"), "no"),
    ];
    Ok((headers, Body::from_stream(stream)).into_response())
}
