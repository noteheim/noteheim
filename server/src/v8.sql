-- Polls. All texts, choices and names are encrypted with the key that is only in the links. Who may see what is up to us.
CREATE TABLE poll (
  message_n   INTEGER PRIMARY KEY REFERENCES message(n) ON DELETE CASCADE,
  data        TEXT NOT NULL,
  answer      TEXT,             -- the right one, only for those who see the results
  names       TEXT NOT NULL,    -- who sees them: 'all', 'owner' or 'none', and then nobody is asked
  adding      INTEGER NOT NULL, -- voters can add options
  revote      INTEGER NOT NULL,
  until       INTEGER,
  version     INTEGER NOT NULL DEFAULT 1, -- goes up with every change
  removed     INTEGER NOT NULL DEFAULT 0, -- the version when an option was deleted the last time
  next        INTEGER NOT NULL, -- the id of the next option, because old ones can still be in votes
  read_token  TEXT UNIQUE,
  read_at     INTEGER,
  write_token TEXT UNIQUE,
  write_at    INTEGER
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
