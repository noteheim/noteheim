use crate::{
    auth::{Auth, MediaAuth},
    db::Op,
    App, Error, Result,
};
use axum::{
    body::{Body, Bytes},
    extract::{Path, Query, Request, State},
    http::{header, HeaderValue, StatusCode},
    response::{IntoResponse, Response},
    Json,
};
use futures_util::StreamExt;
use rusqlite::{params, Connection, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    path::{self, PathBuf},
    sync::Arc,
    time::{Duration, SystemTime},
};
use tokio::io::{AsyncSeekExt, AsyncWriteExt};
use tower::ServiceExt;
use tower_http::services::ServeFile;

const ABANDONED: Duration = Duration::from_secs(24 * 3600);
const MAX_THUMB: usize = 512 * 1024;

/// Ids become file names, so only a canonical UUID is accepted.
pub fn check_id(id: &str) -> Result<()> {
    let ok = id.len() == 36
        && id.bytes().enumerate().all(|(i, b)| match i {
            8 | 13 | 18 | 23 => b == b'-',
            _ => matches!(b, b'0'..=b'9' | b'a'..=b'f'),
        });
    ok.then_some(()).ok_or_else(|| Error::bad("Invalid id"))
}

/// Of the server's folder.
pub fn unlink(dir: &path::Path, id: &str) {
    let _ = std::fs::remove_file(file(dir, id));
    let _ = std::fs::remove_file(thumb(dir, id));
}

fn file(dir: &path::Path, id: &str) -> PathBuf {
    dir.join("files").join(id)
}

fn thumb(dir: &path::Path, id: &str) -> PathBuf {
    file(dir, &format!("{id}.thumb"))
}

/// The ids of files that a query with one number returns.
pub fn ids(db: &Connection, sql: &str, n: i64) -> Result<Vec<String>> {
    Ok(db.prepare_cached(sql)?.query_map([n], |r| r.get(0))?.collect::<rusqlite::Result<_>>()?)
}

impl App {
    /// The length on disk is the only record of upload progress, so it is right even after a crash.
    pub fn received(&self, id: &str) -> u64 {
        std::fs::metadata(file(&self.dir, id)).map_or(0, |m| m.len())
    }

    /// Deletes uploads that never became part of a note.
    pub async fn collect_abandoned(self: &Arc<Self>) -> Result<()> {
        let app = self.clone();
        self.run(move |db| {
            let waiting: Vec<String> = db.prepare("SELECT id FROM file WHERE message_n IS NULL")?.query_map([], |r| r.get(0))?.collect::<rusqlite::Result<_>>()?;
            for id in waiting {
                let changed = std::fs::metadata(file(&app.dir, &id)).and_then(|m| m.modified());
                if changed.map_or(true, |t| SystemTime::now().duration_since(t).is_ok_and(|age| age > ABANDONED)) {
                    db.execute("DELETE FROM file WHERE id = ?", [&id])?;
                    unlink(&app.dir, &id);
                }
            }
            Ok(())
        })
        .await
    }

    /// Deletes what a crash has left between the database and the disk. Only needed after a start.
    pub async fn collect_strays(self: &Arc<Self>) -> Result<()> {
        let mut names = std::fs::read_dir(self.dir.join("files"))?.flatten().map(|e| e.file_name()).peekable();
        // Nobody can read or write meanwhile, so an account with 100,000 files is not checked at once.
        while names.peek().is_some() {
            let (app, some) = (self.clone(), names.by_ref().take(200).collect::<Vec<_>>());
            self.run(move |db| {
                let mut known = db.prepare_cached("SELECT 1 FROM file WHERE id = ?")?;
                for name in some {
                    let name = name.to_string_lossy();
                    let id = name.trim_end_matches(".thumb");
                    if !known.exists([id])? {
                        unlink(&app.dir, id);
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
fn announce(op: &Op, id: &str, size: i64) -> Result<u64> {
    check_id(id)?;
    if size < 0 {
        return Err(Error::bad("Invalid file"));
    }
    let new = op.db.prepare_cached("INSERT INTO file (id, user_id, size) VALUES (?, ?, ?) ON CONFLICT DO NOTHING")?.execute(params![id, op.user.id, size])?;
    owned(op, id)?;
    if new == 1 {
        std::fs::File::create(file(&op.app.dir, id))?; // its time says how old an unfinished upload is
    }
    Ok(op.app.received(id))
}

pub async fn create(State(app): State<Arc<App>>, auth: Auth, Json(f): Json<NewFile>) -> Result<Json<Value>> {
    let received = app.signed_in(auth, move |op| announce(op, &f.id, f.size)).await?;
    Ok(Json(json!({ "received": received })))
}

fn owned(op: &Op, id: &str) -> Result<u64> {
    op.db
        .prepare_cached("SELECT size FROM file WHERE id = ? AND user_id = ?")?
        .query_row(params![id, op.user.id], |r| r.get::<_, i64>(0))
        .optional()?
        .map(|s| s as u64)
        .ok_or_else(Error::not_found)
}

#[derive(Deserialize)]
pub struct Part {
    offset: u64,
    /// Of the whole file, so that a small one doesn't have to be announced before.
    size: Option<i64>,
}

pub async fn upload(State(app): State<Arc<App>>, auth: Auth, Path(id): Path<String>, Query(p): Query<Part>, body: Body) -> Result<Json<Value>> {
    check_id(&id)?;
    let (i, offset) = (id.clone(), p.offset);
    let (size, received) = app
        .signed_in(auth, move |op| {
            if let (0, Some(size)) = (offset, p.size) {
                announce(op, &i, size)?;
            }
            Ok((owned(op, &i)?, op.app.received(&i)))
        })
        .await?;
    if offset > received || offset >= size {
        return Ok(Json(json!({ "received": received }))); // the client carries on from here
    }
    // Writes at an explicit position instead of appending: if a dropped connection is still being
    // read while the client already resumed, both write the same bytes to the same place.
    let mut to = tokio::fs::OpenOptions::new().create(true).truncate(false).write(true).open(file(&app.dir, &id)).await?;
    to.set_max_buf_size(64 * 1024);
    to.seek(std::io::SeekFrom::Start(offset)).await?;
    let mut at = offset;
    let mut body = body.into_data_stream();
    while let Some(chunk) = body.next().await {
        let Ok(chunk) = chunk else { break }; // connection lost: keep what arrived
        at += chunk.len() as u64;
        if at > size {
            return Err(Error::bad("More data than announced"));
        }
        to.write_all(&chunk).await?;
    }
    to.flush().await?;
    if at == size {
        to.sync_data().await?;
    }
    Ok(Json(json!({ "received": app.received(&id) })))
}

pub async fn put_thumb(State(app): State<Arc<App>>, auth: Auth, Path(id): Path<String>, body: Bytes) -> Result<StatusCode> {
    check_id(&id)?;
    if body.is_empty() || body.len() > MAX_THUMB {
        return Err(Error::bad("Invalid thumbnail"));
    }
    app.signed_in(auth, move |op| {
        owned(op, &id)?;
        std::fs::write(thumb(&op.app.dir, &id), &body)?;
        Ok(StatusCode::NO_CONTENT)
    })
    .await
}

pub async fn get_thumb(State(app): State<Arc<App>>, auth: MediaAuth, Path(id): Path<String>, req: Request) -> Result<Response> {
    let path = thumb(&app.dir, &id);
    serve(app, auth, id, path, req).await
}

pub async fn get_file(State(app): State<Arc<App>>, auth: MediaAuth, Path(id): Path<String>, req: Request) -> Result<Response> {
    let path = file(&app.dir, &id);
    serve(app, auth, id, path, req).await
}

async fn serve(app: Arc<App>, MediaAuth(auth): MediaAuth, id: String, path: PathBuf, req: Request) -> Result<Response> {
    app.signed_in(auth, move |op| owned(op, &id)).await?;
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

/// Public. Never cached on the way, a revoked link has to stop working at once.
pub async fn shared(State(app): State<Arc<App>>, Path(token): Path<String>, req: Request) -> Result<Response> {
    let id = app.with_link(token, |_, link| if link.kind == "file" { Ok(link.target) } else { Err(Error::not_found()) }).await?;
    send(file(&app.dir, &id), req, "no-store").await
}
