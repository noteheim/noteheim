-- Public links to files. The file's key is only in the link, after the #, so the server can't read what it hands out.
CREATE TABLE share (
  token      TEXT PRIMARY KEY,
  file_id    TEXT NOT NULL UNIQUE REFERENCES file(id) ON DELETE CASCADE,
  data       TEXT NOT NULL, -- the name, type and size of the file, encrypted with its key
  created_at INTEGER NOT NULL
) STRICT;
