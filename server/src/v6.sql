-- Public links to notes, which are locations. Its key is only in the link, after the #.
CREATE TABLE note_share (
  token      TEXT PRIMARY KEY,
  message_n  INTEGER NOT NULL UNIQUE REFERENCES message(n) ON DELETE CASCADE,
  data       TEXT NOT NULL, -- the text of the note, encrypted for the link
  until      INTEGER,       -- the end of a live location
  created_at INTEGER NOT NULL
) STRICT;
