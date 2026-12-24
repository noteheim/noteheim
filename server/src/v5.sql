-- Browsers that asked to be woken up for reminders. Only while an account has one, its devices also send the times of
-- the reminders. Otherwise those are only inside the encrypted notes.
ALTER TABLE server ADD COLUMN push_key BLOB; -- signs the pushes, made when it's first needed
ALTER TABLE session ADD COLUMN push_endpoint TEXT;
ALTER TABLE session ADD COLUMN push_p256dh TEXT;
ALTER TABLE session ADD COLUMN push_auth TEXT;
ALTER TABLE message ADD COLUMN push_at INTEGER; -- NULL again once it was sent
CREATE INDEX message_push ON message(push_at) WHERE push_at IS NOT NULL;
