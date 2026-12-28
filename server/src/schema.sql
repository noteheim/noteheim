CREATE TABLE server (
  id       TEXT NOT NULL, -- public, part of the salt for stretching passwords
  push_key BLOB           -- signs the pushes, made when it's first needed
) STRICT;
INSERT INTO server (id) VALUES (lower(hex(randomblob(16))));

CREATE TABLE user (
  id            INTEGER PRIMARY KEY,
  name          TEXT NOT NULL UNIQUE COLLATE NOCASE,
  password_hash TEXT NOT NULL, -- SHA-256 of what a device derives from the password
  key           TEXT,          -- the account's key, encrypted with the password on a device
  is_admin      INTEGER NOT NULL DEFAULT 0,
  last_seq      INTEGER NOT NULL DEFAULT 0 -- of its last change. A device asks for "seq > cursor"
) STRICT;

CREATE TABLE session (
  id            INTEGER PRIMARY KEY,
  token_hash    TEXT NOT NULL UNIQUE,
  media_key     TEXT NOT NULL UNIQUE, -- read-only key for <img>/<video> URLs in native apps
  user_id       INTEGER NOT NULL REFERENCES user(id) ON DELETE CASCADE,
  device_name   TEXT NOT NULL,
  created_at    INTEGER NOT NULL,
  last_seen     INTEGER NOT NULL,
  -- For reminders. Only while an account has a browser that asked for them, its devices also send the times of the
  -- reminders. Otherwise those are only inside the encrypted notes.
  push_endpoint TEXT,
  push_p256dh   TEXT,
  push_auth     TEXT,
  push_app      INTEGER -- 1 for our apps, which ring by themselves and get changed reminders right away. NULL for browsers
) STRICT;

-- Notes are encrypted on the devices. The server keeps what it needs for syncing: ids, times and sizes.
CREATE TABLE message (
  n          INTEGER PRIMARY KEY,
  id         TEXT NOT NULL UNIQUE, -- UUID chosen by the client, which makes retries safe
  user_id    INTEGER NOT NULL REFERENCES user(id) ON DELETE CASCADE,
  created_at INTEGER NOT NULL, -- server time in ms, no two are the same in one account
  edited_at  INTEGER,
  deleted_at INTEGER,
  seq        INTEGER NOT NULL,
  push_at    INTEGER, -- NULL again once it was sent
  data       TEXT     -- the text and everything about the files, encrypted. NULL when deleted
) STRICT;
CREATE UNIQUE INDEX message_seq ON message(user_id, seq);
CREATE UNIQUE INDEX message_order ON message(user_id, created_at);
CREATE INDEX message_push ON message(push_at) WHERE push_at IS NOT NULL;

CREATE TABLE file (
  id        TEXT PRIMARY KEY,
  user_id   INTEGER NOT NULL REFERENCES user(id) ON DELETE CASCADE,
  message_n INTEGER REFERENCES message(n) ON DELETE CASCADE, -- NULL until it's in a note
  size      INTEGER NOT NULL
) STRICT, WITHOUT ROWID;
CREATE INDEX file_message ON file(message_n);

-- Public links to files and notes, at most one for looking and one for changing. The key is only in the link, after the #.
CREATE TABLE link (
  token      TEXT PRIMARY KEY,
  user_id    INTEGER NOT NULL REFERENCES user(id) ON DELETE CASCADE,
  target     TEXT NOT NULL, -- id of the file or note
  write      INTEGER NOT NULL,
  created_at INTEGER NOT NULL,
  UNIQUE (user_id, target, write)
) STRICT, WITHOUT ROWID;

-- What is behind them, encrypted with that key. Polls have their own tables.
CREATE TABLE shared (
  user_id INTEGER NOT NULL REFERENCES user(id) ON DELETE CASCADE,
  target  TEXT NOT NULL,
  kind    TEXT NOT NULL,    -- 'file', 'place' or 'note', which is a checklist or a snippet
  note    TEXT NOT NULL,    -- the target, or the note the file is in
  version INTEGER NOT NULL, -- goes up with every change of the copy
  seq     INTEGER NOT NULL, -- of the note that says the same, 0 after somebody with a link has changed the copy
  until   INTEGER,          -- the end of a live location
  data    TEXT NOT NULL,    -- the last one, because it can be long and SQLite reads through all of it to get to a column behind it
  PRIMARY KEY (user_id, target)
) STRICT, WITHOUT ROWID;

-- Polls. All texts, choices and names are encrypted with the key that is only in the links. Who may see what is up to us.
CREATE TABLE poll (
  message_n INTEGER PRIMARY KEY REFERENCES message(n) ON DELETE CASCADE,
  data      TEXT NOT NULL,
  answer    TEXT,             -- the right one, only for those who see the results
  names     TEXT NOT NULL,    -- who sees them: 'all', 'owner' or 'none', and then nobody is asked
  adding    INTEGER NOT NULL, -- voters can add options
  revote    INTEGER NOT NULL,
  until     INTEGER,
  version   INTEGER NOT NULL DEFAULT 1, -- goes up with every change
  removed   INTEGER NOT NULL DEFAULT 0, -- the version when an option was deleted the last time
  next      INTEGER NOT NULL -- the id of the next option, because old ones can still be in votes
) STRICT;
CREATE TABLE poll_option (
  message_n INTEGER NOT NULL REFERENCES poll(message_n) ON DELETE CASCADE,
  id        INTEGER NOT NULL,
  data      TEXT NOT NULL,
  PRIMARY KEY (message_n, id)
) STRICT, WITHOUT ROWID;
CREATE TABLE ballot (
  id        INTEGER PRIMARY KEY,
  message_n INTEGER NOT NULL REFERENCES poll(message_n) ON DELETE CASCADE,
  voter     TEXT NOT NULL,    -- a random number that only this browser knows. Empty for the account itself
  version   INTEGER NOT NULL, -- of the poll with this vote
  data      TEXT NOT NULL,
  name      TEXT,
  UNIQUE (message_n, voter)
) STRICT;
CREATE INDEX ballot_version ON ballot (message_n, version);
