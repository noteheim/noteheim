//! Polls with two public links: one to vote and one that only shows the results. Every vote is a row of its own, because
//! in one encrypted copy anybody with the link could rewrite the others. The server can't read them, but it decides who
//! may write them and who gets them: one for each browser, and the results after voting. The apps count them.

use crate::{
    auth::{random_hex, User},
    db::now,
    lists, App, Error, Result,
};
use axum::{
    body::Body,
    extract::{Path, Query, State},
    http::{header, StatusCode},
    response::{IntoResponse, Response},
    Json,
};
use rusqlite::{params, Connection, OptionalExtension, Params};
use serde::{de::DeserializeOwned, Deserialize};
use serde_json::{json, Value};
use std::{collections::HashMap, convert::Infallible, sync::Arc, time::Duration};
use tokio::time::{sleep, timeout_at, Instant};

/// When it's made, and with those that voters have added.
const NEW_OPTIONS: usize = 12;
const OPTIONS: i64 = 30;
/// All encrypted. MAX_BALLOT is also for an option and a name.
const MAX_QUESTION: usize = 4096;
const MAX_BALLOT: usize = 1024;
/// All of them are loaded at once, which is about 2.5 MB.
const VOTES: i64 = 10_000;
/// Like for checklists.
const VISIT: Duration = Duration::from_secs(300);
const HEARTBEAT: Duration = Duration::from_secs(15);

fn forbidden(m: &str) -> Error {
    Error(StatusCode::FORBIDDEN, m.into())
}

fn fits(data: &str, max: usize) -> bool {
    !data.is_empty() && data.len() <= max
}

struct Poll {
    n: i64,
    data: String,
    answer: Option<String>,
    names: String,
    adding: bool,
    revote: bool,
    until: Option<i64>,
    version: i64,
    removed: i64,
    next: i64,
    read: Option<String>,
    write: Option<String>,
    votes: i64,
}

fn find(db: &Connection, condition: &str, params: impl Params) -> Result<Option<Poll>> {
    let sql = format!(
        "SELECT message_n, p.data, answer, names, adding, revote, until, version, removed, next, read_token, write_token,
           (SELECT count(*) FROM ballot b WHERE b.message_n = p.message_n) FROM poll p JOIN message m ON n = message_n WHERE {condition}"
    );
    Ok(db
        .prepare_cached(&sql)?
        .query_row(params, |r| {
            Ok(Poll {
                n: r.get(0)?,
                data: r.get(1)?,
                answer: r.get(2)?,
                names: r.get(3)?,
                adding: r.get(4)?,
                revote: r.get(5)?,
                until: r.get(6)?,
                version: r.get(7)?,
                removed: r.get(8)?,
                next: r.get(9)?,
                read: r.get(10)?,
                write: r.get(11)?,
                votes: r.get(12)?,
            })
        })
        .optional()?)
}

impl Poll {
    fn over(&self) -> bool {
        self.until.is_some_and(|t| t <= now())
    }

    /// With the votes that have changed after the version `since`.
    fn view(&self, db: &Connection, results: bool, names: bool, since: i64) -> Result<Value> {
        let options = db
            .prepare_cached("SELECT id, data FROM poll_option WHERE message_n = ? ORDER BY id")?
            .query_map([self.n], |r| Ok(json!({ "id": r.get::<_, i64>(0)?, "data": r.get::<_, String>(1)? })))?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        let mut ballots = vec![];
        if results {
            ballots = db
                .prepare_cached("SELECT id, data, name FROM ballot WHERE message_n = ? AND version > ? ORDER BY id")?
                .query_map([self.n, since], |r| {
                    let mut b = json!({ "id": r.get::<_, i64>(0)?, "data": r.get::<_, String>(1)? });
                    if names {
                        b["name"] = r.get::<_, Option<String>>(2)?.into();
                    }
                    Ok(b)
                })?
                .collect::<rusqlite::Result<Vec<_>>>()?;
        }
        Ok(json!({
            "data": self.data, "names": self.names, "adding": self.adding, "revote": self.revote, "until": self.until,
            "over": self.over(), "version": self.version, "removed": self.removed, "votes": self.votes, "options": options,
            "results": results, "answer": if results { self.answer.as_deref() } else { None }, "since": since, "ballots": ballots,
        }))
    }
}

/// Who asks.
#[derive(Clone)]
enum Who {
    /// A device of the account and the id of the note.
    Own(i64, String),
    /// Somebody with a link. The voter is empty if they haven't voted.
    Link { token: String, voter: String },
}

impl Who {
    fn poll(&self, db: &Connection) -> Result<Option<Poll>> {
        match self {
            Who::Own(user, id) => find(db, "m.id = ? AND m.user_id = ? AND deleted_at IS NULL", params![id, user]),
            Who::Link { token, .. } => find(db, "read_token = ?1 OR write_token = ?1", [token]),
        }
    }
    fn voter(&self) -> &str {
        match self {
            Who::Own(..) => "",
            Who::Link { voter, .. } => voter,
        }
    }
    fn looks(&self, p: &Poll) -> bool {
        matches!(self, Who::Link { token, .. } if p.write.as_ref() != Some(token))
    }
    /// Data and name of their vote.
    fn mine(&self, db: &Connection, p: &Poll) -> Result<Option<(String, Option<String>)>> {
        if self.looks(p) || matches!(self, Who::Link { voter, .. } if voter.is_empty()) {
            return Ok(None);
        }
        Ok(db
            .query_row("SELECT data, name FROM ballot WHERE message_n = ? AND voter = ?", params![p.n, self.voter()], |r| {
                Ok((r.get(0)?, r.get(1)?))
            })
            .optional()?)
    }
    fn results(&self, db: &Connection, p: &Poll) -> Result<bool> {
        Ok(matches!(self, Who::Own(..)) || self.looks(p) || p.over() || self.mine(db, p)?.is_some())
    }

    /// Everything they may see. The version `since` is what they know already.
    fn sees(&self, db: &Connection, since: i64) -> Result<Option<Value>> {
        let Some(p) = self.poll(db)? else { return Ok(None) };
        let results = self.results(db, &p)?;
        let since = if results && since >= p.removed && since <= p.version { since } else { 0 };
        let own = matches!(self, Who::Own(..));
        let mut v = p.view(db, results, own || p.names == "all", since)?;
        v["mine"] = self.mine(db, &p)?.map(|(data, name)| json!({ "data": data, "name": name })).into();
        if own {
            v["read"] = p.read.into();
            v["write"] = p.write.into();
        } else {
            v["write"] = (!self.looks(&p)).into();
        }
        Ok(Some(v))
    }

    /// The poll, if they can vote in it.
    fn votable(&self, db: &Connection) -> Result<Poll> {
        let p = self.poll(db)?.ok_or_else(Error::not_found)?;
        if self.looks(&p) {
            return Err(forbidden("This link is only for looking"));
        }
        if matches!(self, Who::Link { voter, .. } if voter.is_empty()) {
            return Err(Error::bad("Invalid vote"));
        }
        if p.over() {
            return Err(forbidden("This poll is over."));
        }
        Ok(p)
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
    fn who(self, token: String) -> Who {
        let valid = self.voter.len() == 32 && self.voter.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'));
        Who::Link { token, voter: if valid { self.voter } else { String::new() } }
    }
}

#[derive(Deserialize)]
pub struct Known {
    #[serde(default)]
    since: i64,
}

/// The answer is always how it is now. 409 if it wasn't what the device has seen.
type Done = (bool, Value);
async fn change(app: &Arc<App>, f: impl FnOnce(&Connection) -> Result<Done> + Send + 'static) -> Result<Response> {
    let (done, poll) = app
        .run(move |db| {
            let tx = db.transaction()?;
            let done = f(&tx)?;
            tx.commit()?;
            Ok(done)
        })
        .await?;
    app.changed.send_replace(());
    let status = if done { StatusCode::OK } else { StatusCode::CONFLICT };
    Ok((status, [(header::CACHE_CONTROL, "no-store")], Json(json!({ "poll": poll }))).into_response())
}

fn now_sees(db: &Connection, who: &Who, since: i64) -> Result<Value> {
    who.sees(db, since)?.ok_or_else(Error::not_found)
}

/// Null if it hasn't been needed yet.
pub async fn get(State(app): State<Arc<App>>, user: User, Path(id): Path<String>, Query(k): Query<Known>) -> Result<Json<Value>> {
    app.run(move |db| {
        let there: bool = db.query_row(
            "SELECT EXISTS(SELECT 1 FROM message WHERE id = ? AND user_id = ? AND deleted_at IS NULL)",
            params![id, user.id],
            |r| r.get(0),
        )?;
        if !there {
            return Err(Error::not_found());
        }
        Ok(Json(json!({ "poll": Who::Own(user.id, id).sees(db, k.since)? })))
    })
    .await
}

#[derive(Deserialize)]
pub struct NewPoll {
    data: String,
    answer: Option<String>,
    names: String,
    #[serde(default)]
    adding: bool,
    #[serde(default)]
    revote: bool,
    until: Option<i64>,
    options: Vec<String>,
}

/// The app does this when it's needed the first time. After that nothing about it changes except options.
pub async fn start(State(app): State<Arc<App>>, user: User, Path(id): Path<String>, Json(p): Json<NewPoll>) -> Result<Response> {
    if !fits(&p.data, MAX_QUESTION)
        || !["all", "owner", "none"].contains(&p.names.as_str())
        || p.answer.as_ref().is_some_and(|a| !fits(a, MAX_BALLOT))
        || !(1..=NEW_OPTIONS).contains(&p.options.len())
        || !p.options.iter().all(|o| fits(o, MAX_BALLOT))
    {
        return Err(Error::bad("Invalid poll"));
    }
    change(&app, move |db| {
        let n: Option<i64> = db
            .query_row(
                "INSERT INTO poll (message_n, data, answer, names, adding, revote, until, next)
                 SELECT n, ?, ?, ?, ?, ?, ?, ? FROM message WHERE id = ? AND user_id = ? AND deleted_at IS NULL
                 ON CONFLICT DO NOTHING RETURNING message_n",
                params![p.data, p.answer, p.names, p.adding, p.revote, p.until, p.options.len() as i64, id, user.id],
                |r| r.get(0),
            )
            .optional()?;
        if let Some(n) = n {
            for (i, data) in p.options.iter().enumerate() {
                db.execute("INSERT INTO poll_option VALUES (?, ?, ?)", params![n, i as i64, data])?;
            }
        }
        Ok((true, now_sees(db, &Who::Own(user.id, id), 0)?))
    })
    .await
}

#[derive(Deserialize)]
pub struct Vote {
    data: String,
    name: Option<String>,
    /// As the voter has seen it. If an option was deleted meanwhile, the vote may be for that one.
    removed: i64,
    #[serde(default)]
    since: i64,
}

async fn cast(app: Arc<App>, who: Who, v: Vote) -> Result<Response> {
    change(&app, move |db| {
        let p = who.votable(db)?;
        let named = v.name.as_ref().is_some_and(|n| fits(n, MAX_BALLOT));
        if !fits(&v.data, MAX_BALLOT) || if p.names == "none" { v.name.is_some() } else { !named } {
            return Err(Error::bad("Invalid vote"));
        }
        let before = who.mine(db, &p)?.is_some();
        if before && !p.revote {
            return Err(forbidden("You have already voted."));
        }
        if !before && p.votes >= VOTES {
            return Err(forbidden("This poll has too many votes already."));
        }
        if v.removed != p.removed {
            return Ok((false, now_sees(db, &who, v.since)?));
        }
        db.execute(
            "INSERT INTO ballot (message_n, voter, version, data, name) VALUES (?, ?, ?, ?, ?)
             ON CONFLICT (message_n, voter) DO UPDATE SET version = excluded.version, data = excluded.data, name = excluded.name",
            params![p.n, who.voter(), p.version + 1, v.data, v.name],
        )?;
        db.execute("UPDATE poll SET version = version + 1 WHERE message_n = ?", [p.n])?;
        Ok((true, now_sees(db, &who, v.since)?))
    })
    .await
}

#[derive(Deserialize)]
pub struct NewOption {
    data: String,
    #[serde(default)]
    since: i64,
}

async fn add(app: Arc<App>, who: Who, o: NewOption) -> Result<Response> {
    change(&app, move |db| {
        let p = who.votable(db)?;
        if !p.adding {
            return Err(forbidden("Nobody can add options to this poll."));
        }
        if !fits(&o.data, MAX_BALLOT) {
            return Err(Error::bad("Invalid option"));
        }
        if count_options(db, p.n)? >= OPTIONS {
            return Err(forbidden(&format!("A poll can have at most {OPTIONS} options.")));
        }
        db.execute("INSERT INTO poll_option VALUES (?, ?, ?)", params![p.n, p.next, o.data])?;
        db.execute("UPDATE poll SET version = version + 1, next = next + 1 WHERE message_n = ?", [p.n])?;
        Ok((true, now_sees(db, &who, o.since)?))
    })
    .await
}

fn count_options(db: &Connection, n: i64) -> Result<i64> {
    Ok(db.query_row("SELECT count(*) FROM poll_option WHERE message_n = ?", [n], |r| r.get(0))?)
}

pub async fn vote(State(app): State<Arc<App>>, user: User, Path(id): Path<String>, Json(v): Json<Vote>) -> Result<Response> {
    cast(app, Who::Own(user.id, id), v).await
}

pub async fn add_option(State(app): State<Arc<App>>, user: User, Path(id): Path<String>, Json(o): Json<NewOption>) -> Result<Response> {
    add(app, Who::Own(user.id, id), o).await
}

#[derive(Deserialize)]
pub struct Removal {
    version: i64,
    /// Votes that were only for this option.
    ballots: Vec<i64>,
    #[serde(default)]
    since: i64,
}

/// Only the device knows which votes were only for this option. They go too, so that these people can vote again.
/// 409 if it hasn't seen all votes.
pub async fn remove_option(
    State(app): State<Arc<App>>,
    user: User,
    Path((id, option)): Path<(String, i64)>,
    Json(r): Json<Removal>,
) -> Result<Response> {
    change(&app, move |db| {
        let who = Who::Own(user.id, id);
        let p = who.poll(db)?.ok_or_else(Error::not_found)?;
        if r.version != p.version {
            return Ok((false, now_sees(db, &who, r.since)?));
        }
        if count_options(db, p.n)? < 2 {
            return Err(Error::bad("The last option can't be deleted."));
        }
        if db.execute("DELETE FROM poll_option WHERE message_n = ? AND id = ?", [p.n, option])? == 0 {
            return Err(Error::not_found());
        }
        for ballot in &r.ballots {
            db.execute("DELETE FROM ballot WHERE id = ? AND message_n = ?", [*ballot, p.n])?;
        }
        db.execute("UPDATE poll SET version = version + 1, removed = version + 1 WHERE message_n = ?", [p.n])?;
        Ok((true, now_sees(db, &who, r.since)?))
    })
    .await
}

fn columns(kind: &str) -> Result<(&'static str, &'static str)> {
    match kind {
        "read" => Ok(("read_token", "read_at")),
        "write" => Ok(("write_token", "write_at")),
        _ => Err(Error::not_found()),
    }
}

pub async fn link(State(app): State<Arc<App>>, user: User, Path((id, kind)): Path<(String, String)>) -> Result<Response> {
    let (token, at) = columns(&kind)?;
    change(&app, move |db| {
        let who = Who::Own(user.id, id);
        let p = who.poll(db)?.ok_or_else(Error::not_found)?;
        db.execute(
            &format!("UPDATE poll SET {token} = ?, {at} = ? WHERE message_n = ? AND {token} IS NULL"),
            params![random_hex::<16>(), now(), p.n],
        )?;
        Ok((true, now_sees(db, &who, 0)?))
    })
    .await
}

/// The votes stay.
pub async fn unlink(State(app): State<Arc<App>>, user: User, Path((id, kind)): Path<(String, String)>) -> Result<Response> {
    let (token, at) = columns(&kind)?;
    change(&app, move |db| {
        let who = Who::Own(user.id, id);
        let p = who.poll(db)?.ok_or_else(Error::not_found)?;
        db.execute(&format!("UPDATE poll SET {token} = NULL, {at} = NULL WHERE message_n = ?"), [p.n])?;
        Ok((true, now_sees(db, &who, 0)?))
    })
    .await
}

fn parse<T: DeserializeOwned>(body: Value) -> Result<T> {
    serde_json::from_value(body).map_err(|_| Error::bad("Invalid request"))
}

fn is_poll(db: &Connection, token: &str) -> Result<bool> {
    Ok(db.query_row("SELECT EXISTS(SELECT 1 FROM poll WHERE read_token = ?1 OR write_token = ?1)", [token], |r| r.get(0))?)
}

/// Public. What is behind a link to a poll.
pub fn behind(db: &Connection, token: &str, visitor: Visitor) -> Result<Option<Value>> {
    let since = visitor.since;
    Ok(visitor.who(token.into()).sees(db, since)?.map(|poll| json!({ "poll": poll })))
}

/// Public. Votes, or changes a checklist. That depends on what is behind the link.
pub async fn put_shared(
    State(app): State<Arc<App>>,
    Path(token): Path<String>,
    Query(visitor): Query<Visitor>,
    Json(body): Json<Value>,
) -> Result<Response> {
    let link = token.clone();
    if app.run(move |db| is_poll(db, &link)).await? {
        return cast(app, visitor.who(token), parse(body)?).await;
    }
    lists::change(app, token, parse(body)?).await
}

/// Public. Adds an option.
pub async fn post_shared(
    State(app): State<Arc<App>>,
    Path(token): Path<String>,
    Query(visitor): Query<Visitor>,
    Json(o): Json<NewOption>,
) -> Result<Response> {
    add(app, visitor.who(token), o).await
}

/// Public. The poll after every change, only with the votes that are new. The first time without any, whoever has the
/// page open from before asks for what is missing.
pub async fn follow(app: &Arc<App>, token: &str, visitor: Visitor) -> Result<Option<Response>> {
    let link = token.to_string();
    if !app.run(move |db| is_poll(db, &link)).await? {
        return Ok(None);
    }
    let who = visitor.who(token.into());
    let (app, mut changed) = (app.clone(), app.changed.subscribe());
    let stream = async_stream::stream! {
        let end = Instant::now() + VISIT;
        let mut last = None;
        yield Ok::<_, Infallible>("retry: 2000\n\n".to_string());
        loop {
            changed.borrow_and_update();
            let who = who.clone();
            let next = app.run(move |db| {
                let Some(p) = who.poll(db)? else { return Ok(None) };
                let view = match last {
                    Some(v) if v == p.version => None,
                    _ => Some(p.view(db, who.results(db, &p)?, p.names == "all", last.unwrap_or(p.version))?),
                };
                Ok(Some((p.version, view)))
            });
            match next.await {
                Err(_) => return,
                Ok(None) => {
                    yield Ok("data: {\"over\":true}\n\n".to_string());
                    return;
                }
                Ok(Some((version, view))) => {
                    last = Some(version);
                    yield Ok(view.map_or(":\n\n".to_string(), |v| format!("data: {}\n\n", json!({ "poll": v }))));
                }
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
    Ok(Some((headers, Body::from_stream(stream)).into_response()))
}

/// The versions of an account's polls that a device was told about.
pub type Seen = HashMap<String, i64>;

/// For the devices of an account: its polls that have changed, with the votes that are new. The first time none, they ask
/// for those they show.
// ponytail: reads all polls of the server, which are few and short without the votes. An index by account if that changes.
pub fn news(db: &Connection, user: i64, seen: Option<Seen>) -> Result<(Vec<Value>, Seen)> {
    // CROSS makes SQLite start with the few polls. Otherwise it goes through all notes of the user.
    let versions = db
        .prepare_cached("SELECT m.id, version FROM poll CROSS JOIN message m ON n = message_n WHERE m.user_id = ?")?
        .query_map([user], |r| Ok((r.get(0)?, r.get(1)?)))?
        .collect::<rusqlite::Result<Seen>>()?;
    let mut news = vec![];
    for (id, version) in seen.iter().flat_map(|_| &versions) {
        let since = seen.as_ref().and_then(|s| s.get(id)).copied().unwrap_or(0);
        if since == *version {
            continue;
        }
        if let Some(p) = Who::Own(user, id.clone()).poll(db)? {
            let mut view = p.view(db, true, true, since)?;
            view["id"] = id.clone().into();
            news.push(view);
        }
    }
    Ok((news, versions))
}
