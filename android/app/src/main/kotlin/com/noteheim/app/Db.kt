package com.noteheim.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteStatement

/** This device's copy of everything. Rows hold the message as JSON next to the columns that are searched by. */
class Db(context: Context) : SQLiteOpenHelper(context, "noteheim.db", null, 3) {
    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE message (id TEXT PRIMARY KEY, created_at INTEGER NOT NULL, seq INTEGER NOT NULL, deleted INTEGER NOT NULL, json TEXT NOT NULL) WITHOUT ROWID")
        db.execSQL("CREATE INDEX message_order ON message(created_at) WHERE deleted = 0")
        db.execSQL("CREATE TABLE outbox (n INTEGER PRIMARY KEY, json TEXT NOT NULL)")
        db.execSQL("CREATE TABLE meta (key TEXT PRIMARY KEY, value INTEGER NOT NULL) WITHOUT ROWID")
        onUpgrade(db, 1, 2)
    }

    override fun onUpgrade(db: SQLiteDatabase, from: Int, to: Int) {
        if (from < 2) {
            db.execSQL("ALTER TABLE message ADD COLUMN remind_at INTEGER")
            db.execSQL("CREATE INDEX message_remind ON message(remind_at) WHERE remind_at IS NOT NULL")
        }
        // What the search goes through. In its own table, so that the other queries don't have to read it.
        db.execSQL("CREATE TABLE search (id TEXT PRIMARY KEY, words TEXT NOT NULL) WITHOUT ROWID")
        db.execSQL("INSERT OR REPLACE INTO meta VALUES ('unindexed', 1)")
    }

    /** Fills the search with the notes from before version 3. Not in [onUpgrade], where the app would wait for it with an empty screen. */
    @Synchronized fun index() {
        var last = ""
        while (meta("unindexed") != null) writableDatabase.transaction {
            // In parts, so that a new note can be saved in between.
            val part = rawQuery("SELECT json FROM message WHERE id > ? AND deleted = 0 ORDER BY id LIMIT 500", arrayOf(last))
                .use { c -> buildList { while (c.moveToNext()) add(json.decodeFromString<Message>(c.getString(0))) } }
            val sql = compileStatement("INSERT OR REPLACE INTO search VALUES (?, ?)")
            for (m in part) sql.index(m)
            if (part.isEmpty()) delete("meta", "key = 'unindexed'", null) else last = part.last().id
        }
    }

    private fun SQLiteStatement.index(m: Message) {
        bindString(1, m.id)
        bindString(2, searchable(m))
        executeInsert()
    }

    /** Never replaces a newer version. Tombstones are kept, so an old page can't revive them. */
    fun save(messages: List<Message>, vararg meta: Pair<String, Long>) = writableDatabase.transaction {
        val sql = compileStatement(
            """INSERT INTO message VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(id) DO UPDATE SET
               created_at = excluded.created_at, seq = excluded.seq, deleted = excluded.deleted, json = excluded.json, remind_at = excluded.remind_at
               WHERE excluded.seq > seq""",
        )
        val index = compileStatement("INSERT OR REPLACE INTO search SELECT ?1, ?2 WHERE EXISTS (SELECT 1 FROM message WHERE id = ?1 AND seq = ?3)")
        for (m in messages) {
            sql.bindString(1, m.id)
            sql.bindLong(2, m.created_at)
            sql.bindLong(3, m.seq)
            sql.bindLong(4, if (m.deleted) 1 else 0)
            sql.bindString(5, json.encodeToString(m))
            m.remind_at?.let { sql.bindLong(6, it) } ?: sql.bindNull(6)
            sql.executeInsert()
            index.bindLong(3, m.seq)
            index.index(m)
        }
        for ((key, value) in meta) execSQL("INSERT OR REPLACE INTO meta VALUES (?, ?)", arrayOf<Any>(key, value))
    }

    /** Oldest first. */
    fun before(time: Long, limit: Int): List<Message> = older("SELECT json FROM message WHERE deleted = 0 AND created_at < ? ORDER BY created_at DESC LIMIT ?", time, limit)

    /** Everything from [until] to [time]. */
    fun between(until: Long, time: Long): List<Message> = older("SELECT json FROM message WHERE deleted = 0 AND created_at < ? AND created_at >= ? ORDER BY created_at DESC", time, until)

    private fun older(query: String, vararg values: Any): List<Message> = readableDatabase.rawQuery(
        query,
        values.map { "$it" }.toTypedArray(),
    ).use { c -> buildList { while (c.moveToNext()) add(json.decodeFromString<Message>(c.getString(0))) } }.asReversed()

    fun get(id: String): Message? = readableDatabase.rawQuery("SELECT json FROM message WHERE id = ?", arrayOf(id))
        .use { c -> if (c.moveToFirst()) json.decodeFromString<Message>(c.getString(0)) else null }

    fun reminders(since: Long): List<Message> = readableDatabase.rawQuery("SELECT json FROM message WHERE deleted = 0 AND remind_at > ?", arrayOf("$since"))
        .use { c -> buildList { while (c.moveToNext()) add(json.decodeFromString<Message>(c.getString(0))) } }

    /** Links that still have no title. */
    fun withoutPreview(): List<Message> = readableDatabase.rawQuery("""SELECT json FROM message WHERE deleted = 0 AND json LIKE '%"title":""%'""", null)
        .use { c -> buildList { while (c.moveToNext()) add(json.decodeFromString<Message>(c.getString(0))) } }

    /** Newest first, with this phone's unsent changes. */
    fun search(query: String, snippets: Boolean, outbox: List<Op>): List<Message> {
        val wanted = words(query)
        if (wanted.isEmpty() && !snippets) return emptyList()
        index()
        // Words have only letters and numbers, so there is nothing to escape.
        val fits = (wanted.map { "instr(words, ' $it') > 0" } + if (snippets) listOf("instr(json, '\"body\":\"#') > 0") else emptyList()).joinToString(" AND ")
        val ids = outbox.mapTo(HashSet()) { it.id }
        val found = readableDatabase.rawQuery("SELECT json FROM search JOIN message USING (id) WHERE deleted = 0 AND $fits", null).use { c ->
            buildList { while (c.moveToNext()) json.decodeFromString<Message>(c.getString(0)).let { if (it.id !in ids) add(it) } }
        }
        val matches = matcher(query)
        val changed = overlay(ids.mapNotNull(::get).filter { !it.deleted }, outbox).filter { wanted.isEmpty() || matches(searchable(it)) }
        return (found + changed).filter { !snippets || parseSnippet(it) != null }.sortedByDescending { it.created_at }
    }

    fun meta(key: String): Long? = readableDatabase.rawQuery("SELECT value FROM meta WHERE key = ?", arrayOf(key))
        .use { c -> if (c.moveToFirst()) c.getLong(0) else null }

    fun put(key: String, value: Long) = writableDatabase.execSQL("INSERT OR REPLACE INTO meta VALUES (?, ?)", arrayOf<Any>(key, value))

    /** Files the cloud has deleted to make space. */
    fun removed(): Set<String> = readableDatabase.rawQuery("SELECT substr(key, 9) FROM meta WHERE key LIKE 'removed:%'", null)
        .use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }

    /** Which reminders have rung doesn't matter anymore when they are too old to ring. */
    fun forgetRung(before: Long) = writableDatabase.execSQL("DELETE FROM meta WHERE key LIKE 'rung:%' AND value <= ?", arrayOf<Any>(before))

    fun outbox(): List<Op> = readableDatabase.rawQuery("SELECT json FROM outbox ORDER BY n", null)
        .use { c -> buildList { while (c.moveToNext()) add(json.decodeFromString<Op>(c.getString(0))) } }

    fun put(op: Op) {
        val row = ContentValues().apply {
            put("n", op.n)
            put("json", json.encodeToString(op))
        }
        writableDatabase.insertWithOnConflict("outbox", null, row, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun remove(ops: List<Op>) = writableDatabase.transaction {
        for (op in ops) delete("outbox", "n = ?", arrayOf("${op.n}"))
    }

    /* Without a server: */

    /** False when a newer version is there already, or the note is gone. */
    fun replace(m: Message): Boolean {
        val row = ContentValues().apply {
            put("seq", m.seq)
            put("json", json.encodeToString(m))
        }
        if (writableDatabase.update("message", row, "id = ? AND seq = ?", arrayOf(m.id, "${m.seq - 1}")) != 1) return false
        writableDatabase.execSQL("INSERT OR REPLACE INTO search VALUES (?, ?)", arrayOf(m.id, searchable(m)))
        return true
    }

    fun remove(id: String) = writableDatabase.transaction {
        for (table in listOf("message", "search")) delete(table, "id = ?", arrayOf(id))
    }

    /** Replaces all notes with the changes that create them, in one step, so none can be lost on the way. */
    fun toOutbox(now: Long) = writableDatabase.transaction {
        for (op in movedOps(before(Long.MAX_VALUE, Int.MAX_VALUE), now, now * 1000)) put(op)
        delete("message", null, null)
        delete("search", null, null)
        delete("meta", null, null)
    }

    fun clear(outboxToo: Boolean) = writableDatabase.transaction {
        delete("message", null, null)
        delete("search", null, null)
        delete("meta", null, null)
        if (outboxToo) delete("outbox", null, null)
    }
}

private inline fun SQLiteDatabase.transaction(body: SQLiteDatabase.() -> Unit) {
    beginTransaction()
    try {
        body()
        setTransactionSuccessful()
    } finally {
        endTransaction()
    }
}
