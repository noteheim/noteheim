-- Public links to checklists. Both open the same copy, which is encrypted with the key that is only in the links.
CREATE TABLE list_share (
  message_n   INTEGER PRIMARY KEY REFERENCES message(n) ON DELETE CASCADE,
  data        TEXT NOT NULL,
  version     INTEGER NOT NULL, -- goes up with every change of the copy
  seq         INTEGER NOT NULL, -- of the note that says the same, 0 after somebody with a link has changed the copy
  read_token  TEXT UNIQUE,
  read_at     INTEGER,
  write_token TEXT UNIQUE,
  write_at    INTEGER
) STRICT;
