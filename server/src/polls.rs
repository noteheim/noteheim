//! Polls with two public links: one to vote and one that only shows the results. Every vote is a row of its own, because
//! in one encrypted copy anybody with the link could rewrite the others. The server can't read them, but it decides who
//! may write them and who gets them: one for each browser, and the results after voting. The apps count them.

use crate::{
    auth::Auth,
    db::{now, Op},
    links,
    socket::{self, Event},
    App, Error, Result,
};
use axum::{
    extract::{Path, Query, State},
    http::{header, StatusCode},
    response::{IntoResponse, Response},
    Json,
};
use rusqlite::{params, Connection, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use std::sync::Arc;

/// When it's made, and with those that voters have added.
const NEW_OPTIONS: usize = 12;
const OPTIONS: i64 = 30;
/// All encrypted. MAX_BALLOT is also for an option and a name.
const MAX_QUESTION: usize = 4096;
const MAX_BALLOT: usize = 1024;
/// All of them are loaded at once, which is about 2.5 MB.
const VOTES: i64 = 10_000;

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
    votes: i64,
}

fn find(db: &Connection, user: i64, note: &str) -> Result<Option<Poll>> {
    Ok(db
        .prepare_cached(
            "SELECT message_n, p.data, answer, names, adding, revote, until, version, removed, next,
               (SELECT count(*) FROM ballot b WHERE b.message_n = p.message_n)
             FROM message m JOIN poll p ON n = message_n WHERE m.id = ? AND user_id = ?",
        )?
        .query_row(params![note, user], |r| {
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
                votes: r.get(10)?,
            })
        })
        .optional()?)
}

pub fn exists(op: &Op, note: &str) -> Result<bool> {
    Ok(find(&op.db, op.user.id, note)?.is_some())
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
pub struct Who {
    pub note: String,
    /// A device of the account.
    pub own: bool,
    pub write: bool,
    /// Empty if they haven't voted, and for the account.
    pub voter: String,
}

impl Who {
    fn own(note: String) -> Self {
        Self { note, own: true, write: true, voter: String::new() }
    }

    fn poll(&self, op: &Op) -> Result<Poll> {
        find(&op.db, op.user.id, &self.note)?.ok_or_else(Error::not_found)
    }

    /// Data and name of their vote.
    fn mine(&self, op: &Op, p: &Poll) -> Result<Option<(String, Option<String>)>> {
        if !self.write || !self.own && self.voter.is_empty() {
            return Ok(None);
        }
        Ok(op
            .db
            .query_row("SELECT data, name FROM ballot WHERE message_n = ? AND voter = ?", params![p.n, self.voter], |r| Ok((r.get(0)?, r.get(1)?)))
            .optional()?)
    }

    /// Everything they may see. The version `since` is what they know already.
    pub fn sees(&self, op: &Op, since: i64) -> Result<Value> {
        let p = self.poll(op)?;
        let mine = self.mine(op, &p)?;
        let results = self.own || !self.write || p.over() || mine.is_some();
        let since = if results && since >= p.removed && since <= p.version { since } else { 0 };
        let mut v = p.view(&op.db, results, self.own || p.names == "all", since)?;
        v["mine"] = mine.map(|(data, name)| json!({ "data": data, "name": name })).into();
        if self.own {
            (v["read"], v["write"]) = (Value::Null, Value::Null);
            for (kind, token) in links::tokens(op, &self.note)? {
                v[kind] = token.into();
            }
        } else {
            v["write"] = self.write.into();
        }
        Ok(v)
    }

    /// What a visitor gets first, and whether they see the results from now on. It has no votes in it, whoever has the page
    /// open from before asks for what is missing.
    pub fn arrives(&self, op: &Op) -> Result<(Option<Value>, bool)> {
        let p = self.poll(op)?;
        let results = !self.write || self.mine(op, &p)?.is_some();
        let view = p.view(&op.db, results || p.over(), p.names == "all", p.version)?;
        Ok((Some(json!({ "poll": view })), results))
    }

    /// The poll, if they can vote in it.
    fn votable(&self, op: &Op) -> Result<Poll> {
        let p = self.poll(op)?;
        if !self.write {
            return Err(forbidden("This link is only for looking"));
        }
        if !self.own && self.voter.is_empty() {
            return Err(Error::bad("Invalid vote"));
        }
        if p.over() {
            return Err(forbidden("This poll is over."));
        }
        Ok(p)
    }

    /// The answer is always how it is now. 409 if it wasn't what the device has seen.
    fn answer(&self, op: &Op, done: bool, since: i64) -> Result<Response> {
        let status = if done { StatusCode::OK } else { StatusCode::CONFLICT };
        Ok((status, [(header::CACHE_CONTROL, "no-store")], Json(json!({ "poll": self.sees(op, since)? }))).into_response())
    }

    /// Something has changed. The devices and everybody who looks get it, but only the votes that are new. Whoever has missed
    /// the change before asks for all of them.
    fn changed(&self, op: &Op, since: i64) {
        let (user, note) = (op.user.id, self.note.clone());
        op.after(move |app, db| {
            let _ = tell(app, db, user, &note, since); // whoever doesn't hear about it gets it next time
        });
    }
}

fn tell(app: &App, db: &Connection, user: i64, note: &str, since: i64) -> Result<()> {
    let (devices, visitors) = (app.hub.anybody(user, ""), app.hub.anybody(user, note));
    if !devices && !visitors {
        return Ok(());
    }
    let p = find(db, user, note)?.ok_or_else(Error::not_found)?;
    if devices {
        let mut view = p.view(db, true, true, since)?;
        view["id"] = note.into();
        app.hub.tell(user, "", &socket::text(&json!({ "polls": [view] })));
    }
    if visitors {
        let view = |results: bool| Ok::<_, Error>(socket::text(&json!({ "poll": p.view(db, results, p.names == "all", since)? })));
        let (voted, others) = (view(true)?, view(p.over())?);
        app.hub.each(user, note, |v| Some(Event::Text(if v.results { &voted } else { &others }.clone())));
    }
    Ok(())
}

#[derive(Deserialize)]
pub struct Known {
    #[serde(default)]
    since: i64,
}

/// Null if it hasn't been needed yet.
pub async fn get(State(app): State<Arc<App>>, auth: Auth, Path(id): Path<String>, Query(k): Query<Known>) -> Result<Json<Value>> {
    app.signed_in(auth, move |op| {
        there(op, &id)?;
        let poll = if exists(op, &id)? { Who::own(id).sees(op, k.since)? } else { Value::Null };
        Ok(Json(json!({ "poll": poll })))
    })
    .await
}

/// The number of a note that wasn't deleted.
fn there(op: &Op, id: &str) -> Result<i64> {
    op.db
        .query_row("SELECT n FROM message WHERE id = ? AND user_id = ? AND deleted_at IS NULL", params![id, op.user.id], |r| r.get(0))
        .optional()?
        .ok_or_else(Error::not_found)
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
pub async fn start(State(app): State<Arc<App>>, auth: Auth, Path(id): Path<String>, Json(p): Json<NewPoll>) -> Result<Response> {
    if !fits(&p.data, MAX_QUESTION)
        || !["all", "owner", "none"].contains(&p.names.as_str())
        || p.answer.as_ref().is_some_and(|a| !fits(a, MAX_BALLOT))
        || !(1..=NEW_OPTIONS).contains(&p.options.len())
        || !p.options.iter().all(|o| fits(o, MAX_BALLOT))
    {
        return Err(Error::bad("Invalid poll"));
    }
    app.signed_in(auth, move |op| {
        let n = there(op, &id)?;
        let new = op.db.execute(
            "INSERT INTO poll (message_n, data, answer, names, adding, revote, until, next) VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
            params![n, p.data, p.answer, p.names, p.adding, p.revote, p.until, p.options.len() as i64],
        )?;
        let who = Who::own(id);
        if new == 1 {
            for (i, data) in p.options.iter().enumerate() {
                op.db.execute("INSERT INTO poll_option VALUES (?, ?, ?)", params![n, i as i64, data])?;
            }
            who.changed(op, 0);
        }
        who.answer(op, true, 0)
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

pub fn cast(op: &Op, who: &Who, v: Vote) -> Result<Response> {
    let p = who.votable(op)?;
    let named = v.name.as_ref().is_some_and(|n| fits(n, MAX_BALLOT));
    if !fits(&v.data, MAX_BALLOT) || if p.names == "none" { v.name.is_some() } else { !named } {
        return Err(Error::bad("Invalid vote"));
    }
    let before = who.mine(op, &p)?.is_some();
    if before && !p.revote {
        return Err(forbidden("You have already voted."));
    }
    if !before && p.votes >= VOTES {
        return Err(forbidden("This poll has too many votes already."));
    }
    if v.removed != p.removed {
        return who.answer(op, false, v.since);
    }
    op.db.execute(
        "INSERT INTO ballot (message_n, voter, version, data, name) VALUES (?, ?, ?, ?, ?)
         ON CONFLICT (message_n, voter) DO UPDATE SET version = excluded.version, data = excluded.data, name = excluded.name",
        params![p.n, who.voter, p.version + 1, v.data, v.name],
    )?;
    op.db.execute("UPDATE poll SET version = version + 1 WHERE message_n = ?", [p.n])?;
    if !who.own {
        let (user, note, voter) = (op.user.id, who.note.clone(), who.voter.clone());
        op.after(move |app, _| {
            app.hub.each(user, &note, |v| {
                v.results |= v.voter == voter;
                None
            })
        });
    }
    who.changed(op, p.version);
    who.answer(op, true, v.since)
}

#[derive(Deserialize)]
pub struct NewOption {
    data: String,
    #[serde(default)]
    since: i64,
}

pub fn add(op: &Op, who: &Who, o: NewOption) -> Result<Response> {
    let p = who.votable(op)?;
    if !p.adding {
        return Err(forbidden("Nobody can add options to this poll."));
    }
    if !fits(&o.data, MAX_BALLOT) {
        return Err(Error::bad("Invalid option"));
    }
    if count_options(&op.db, p.n)? >= OPTIONS {
        return Err(forbidden(&format!("A poll can have at most {OPTIONS} options.")));
    }
    op.db.execute("INSERT INTO poll_option VALUES (?, ?, ?)", params![p.n, p.next, o.data])?;
    op.db.execute("UPDATE poll SET version = version + 1, next = next + 1 WHERE message_n = ?", [p.n])?;
    who.changed(op, p.version);
    who.answer(op, true, o.since)
}

fn count_options(db: &Connection, n: i64) -> Result<i64> {
    Ok(db.query_row("SELECT count(*) FROM poll_option WHERE message_n = ?", [n], |r| r.get(0))?)
}

pub async fn vote(State(app): State<Arc<App>>, auth: Auth, Path(id): Path<String>, Json(v): Json<Vote>) -> Result<Response> {
    app.signed_in(auth, move |op| cast(op, &Who::own(id), v)).await
}

pub async fn add_option(State(app): State<Arc<App>>, auth: Auth, Path(id): Path<String>, Json(o): Json<NewOption>) -> Result<Response> {
    app.signed_in(auth, move |op| add(op, &Who::own(id), o)).await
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
    auth: Auth,
    Path((id, option)): Path<(String, i64)>,
    Json(r): Json<Removal>,
) -> Result<Response> {
    app.signed_in(auth, move |op| {
        let who = Who::own(id);
        let p = who.poll(op)?;
        if r.version != p.version {
            return who.answer(op, false, r.since);
        }
        if count_options(&op.db, p.n)? < 2 {
            return Err(Error::bad("The last option can't be deleted."));
        }
        if op.db.execute("DELETE FROM poll_option WHERE message_n = ? AND id = ?", [p.n, option])? == 0 {
            return Err(Error::not_found());
        }
        let gone = op
            .db
            .prepare("DELETE FROM ballot WHERE message_n = ? AND id IN (SELECT value FROM json_each(?)) RETURNING voter")?
            .query_map(params![p.n, json!(r.ballots).to_string()], |r| r.get(0))?
            .collect::<rusqlite::Result<Vec<String>>>()?;
        op.db.execute("UPDATE poll SET version = version + 1, removed = version + 1 WHERE message_n = ?", [p.n])?;
        let (user, note) = (op.user.id, who.note.clone());
        op.after(move |app, _| {
            app.hub.each(user, &note, |v| {
                v.results &= !v.write || !gone.contains(&v.voter);
                None
            })
        });
        who.changed(op, p.version);
        who.answer(op, true, r.since)
    })
    .await
}
