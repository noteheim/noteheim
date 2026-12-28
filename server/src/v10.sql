-- Checklists and snippets with a public link. The copy is the last column, because it can be long and SQLite reads
-- through all of it to get to a column behind it.
CREATE TABLE note_copy (
  message_n   INTEGER PRIMARY KEY REFERENCES message(n) ON DELETE CASCADE,
  version     INTEGER NOT NULL, -- goes up with every change of the copy
  seq         INTEGER NOT NULL, -- of the note that says the same, 0 after somebody with a link has changed the copy
  read_token  TEXT UNIQUE,
  read_at     INTEGER,
  write_token TEXT UNIQUE,
  write_at    INTEGER,
  data        TEXT NOT NULL
) STRICT;
INSERT INTO note_copy (message_n, version, seq, read_token, read_at, write_token, write_at, data)
  SELECT message_n, version, seq, read_token, read_at, write_token, write_at, data FROM list_share;
DROP TABLE list_share;
