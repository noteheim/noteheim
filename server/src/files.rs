use crate::{
    auth::{random_hex, MediaUser, User},
    db::now,
    lists, polls, App, Error, Result,
};
use axum::{
    body::{Body, Bytes},
    extract::{Path, Query, Request, State},
    http::{header, HeaderValue, StatusCode},
    response::{IntoResponse, Response},
    Json,
};
use futures_util::StreamExt;
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    path::PathBuf,
    sync::Arc,
    time::{Duration, SystemTime},
};
use tokio::io::{AsyncSeekExt, AsyncWriteExt};
use tower::ServiceExt;
use tower_http::services::ServeFile;

const ABANDONED: Duration = Duration::from_secs(24 * 3600);
const MAX_THUMB: usize = 512 * 1024;
pub const MAX_SHARE: usize = 16 * 1024;

/// Ids become file names, so only a canonical UUID is accepted.
pub fn check_id(id: &str) -> Result<()> {
    let ok = id.len() == 36
        && id.bytes().enumerate().all(|(i, b)| match i {
            8 | 13 | 18 | 23 => b == b'-',
            _ => matches!(b, b'0'..=b'9' | b'a'..=b'f'),
        });
    ok.then_some(()).ok_or_else(|| Error::bad("Invalid id"))
}

pub fn unlink(app: &App, id: &str) {
    let _ = std::fs::remove_file(app.file(id));
    let _ = std::fs::remove_file(app.thumb(id));
}

impl App {
    pub fn file(&self, id: &str) -> PathBuf {
        self.dir.join("files").join(id)
    }

    pub fn thumb(&self, id: &str) -> PathBuf {
        self.dir.join("files").join(format!("{id}.thumb"))
    }

    /// The length on disk is the only record of upload progress, so it is right even after a crash.
    pub fn received(&self, id: &str) -> u64 {
        std::fs::metadata(self.file(id)).map_or(0, |m| m.len())
    }

    /// Deletes uploads that never became part of a message, and files nothing refers to.
    pub async fn collect_garbage(self: &Arc<Self>) -> Result<()> {
        let app = self.clone();
        let names = tokio::task::spawn_blocking(move || -> Result<Vec<_>> {
            Ok(std::fs::read_dir(app.dir.join("files"))?.flatten().map(|e| e.file_name()).collect())
        })
        .await
        .map_err(|e| Error::internal(e.to_string()))??;
        // Nobody can read or write meanwhile, so an account with 100,000 files is not checked at once.
        for some in names.chunks(200) {
            let (app, some) = (self.clone(), some.to_vec());
            self.run(move |db| {
                for name in some {
                    let name = name.to_string_lossy();
                    let id = name.trim_end_matches(".thumb");
                    let attached: Option<bool> = db
                        .prepare_cached("SELECT EXISTS(SELECT 1 FROM message_file WHERE file_id = f.id) FROM file f WHERE f.id = ?")?
                        .query_row([id], |r| r.get(0))
                        .optional()?;
                    let old = || {
                        std::fs::metadata(app.dir.join("files").join(&*name))
                            .and_then(|m| m.modified())
                            .is_ok_and(|t| SystemTime::now().duration_since(t).is_ok_and(|age| age > ABANDONED))
                    };
                    if attached.is_none() || (attached == Some(false) && old()) {
                        db.execute("DELETE FROM file WHERE id = ?", [id])?;
                        unlink(&app, id);
                    }
                }
                Ok(())
            })
            .await?;
        }
        Ok(())
    }
}

#[derive(Deserialize)]
pub struct NewFile {
    id: String,
    size: i64,
}

/// Announces a file and says how much of it is already here. Safe to repeat: that is how an upload resumes.
pub async fn create(State(app): State<Arc<App>>, user: User, Json(f): Json<NewFile>) -> Result<Json<Value>> {
    check_id(&f.id)?;
    if f.size < 0 {
        return Err(Error::bad("Invalid file"));
    }
    let a = app.clone();
    app.run(move |db| {
        db.execute(
            "INSERT INTO file (id, user_id, name, mime, size) VALUES (?, ?, '', '', ?) ON CONFLICT DO NOTHING",
            params![f.id, user.id, f.size],
        )?;
        owned(db, &f.id, user.id)?;
        if f.size == 0 {
            std::fs::File::create(a.file(&f.id))?;
        }
        Ok(Json(json!({ "received": a.received(&f.id) })))
    })
    .await
}

fn owned(db: &rusqlite::Connection, id: &str, user: i64) -> Result<u64> {
    db.query_row("SELECT size FROM file WHERE id = ? AND user_id = ?", params![id, user], |r| r.get::<_, i64>(0))
        .optional()?
        .map(|s| s as u64)
        .ok_or_else(Error::not_found)
}

#[derive(Deserialize)]
pub struct Offset {
    offset: u64,
}

pub async fn upload(
    State(app): State<Arc<App>>,
    user: User,
    Path(id): Path<String>,
    Query(Offset { offset }): Query<Offset>,
    body: Body,
) -> Result<Json<Value>> {
    check_id(&id)?;
    let i = id.clone();
    let size = app.run(move |db| owned(db, &i, user.id)).await?;
    let received = app.received(&id);
    if offset > received || offset >= size {
        return Ok(Json(json!({ "received": received }))); // the client carries on from here
    }
    // Writes at an explicit position instead of appending: if a dropped connection is still being
    // read while the client already resumed, both write the same bytes to the same place.
    let mut file = tokio::fs::OpenOptions::new().create(true).truncate(false).write(true).open(app.file(&id)).await?;
    file.set_max_buf_size(64 * 1024);
    file.seek(std::io::SeekFrom::Start(offset)).await?;
    let mut at = offset;
    let mut body = body.into_data_stream();
    while let Some(chunk) = body.next().await {
        let Ok(chunk) = chunk else { break }; // connection lost: keep what arrived
        at += chunk.len() as u64;
        if at > size {
            return Err(Error::bad("More data than announced"));
        }
        file.write_all(&chunk).await?;
    }
    file.flush().await?;
    if at == size {
        file.sync_data().await?;
    }
    Ok(Json(json!({ "received": app.received(&id) })))
}

pub async fn put_thumb(
    State(app): State<Arc<App>>,
    user: User,
    Path(id): Path<String>,
    body: Bytes,
) -> Result<StatusCode> {
    check_id(&id)?;
    if body.is_empty() || body.len() > MAX_THUMB {
        return Err(Error::bad("Invalid thumbnail"));
    }
    let a = app.clone();
    app.run(move |db| {
        owned(db, &id, user.id)?;
        std::fs::write(a.thumb(&id), &body)?;
        db.execute("UPDATE file SET has_thumb = 1 WHERE id = ?", [id])?;
        Ok(StatusCode::NO_CONTENT)
    })
    .await
}

pub async fn get_thumb(State(app): State<Arc<App>>, user: MediaUser, Path(id): Path<String>, req: Request) -> Result<Response> {
    let path = app.thumb(&id);
    serve(app, user, id, path, req).await
}

pub async fn get_file(State(app): State<Arc<App>>, user: MediaUser, Path(id): Path<String>, req: Request) -> Result<Response> {
    let path = app.file(&id);
    serve(app, user, id, path, req).await
}

async fn serve(app: Arc<App>, MediaUser(user): MediaUser, id: String, path: PathBuf, req: Request) -> Result<Response> {
    check_id(&id)?;
    app.run(move |db| owned(db, &id, user)).await?;
    send(path, req, "private, max-age=31536000, immutable").await
}

/// Always encrypted, only the devices and public links know what is inside.
async fn send(path: PathBuf, req: Request, cache: &'static str) -> Result<Response> {
    let mut res = ServeFile::new(path)
        .oneshot(req)
        .await
        .map_err(|e| Error::internal(e.to_string()))?
        .into_response();
    if res.status() == StatusCode::NOT_FOUND {
        return Err(Error::not_found());
    }
    let h = res.headers_mut();
    h.insert(header::CONTENT_TYPE, HeaderValue::from_static("application/octet-stream"));
    h.insert(header::X_CONTENT_TYPE_OPTIONS, HeaderValue::from_static("nosniff"));
    h.insert(header::CACHE_CONTROL, HeaderValue::from_static(cache));
    Ok(res)
}

#[derive(Deserialize)]
pub struct NewShare {
    /// What the file is, encrypted with the file's own key.
    data: String,
}

/// Makes a public link. A file has at most one, so asking again returns the same.
pub async fn share(State(app): State<Arc<App>>, user: User, Path(id): Path<String>, Json(s): Json<NewShare>) -> Result<Json<Value>> {
    if s.data.is_empty() || s.data.len() > MAX_SHARE {
        return Err(Error::bad("Invalid link"));
    }
    app.run(move |db| {
        owned(db, &id, user.id)?;
        // Only files in a note. Others may be incomplete.
        db.execute(
            "INSERT INTO share SELECT ?, file_id, ?, ? FROM message_file WHERE file_id = ? ON CONFLICT DO NOTHING",
            params![random_hex::<16>(), s.data, now(), id],
        )?;
        db.query_row("SELECT token FROM share WHERE file_id = ?", [id], |r| r.get::<_, String>(0))
            .optional()?
            .map(|token| Json(json!({ "token": token })))
            .ok_or_else(Error::not_found)
    })
    .await
}

pub async fn unshare(State(app): State<Arc<App>>, user: User, Path(id): Path<String>) -> Result<StatusCode> {
    app.run(move |db| {
        owned(db, &id, user.id)?;
        db.execute("DELETE FROM share WHERE file_id = ?", [id])?;
        Ok(StatusCode::NO_CONTENT)
    })
    .await
}

/// The account's public links, newest first. The ones to notes have no file.
pub async fn shares(State(app): State<Arc<App>>, user: User) -> Result<Json<Vec<Value>>> {
    app.run(move |db| {
        let mut q = db.prepare(
            "SELECT s.token, s.file_id, m.id, s.created_at, NULL, NULL FROM share s JOIN message_file f ON f.file_id = s.file_id
             JOIN message m ON m.n = f.message_n WHERE m.user_id = ?1
             UNION ALL SELECT s.token, '', m.id, s.created_at, NULL, NULL FROM note_share s JOIN message m ON m.n = s.message_n
             WHERE m.user_id = ?1 AND coalesce(s.until > ?2, 1)
             UNION ALL SELECT read_token, '', m.id, read_at, 'read', NULL FROM list_share JOIN message m ON n = message_n
             WHERE m.user_id = ?1 AND read_token IS NOT NULL
             UNION ALL SELECT write_token, '', m.id, write_at, 'write', NULL FROM list_share JOIN message m ON n = message_n
             WHERE m.user_id = ?1 AND write_token IS NOT NULL
             UNION ALL SELECT read_token, '', m.id, read_at, NULL, 'read' FROM poll JOIN message m ON n = message_n
             WHERE m.user_id = ?1 AND read_token IS NOT NULL
             UNION ALL SELECT write_token, '', m.id, write_at, NULL, 'write' FROM poll JOIN message m ON n = message_n
             WHERE m.user_id = ?1 AND write_token IS NOT NULL ORDER BY 4 DESC",
        )?;
        let rows = q.query_map(params![user.id, now()], |r| {
            Ok(json!({ "token": r.get::<_, String>(0)?, "file_id": r.get::<_, String>(1)?,
                "message_id": r.get::<_, String>(2)?, "created_at": r.get::<_, i64>(3)?, "list": r.get::<_, Option<String>>(4)?,
                "poll": r.get::<_, Option<String>>(5)? }))
        })?;
        Ok(Json(rows.collect::<rusqlite::Result<_>>()?))
    })
    .await
}

/// Public. The token can't be guessed, and without the key from the link the answer is useless.
pub async fn shared(State(app): State<Arc<App>>, Path(token): Path<String>, Query(visitor): Query<polls::Visitor>) -> Result<Response> {
    let body: Value = app
        .run(move |db| {
            if let Some((_, copy)) = lists::behind(db, &token)? {
                return Ok(copy);
            }
            if let Some(poll) = polls::behind(db, &token, visitor)? {
                return Ok(poll);
            }
            db.query_row(
                "SELECT data FROM share WHERE token = ?1
                 UNION ALL SELECT data FROM note_share WHERE token = ?1 AND coalesce(until > ?2, 1)",
                params![token, now()],
                |r| Ok(json!({ "data": r.get::<_, String>(0)? })),
            )
            .optional()?
            .ok_or_else(Error::not_found)
        })
        .await?;
    Ok(([(header::CACHE_CONTROL, "no-store")], Json(body)).into_response())
}

/// Public. Never cached on the way, a revoked link has to stop working at once.
pub async fn shared_file(State(app): State<Arc<App>>, Path(token): Path<String>, req: Request) -> Result<Response> {
    let id: String = app
        .run(move |db| {
            db.query_row("SELECT file_id FROM share WHERE token = ?", [token], |r| r.get(0)).optional()?.ok_or_else(Error::not_found)
        })
        .await?;
    send(app.file(&id), req, "no-store").await
}
