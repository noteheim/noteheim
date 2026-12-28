-- Brings the data of 0.2 into the database of 0.3. Notes, files, polls with their votes and devices stay, public links
-- stop working. Accounts that are older than 0.2 need scripts/reseal.mjs before this.
--
-- Stop the server and make a copy of its data folder. Then, in that folder and with the two files from here:
--   rm -f new.db; cat schema.sql convert.sql | sqlite3 -bail new.db && [ ! -e noteheim.db-wal ] &&
--     mv noteheim.db old.db && mv new.db noteheim.db && echo done
-- Without "done" nothing has changed. If there is still a noteheim.db-wal, the server is running, and its changes would
-- break the new database. The files have to belong to the same user as before.
--
-- The released 0.2.0 has version 5 of the database (PRAGMA user_version), and only 10 can be converted. Before the above:
--   for v in 6 7 8 9 10; do git show c4f9526:server/src/v$v.sql; done | sqlite3 -bail noteheim.db
ATTACH 'noteheim.db' AS old;

-- Fails for another version (only 10 has this table), notes that aren't encrypted yet, and accounts that nobody has
-- signed in to since 0.1.
CREATE TEMP TABLE ready (ok INTEGER CHECK (ok));
INSERT INTO ready SELECT 1 FROM old.note_copy LIMIT 0;
INSERT INTO ready SELECT 0 FROM old.message WHERE deleted_at IS NULL AND data IS NULL;
INSERT INTO ready SELECT 0 FROM old.user WHERE length(password_hash) <> 64;

BEGIN;
UPDATE server SET (id, push_key) = (SELECT id, push_key FROM old.server);
INSERT INTO user (id, name, password_hash, key, is_admin, last_seq) SELECT id, name, password_hash, key, is_admin, last_seq FROM old.user;
INSERT INTO session (id, token_hash, media_key, user_id, device_name, created_at, last_seen, push_endpoint, push_p256dh, push_auth, push_app)
  SELECT id, token_hash, media_key, user_id, device_name, created_at, last_seen, push_endpoint, push_p256dh, push_auth, push_app FROM old.session;
INSERT INTO message (n, id, user_id, created_at, edited_at, deleted_at, seq, push_at, data)
  SELECT n, id, user_id, created_at, edited_at, deleted_at, seq, push_at, iif(deleted_at IS NULL, data, NULL) FROM old.message;
INSERT INTO file (id, user_id, message_n, size)
  SELECT id, user_id, message_n, size FROM old.file LEFT JOIN old.message_file ON file_id = id;
INSERT INTO poll (message_n, data, answer, names, adding, revote, until, version, removed, next)
  SELECT message_n, data, answer, names, adding, revote, until, version, removed, next FROM old.poll;
INSERT INTO poll_option SELECT message_n, id, data FROM old.poll_option;
INSERT INTO ballot SELECT id, message_n, voter, version, data, name FROM old.ballot;
PRAGMA user_version = 11;
COMMIT;
