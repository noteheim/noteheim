-- Our apps get changed reminders right away and ring by themselves, so the server doesn't need the times for them.
ALTER TABLE session ADD COLUMN push_app INTEGER; -- 1 for them, NULL for browsers
