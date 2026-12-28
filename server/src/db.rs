use crate::{auth::User, socket, Error, Result};
use rusqlite::{config::DbConfig, params, Connection, Transaction};
use serde_json::Value;
use std::{
    cell::{Cell, RefCell},
    os::unix::fs::DirBuilderExt,
    path::Path,
    sync::{Arc, PoisonError},
    time::{SystemTime, UNIX_EPOCH},
};

use crate::App;

/// Of the schema. There is only this one, scripts/convert.sql brings the data of 0.2 along.
const VERSION: i64 = 11;

pub fn open(dir: &Path) -> Result<Connection> {
    // Other users of the same computer have no business in there.
    std::fs::DirBuilder::new().recursive(true).mode(0o700).create(dir.join("files"))?;
    let db = Connection::open(dir.join("noteheim.db"))?;
    // Nothing is written before the version is known, not even what SQLite tidies up when it closes. The server that
    // has installed this one by itself goes on with its data if this one can't.
    db.set_db_config(DbConfig::SQLITE_DBCONFIG_NO_CKPT_ON_CLOSE, true)?;
    let version: i64 = db.query_row("PRAGMA user_version", [], |r| r.get(0))?;
    if version != 0 && version != VERSION {
        return Err(Error::bad("This data is from another version of Noteheim. See github.com/noteheim/noteheim/releases"));
    }
    db.set_db_config(DbConfig::SQLITE_DBCONFIG_NO_CKPT_ON_CLOSE, false)?;
    // synchronous=FULL: once a client is told "saved" it drops its own copy from the outbox,
    // so the write has to survive a power cut. cache_size and mmap keep memory small.
    db.execute_batch(
        "PRAGMA journal_mode = WAL;
         PRAGMA synchronous = FULL;
         PRAGMA foreign_keys = ON;
         PRAGMA busy_timeout = 5000;
         PRAGMA cache_size = -1024;
         PRAGMA mmap_size = 0;
         PRAGMA secure_delete = ON;
         PRAGMA journal_size_limit = 4194304;",
    )?;
    if version == 0 {
        db.execute_batch(&format!("BEGIN; {} PRAGMA user_version = {VERSION}; COMMIT;", include_str!("schema.sql")))?;
    }
    Ok(db)
}

pub fn now() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| d.as_millis() as i64)
}

pub fn create_user(tx: &Transaction, name: &str, hash: &str, admin: bool) -> Result<i64> {
    let taken: bool = tx.query_row("SELECT EXISTS(SELECT 1 FROM user WHERE name = ?)", [name], |r| r.get(0))?;
    if taken {
        return Err(Error::conflict("That name is already taken"));
    }
    tx.execute(
        "INSERT INTO user (name, password_hash, is_admin) VALUES (?, ?, ?)",
        params![name, hash, admin],
    )?;
    Ok(tx.last_insert_rowid())
}

type After = Box<dyn FnOnce(&Arc<App>, &Connection)>;

/// Something an account does, or somebody with one of its links. It has the database for itself. When it's done
/// everything is saved at once, and then the others hear about it.
pub struct Op<'a> {
    pub app: &'a Arc<App>,
    pub db: Transaction<'a>,
    pub user: User,
    seq: Cell<i64>,
    /// The socket that knows these changes already, see [`crate::socket::Event::Notes`].
    pub from: Cell<Option<String>>,
    after: RefCell<Vec<After>>,
}

impl Op<'_> {
    fn save(self, before: i64) -> Result<(i64, Option<String>, Vec<After>)> {
        let seq = self.seq();
        if seq != before {
            self.db.prepare_cached("UPDATE user SET last_seq = ? WHERE id = ?")?.execute([seq, self.user.id])?;
        }
        self.db.commit()?;
        Ok((seq, self.from.take(), self.after.take()))
    }

    /// The account's last change.
    pub fn seq(&self) -> i64 {
        self.seq.get()
    }

    /// Takes the account's next change number.
    pub fn next_seq(&self) -> i64 {
        self.seq.set(self.seq.get() + 1);
        self.seq.get()
    }

    /// For what can't be undone, or needs to know that it's saved.
    pub fn after(&self, f: impl FnOnce(&Arc<App>, &Connection) + 'static) {
        self.after.borrow_mut().push(Box::new(f));
    }

    /// Tells the account's devices.
    pub fn tell(&self, message: Value) {
        let user = self.user.id;
        self.after(move |app, _| app.hub.tell(user, "", &socket::text(&message)));
    }
}

impl App {
    /// Runs a query off the event loop, so a slow disk never stalls live connections.
    pub async fn run<T: Send + 'static>(
        self: &Arc<Self>,
        f: impl FnOnce(&mut Connection) -> Result<T> + Send + 'static,
    ) -> Result<T> {
        let app = self.clone();
        // ponytail: one connection behind a lock. Add a reader pool if many accounts ever contend.
        tokio::task::spawn_blocking(move || f(&mut app.db.lock().unwrap_or_else(PoisonError::into_inner)))
            .await
            .map_err(|e| Error::internal(e.to_string()))?
    }

    /// One trip to the database for everything: who it is (with the account's last change), what they do, and telling
    /// the others.
    pub async fn act<W, T: Send + 'static>(
        self: &Arc<Self>,
        who: impl FnOnce(&Connection) -> Result<(User, i64, W)> + Send + 'static,
        f: impl FnOnce(&Op, W) -> Result<T> + Send + 'static,
    ) -> Result<T> {
        let app = self.clone();
        self.run(move |db| {
            let tx = db.transaction()?;
            let (user, before, w) = who(&tx)?;
            let op = Op { app: &app, db: tx, user, seq: Cell::new(before), from: Cell::default(), after: RefCell::default() };
            let done = f(&op, w)?;
            let (seq, from, after) = op.save(before)?;
            after.into_iter().for_each(|f| f(&app, db));
            if seq != before {
                // The last one, so that no device thinks a copy behind a link is older than its note.
                app.hub.notes(user.id, before, seq, from);
            }
            Ok(done)
        })
        .await
    }
}
