package com.noteheim.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteStatement

/** The tables, also for the tests. */
val SCHEMA = listOf(
    "CREATE TABLE message (id TEXT PRIMARY KEY, created_at INTEGER NOT NULL, seq INTEGER NOT NULL, deleted INTEGER NOT NULL, json TEXT NOT NULL, remind_at INTEGER, kind INTEGER, pinned_at INTEGER, archived_at INTEGER) WITHOUT ROWID",
    "CREATE INDEX message_order ON message(created_at) WHERE deleted = 0",
    "CREATE INDEX message_remind ON message(remind_at) WHERE remind_at IS NOT NULL",
    "CREATE INDEX message_kind ON message(kind, created_at) WHERE kind IS NOT NULL",
    "CREATE TABLE outbox (n INTEGER PRIMARY KEY, json TEXT NOT NULL)",
    "CREATE TABLE meta (key TEXT PRIMARY KEY, value INTEGER NOT NULL) WITHOUT ROWID",
    // What the search goes through. In its own table, so that the other queries don't have to read it.
    "CREATE TABLE search (id TEXT PRIMARY KEY, words TEXT NOT NULL) WITHOUT ROWID",
    "CREATE INDEX message_pin ON message(pinned_at) WHERE pinned_at IS NOT NULL",
    "CREATE INDEX message_archive ON message(created_at) WHERE archived_at IS NOT NULL",
)

/** From version 0.2 (2), and from what came shortly after it (3). [Db.index] does the rest, because the app would wait for it here with an empty screen. */
val UPGRADE = listOf(
    "ALTER TABLE message ADD COLUMN kind INTEGER",
    SCHEMA[3],
    "CREATE TABLE IF NOT EXISTS search (id TEXT PRIMARY KEY, words TEXT NOT NULL) WITHOUT ROWID",
    "INSERT OR REPLACE INTO meta VALUES ('unindexed', 1)",
)

/** From version 0.3 (4), whose search didn't know emoji and languages without spaces. */
val REINDEX = UPGRADE.takeLast(1)

/** From version 0.5 (5) and everything before it. */
val PINS = listOf("ALTER TABLE message ADD COLUMN pinned_at INTEGER", SCHEMA[SCHEMA.size - 2])

/** From the version with pins (6) and everything before it. */
val ARCHIVE = listOf("ALTER TABLE message ADD COLUMN archived_at INTEGER", SCHEMA.last())

/** Never replaces a newer version. */
const val SAVE = "INSERT OR REPLACE INTO message SELECT ?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9 WHERE NOT EXISTS (SELECT 1 FROM message WHERE id = ?1 AND seq >= ?3)"

private const val SNIPPET = 1L
private const val UNTITLED = 2L

/** What is looked for among all notes: snippets, and links that still have no title. */
fun kind(m: Message) = if (parseSnippet(m) != null) SNIPPET else if (m.preview?.title?.isEmpty() == true) UNTITLED else null

/** A search finds this many of the newest notes. */
const val FOUND = 500

/** This device's copy of everything. Rows hold the message as JSON next to the columns that are searched by. */
class Db(context: Context) : SQLiteOpenHelper(context, "noteheim.db", null, 7) {
    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) = SCHEMA.forEach(db::execSQL)
    override fun onUpgrade(db: SQLiteDatabase, from: Int, to: Int) =
        ((if (from < 4) UPGRADE else if (from < 5) REINDEX else emptyList()) + (if (from < 6) PINS else emptyList()) + ARCHIVE).forEach(db::execSQL)

    /** Fills what [UPGRADE] has added. */
    @Synchronized fun index() {
        var last = ""
        while (meta("unindexed") != null) writableDatabase.transaction {
            // In parts, so that a new note can be saved in between.
            val part = messages("SELECT json FROM message WHERE id > ? AND deleted = 0 ORDER BY id LIMIT 500", last)
            val sql = compileStatement("INSERT OR REPLACE INTO search VALUES (?, ?)")
            for (m in part) {
                sql.index(m)
                kind(m)?.let { execSQL("UPDATE message SET kind = ? WHERE id = ?", arrayOf<Any>(it, m.id)) }
            }
            if (part.isEmpty()) delete("meta", "key = 'unindexed'", null) else last = part.last().id
        }
    }

    private fun SQLiteStatement.index(m: Message) {
        bindString(1, m.id)
        bindString(2, searchable(m))
        executeInsert()
    }

    /** Tombstones are kept, so an old page can't revive them. */
    fun save(messages: List<Message>, vararg meta: Pair<String, Long>) = writableDatabase.transaction {
        val sql = compileStatement(SAVE)
        val index = compileStatement("INSERT OR REPLACE INTO search SELECT ?1, ?2 WHERE EXISTS (SELECT 1 FROM message WHERE id = ?1 AND seq = ?3)")
        for (m in messages) {
            sql.clearBindings()
            sql.bindString(1, m.id)
            sql.bindLong(2, m.created_at)
            sql.bindLong(3, m.seq)
            sql.bindLong(4, if (m.deleted) 1 else 0)
            sql.bindString(5, json.encodeToString(m))
            m.remind_at?.let { sql.bindLong(6, it) }
            kind(m)?.let { sql.bindLong(7, it) }
            m.pinned_at?.let { sql.bindLong(8, it) }
            m.archived_at?.let { sql.bindLong(9, it) }
            sql.executeInsert()
            index.bindLong(3, m.seq)
            index.index(m)
        }
        for ((key, value) in meta) execSQL("INSERT OR REPLACE INTO meta VALUES (?, ?)", arrayOf<Any>(key, value))
    }

    private fun messages(query: String, vararg values: Any): List<Message> = readableDatabase.rawQuery(query, values.map { "$it" }.toTypedArray())
        .use { c -> buildList { while (c.moveToNext()) add(json.decodeFromString<Message>(c.getString(0))) } }

    /** Everything in the archive, oldest first. */
    fun archived(): List<Message> = messages("SELECT json FROM message WHERE archived_at IS NOT NULL AND deleted = 0 ORDER BY created_at")

    fun anyArchived(): Boolean = readableDatabase.rawQuery("SELECT 1 FROM message WHERE archived_at IS NOT NULL AND deleted = 0 LIMIT 1", null).use { it.moveToFirst() }

    /** What is in the chat, oldest first. */
    fun before(time: Long, limit: Int): List<Message> = messages("SELECT json FROM message WHERE deleted = 0 AND archived_at IS NULL AND created_at < ? ORDER BY created_at DESC LIMIT ?", time, limit).asReversed()

    /** From [time] on, oldest first. */
    fun from(time: Long, limit: Int): List<Message> = messages("SELECT json FROM message WHERE deleted = 0 AND archived_at IS NULL AND created_at >= ? ORDER BY created_at LIMIT ?", time, limit)

    /** The time of the newest note, 0 without any. */
    fun newest(): Long = readableDatabase.rawQuery("SELECT max(created_at) FROM message WHERE deleted = 0", null).use { c -> if (c.moveToFirst()) c.getLong(0) else 0 }

    fun get(id: String): Message? = messages("SELECT json FROM message WHERE id = ?", id).firstOrNull()

    fun reminders(since: Long): List<Message> = messages("SELECT json FROM message WHERE deleted = 0 AND remind_at > ?", since)

    /** Also those whose pin is still in the [outbox]. */
    fun pinned(outbox: List<Op>): List<Message> =
        messages("SELECT json FROM message WHERE deleted = 0 AND pinned_at IS NOT NULL") + outbox.filter { it.kind == Kind.Pin }.mapNotNull { get(it.id) }

    /** Links that still have no title. */
    fun withoutPreview(): List<Message> {
        index()
        return messages("SELECT json FROM message WHERE kind = $UNTITLED")
    }

    fun anySnippet(): Boolean {
        index()
        return readableDatabase.rawQuery("SELECT 1 FROM message WHERE kind = $SNIPPET LIMIT 1", null).use { it.moveToFirst() }
    }

    /** Newest first, with this phone's unsent changes. Also what is in the archive. */
    fun search(query: String, snippets: Boolean, outbox: List<Op>): List<Message> {
        val wanted = words(query)
        if (wanted.isEmpty() && !snippets) return emptyList()
        index()
        // Words have only letters, numbers and emoji, so there is nothing to escape.
        val fits = listOfNotNull(
            "deleted = 0",
            "kind = $SNIPPET".takeIf { snippets },
            wanted.joinToString(" AND ", "id IN (SELECT id FROM search WHERE ", ")") { "instr(words, ' $it') > 0" }.takeIf { wanted.isNotEmpty() },
        ).joinToString(" AND ")
        val ids = outbox.mapTo(HashSet()) { it.id }
        val found = messages("SELECT json FROM message WHERE $fits ORDER BY created_at DESC LIMIT $FOUND").filter { it.id !in ids }
        val matches = matcher(query)
        val edited = outbox.filter { it.kind != Kind.Create }.mapTo(HashSet()) { it.id }.mapNotNull(::get)
        val changed = overlay(edited.filter { !it.deleted }, outbox).filter { wanted.isEmpty() || matches(searchable(it)) }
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
            put("kind", kind(m))
            put("archived_at", m.archived_at)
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
        for (op in movedOps(messages("SELECT json FROM message WHERE deleted = 0 ORDER BY created_at"), now, now * 1000)) put(op)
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
