package com.noteheim.app

import com.noteheim.app.ui.isBigEmoji
import com.noteheim.app.ui.matches
import com.noteheim.app.ui.address
import com.noteheim.app.ui.excerpt
import com.noteheim.app.ui.href
import com.noteheim.app.ui.matches
import com.noteheim.app.ui.onlyLink
import com.noteheim.app.ui.line
import com.noteheim.app.ui.shift
import com.noteheim.app.ui.tiles
import com.noteheim.app.ui.trimLink
import com.noteheim.app.ui.withGone
import com.noteheim.app.ui.zoom
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import okio.Buffer
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.security.MessageDigest
import java.sql.DriverManager
import java.sql.Statement
import java.util.Base64
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin

class LogicTest {
    private fun message(id: String, seq: Long, body: String = id, deleted: Boolean = false, at: Long = seq) =
        Message(id, body, at, deleted = deleted, seq = seq)

    private fun op(n: Long, kind: Kind, id: String, body: String = "") = Op(n, kind, id, body, lane = Lane.Text, created_at = 100 + n)

    @Test
    fun `a row that is gone folds up where it was`() {
        fun rows(before: String, now: String) = withGone(before.toList(), now.toList()) { it }.joinToString("")
        assertEquals("abc", rows("abc", "ac"))
        assertEquals("abc", rows("abc", "a"))
        assertEquals("ab", rows("ab", ""))
        assertEquals("xabc", rows("abc", "xabc"))
        assertEquals("ba", rows("ab", "ba"))
    }

    @Test
    fun mergeKeepsTheNewestVersion() {
        val have = listOf(message("a", 1), message("b", 2))
        assertEquals(have, merge(have, listOf(message("a", 1, "stale")), 0))
        assertEquals("new", merge(have, listOf(message("a", 3, "new", at = 1)), 0).first().body)
        assertEquals(listOf("b"), merge(have, listOf(message("a", 3, deleted = true)), 0).map { it.id })
        // Not in the window: only a message newer than its start is added.
        assertEquals(listOf("a", "b"), merge(have, listOf(message("old", 9, at = 0)), 1).map { it.id })
        assertEquals(listOf("a", "b", "c"), merge(have, listOf(message("c", 3)), 1).map { it.id })
        // After a jump far back, what is new belongs behind notes that aren't loaded.
        assertEquals(listOf("a", "b"), merge(have, listOf(message("c", 3)), 1, 2).map { it.id })
    }

    @Test
    fun overlayShowsUnsentChanges() {
        val have = listOf(message("a", 1), message("b", 2))
        val shown = overlay(
            have,
            listOf(op(1, Kind.Create, "c", "first"), op(2, Kind.Edit, "a", "edited"), op(3, Kind.Delete, "b"), op(4, Kind.Edit, "c", "second")),
        )
        assertEquals(listOf("a" to "edited", "c" to "second"), shown.map { it.id to it.body })
        // The preview belongs to the link that was there before.
        val link = message("a", 1).copy(preview = Preview("A"))
        assertEquals(null, overlay(listOf(link), listOf(op(1, Kind.Edit, "a", "edited"))).single().preview)
        // Saved by the server, and still in the outbox for a moment: shown once.
        assertEquals(listOf("a", "b"), overlay(have, listOf(op(1, Kind.Create, "b"))).map { it.id })
    }

    @Test
    fun remindersRingOnceAndNotTooLate() {
        fun note(id: String, at: Long?) = message(id, 1).copy(remind_at = at)
        val notes = listOf(note("none", null), note("old", 10), note("missed", 60), note("rung", 70), note("now", 100), note("next", 150), note("later", 200))
        val (due, next) = due(notes, 100, 50) { if (it == "rung") 70L else if (it == "now") 60L else null }
        assertEquals(listOf("missed", "now"), due.map { it.id })
        assertEquals(150L, next)
        assertEquals(emptyList<Message>() to null, due(notes.take(2), 100, 50) { null })

        // Unsent reminders count too, also of notes that are not sent yet. An edit keeps the reminder.
        fun remind(n: Long, id: String, at: Long?) = op(n, Kind.Remind, id).copy(remind_at = at)
        val ops = listOf(remind(1, "missed", null), op(2, Kind.Edit, "now", "edited"), op(3, Kind.Create, "new", "text"), remind(4, "new", 120), remind(5, "next", 170))
        val shown = overlay(notes, ops).associateBy { it.id }
        assertEquals(listOf(null, 100L, 120L, 170L), listOf("missed", "now", "new", "next").map { shown.getValue(it).remind_at })
        assertEquals("edited" to "text", shown.getValue("now").body to shown.getValue("new").body)
        assertEquals(null, shown.getValue("next").edited_at)
    }

    @Test
    fun waitingNotesGoOutTogether() {
        fun next(vararg ops: Op, lane: Lane = Lane.Text, most: Int = 200) = next(ops.toList(), lane, most).map { it.n }
        val a = op(1, Kind.Create, "a")
        val b = op(2, Kind.Edit, "a")
        val c = op(3, Kind.Create, "c")
        assertEquals(emptyList<Long>(), next())
        assertEquals(listOf(1L, 3L), next(a, b, c))
        assertEquals(listOf(1L), next(a, b, c, most = 1))
        assertEquals(listOf(2L), next(b, c))
        assertEquals(listOf(3L), next(a.copy(error = "refused"), b, c)) // what was refused holds up its own changes only
        assertEquals(listOf(1L), next(a, c.copy(lane = Lane.Upload)))
        // What is written while old notes move goes first, but its changes don't.
        val moved = listOf(a.copy(moved = true), op(2, Kind.Remind, "a"), op(3, Kind.Create, "b").copy(moved = true))
        assertEquals(listOf(5L, 1L, 3L), next(*moved.toTypedArray(), op(4, Kind.Edit, "x"), op(5, Kind.Create, "new")))
        assertEquals(listOf(2L), next(moved[1], moved[2], op(4, Kind.Edit, "x")))
    }

    @Test
    fun everyNoteOfARequestHasItsOwnAnswer() {
        val notes = Notes(newKey())
        val ops = listOf("new", "known", "gone", "full", "late").mapIndexed { i, id -> op(i + 1L, Kind.Create, id, "text of $id") }
        val said = json.decodeFromString<Answers>("""{"messages":[{"id":"new","created_at":5,"seq":7},{"id":"known","data":"${notes.seal("known", Content("edited since"))}","created_at":4,"edited_at":6,"seq":3},
            {"id":"gone","created_at":3,"deleted":true,"seq":4},{"id":"full","status":507,"error":"Full","full":true,"need":9},{"id":"late","status":429,"error":"Later","kind":"changes","until":${Long.MAX_VALUE}}]}""")
        val (answers, saved) = answers(ops, ops.map { Content(it.body) }, said.messages, notes, true)
        assertEquals(ops, answers.map { it.first })
        assertEquals(listOf(null, null, null, 507, 429), answers.map { (it.second as ApiException?)?.status })
        assertEquals("Full" to 9L, (answers[3].second as ApiException).run { message to extra.need })
        assertTrue((answers[4].second as ApiException).rest!! > 0)
        // The server doesn't send back what it was just given.
        assertEquals(listOf(Message("new", "text of new", 5, seq = 7), Message("known", "edited since", 4, 6, seq = 3), Message("gone", "", 3, deleted = true, seq = 4)), saved)
    }

    @Test
    fun anAnswerWithoutDataMeansSaved() {
        val notes = Notes(newKey())
        val mine = Content("mine", remind_at = 9)
        fun answer(more: String) = json.decodeFromString<WireMessage>("""{"id":"a","created_at":1,"seq":5$more}""")
        assertTrue(answer("").stored)
        assertEquals(Message("a", "mine", 1, 2, seq = 5, remind_at = 9), answer(""","edited_at":2,"linked":{"id":"a","version":3,"seq":5}""").open(notes, mine))
        val newer = answer(""","data":"${notes.seal("a", Content("theirs"))}"""")
        assertEquals(false to "theirs", newer.stored to newer.open(notes, mine).body)
        val gone = answer(""","deleted":true""")
        assertEquals(false to "", gone.stored to gone.open(notes, mine).body)
        // The first thing that the socket says.
        val first = json.decodeFromString<Batch>("""{"messages":[],"cursor":4,"reset":false,"more":false,"me":{"id":1,"name":"a","plan":"plus"},"push":true,"lists":[]}""")
        assertEquals(listOf(emptyList<WireMessage>(), "plus", true, emptyList<Linked>()), first.run { listOf(messages, me?.plan, push, lists) })
    }

    @Test
    fun linksFromNewerAppsAreListedToo() {
        val links = json.decodeFromString<List<Link>>("""[{"token":"a","kind":"several","message_id":"1","file_id":null,"created_at":1,"more":[]},{"token":"b","kind":"poll","message_id":"2","created_at":1}]""")
        assertEquals(listOf(null, Target.poll), links.map { it.target })
    }

    @Test
    fun onlyChangedCopiesAreAnnounced() {
        val all = listOf(Linked("a", 1, 5), Linked("b", 1, 6))
        assertEquals(listOf(Linked("b", 1, 6), Linked("a", 2, 0), Linked("c", 1, 7)), all.with(listOf(Linked("a", 2, 0), Linked("c", 1, 7))))
        assertEquals(listOf(Linked("b", 1, 6)), all.with(listOf(Linked("a", 0, 0))))
    }

    /** With the tables that the older versions have made. No note or unsent change may get lost, because a phone without an account has the only copy. */
    @Test
    fun theDatabaseOfOlderVersionsIsKept() {
        val before = listOf(
            "CREATE TABLE message (id TEXT PRIMARY KEY, created_at INTEGER NOT NULL, seq INTEGER NOT NULL, deleted INTEGER NOT NULL, json TEXT NOT NULL) WITHOUT ROWID",
            "CREATE INDEX message_order ON message(created_at) WHERE deleted = 0",
            "CREATE TABLE outbox (n INTEGER PRIMARY KEY, json TEXT NOT NULL)",
            "CREATE TABLE meta (key TEXT PRIMARY KEY, value INTEGER NOT NULL) WITHOUT ROWID",
            "ALTER TABLE message ADD COLUMN remind_at INTEGER",
            "CREATE INDEX message_remind ON message(remind_at) WHERE remind_at IS NOT NULL",
        )
        val search = listOf("CREATE TABLE search (id TEXT PRIMARY KEY, words TEXT NOT NULL) WITHOUT ROWID", "INSERT INTO search VALUES ('a', ' a')")
        fun Statement.rows(query: String) = executeQuery(query).use { r -> buildList { while (r.next()) add((1..r.metaData.columnCount).map(r::getString)) } }
        fun Statement.columns(table: String) = rows("SELECT name, type FROM pragma_table_info('$table')")
        fun open() = DriverManager.getConnection("jdbc:sqlite::memory:")
        val a = message("a", 1, "# Title\n\ntext").copy(remind_at = 50)
        val unsent = op(1, Kind.Create, "b", "unsent")
        for (old in listOf(before, before + search)) open().use { db ->
            db.createStatement().run {
                old.forEach(::execute)
                execute("INSERT INTO message VALUES ('a', 1, 1, 0, '${json.encodeToString(a)}', 50)")
                execute("INSERT INTO outbox VALUES (1, '${json.encodeToString(unsent)}')")
                execute("INSERT INTO meta VALUES ('cursor', 7)")
                (UPGRADE + PINS + ARCHIVE).forEach(::execute)
                assertEquals(a, json.decodeFromString<Message>(rows("SELECT json FROM message WHERE id = 'a' AND remind_at = 50 AND kind IS NULL").single().single()))
                assertEquals(unsent, json.decodeFromString<Op>(rows("SELECT json FROM outbox").single().single()))
                assertEquals(listOf(listOf("cursor", "7"), listOf("unindexed", "1")), rows("SELECT * FROM meta ORDER BY key"))
                open().use { new ->
                    val fresh = new.createStatement()
                    SCHEMA.forEach(fresh::execute)
                    for (table in listOf("message", "outbox", "meta", "search")) assertEquals(fresh.columns(table), columns(table))
                    val indexes = "SELECT name FROM sqlite_master WHERE type = 'index' ORDER BY name"
                    assertEquals(fresh.rows(indexes), rows(indexes))
                }
            }
            // A newer version replaces the old one, and an older one changes nothing.
            fun save(m: Message) = db.prepareStatement(SAVE).run {
                listOf(m.id, m.created_at, m.seq, if (m.deleted) 1 else 0, json.encodeToString(m), m.remind_at, kind(m), m.pinned_at, m.archived_at).forEachIndexed { i, v -> setObject(i + 1, v) }
                executeUpdate()
            }
            assertEquals(listOf(0, 1, 0, 1), listOf(a.copy(body = "same"), a.copy(seq = 3), a.copy(seq = 2), message("c", 1)).map(::save))
            assertEquals(listOf(listOf("a", "3", "1"), listOf("c", "1", null)), db.createStatement().rows("SELECT id, seq, kind FROM message ORDER BY id"))
        }
    }

    /** The expected values come from the JavaScript library that the web app uses. */
    @Test
    fun notesMoveToAServerWithTheirTimes() {
        val photo = message("photo", 2, at = 20).copy(files = listOf(FileInfo("f", "a.jpg", "image/jpeg", 1)), remind_at = 2000, pinned_at = 30)
        val ops = movedOps(listOf(message("a", 5, at = 10).copy(remind_at = 900), photo, message("gone", 1, deleted = true)), now = 1000, n = 7)
        assertEquals(listOf(7L, 8L, 9L, 10L), ops.map { it.n })
        assertEquals(listOf("a" to Kind.Create, "photo" to Kind.Create, "photo" to Kind.Remind, "photo" to Kind.Pin), ops.map { it.id to it.kind })
        assertEquals(listOf(10L, 20L), ops.filter { it.moved }.map { it.created_at })
        assertEquals(listOf(Lane.Text, Lane.Upload, Lane.Upload, Lane.Upload), ops.map { it.lane })
        // They stand where they belong, also between newer notes that are on the server already.
        assertEquals(listOf("a", "server", "photo"), overlay(listOf(message("server", 1, at = 15)), ops).map { it.id })
        assertEquals(listOf(null, null, 2000L), overlay(listOf(message("server", 1, at = 15)), ops).map { it.remind_at })
        assertEquals(listOf("photo"), pinned(emptyList(), ops).map { it.id })
    }

    @Test
    fun pinsAreShownBeforeTheyAreSaved() {
        val notes = listOf(message("a", 1).copy(pinned_at = 5, remind_at = 9), message("b", 2), message("c", 3).copy(pinned_at = 7), message("d", 4, deleted = true).copy(pinned_at = 8))
        assertEquals(listOf("c", "a"), pinned(notes, emptyList()).map { it.id })
        val ops = listOf(op(1, Kind.Pin, "b").copy(pinned_at = 10), op(2, Kind.Pin, "c"), op(3, Kind.Edit, "a", "new"))
        assertEquals(listOf("b" to "b", "a" to "new"), pinned(notes, ops).map { it.id to it.body })
        assertEquals(9L, pinned(notes, listOf(op(1, Kind.Pin, "a").copy(pinned_at = 11))).first().remind_at)
        assertEquals(listOf("c"), pinned(notes, listOf(op(1, Kind.Delete, "a"))).map { it.id })
        assertEquals(listOf("a"), pinned(notes, listOf(op(1, Kind.Archive, "c").copy(archived_at = 12))).map { it.id })
    }

    @Test
    fun theArchiveIsPartOfTheNote() {
        fun archive(n: Long, id: String, at: Long?) = op(n, Kind.Archive, id).copy(archived_at = at)
        val notes = listOf(message("a", 1), message("b", 2).copy(archived_at = 5, remind_at = 9))
        val ops = listOf(archive(1, "a", 7), op(2, Kind.Edit, "a", "edited"), archive(3, "b", 8), archive(4, "b", null), op(5, Kind.Create, "c"), archive(6, "c", 9))
        assertEquals(listOf(7L, null, 9L), overlay(notes, ops).map { it.archived_at })
        assertEquals(listOf("edited", 9L), overlay(notes, ops).let { listOf(it[0].body, it[1].remind_at) })
        // It comes along to a server.
        val moved = movedOps(notes, now = 100, n = 1)
        assertEquals(listOf(Kind.Create, Kind.Create, Kind.Archive), moved.map { it.kind })
        assertEquals(listOf(null, 5L), overlay(emptyList(), moved).map { it.archived_at })
    }

    @Test
    fun blurHashesMatchTheWebApp() {
        fun pixels(alpha: (Int) -> Int) = IntArray(40 * 24) {
            val x = it % 40
            val y = it / 40
            alpha(x) shl 24 or (x * 6 shl 16) or (y * 10 shl 8) or (x * y % 256)
        }
        fun hash(pixels: IntArray) = Base64.getEncoder().encodeToString(ThumbHash.encode(40, 24, pixels))
        assertEquals("mwgOHJhgdndwiIiGiIbyow/3hw==", hash(pixels { 255 }))
        assertEquals("oFiGE4w3o4egiIbxwj/7dHB3iIiHiHc=", hash(pixels { it * 6 }))
        val image = ThumbHash.decode(Base64.getDecoder().decode("mwgOHJhgdndwiIiGiIbyow/3hw=="))
        assertEquals(32 to 18, image.width to image.height)
        assertEquals(255 shl 24 or (0 shl 16) or (3 shl 8) or 0, image.argb.first())
        assertEquals(255 shl 24 or (242 shl 16) or (246 shl 8) or 113, image.argb.last())
    }

    @Test
    fun textRules() {
        assertEquals("https://a.b/c", trimLink("https://a.b/c)."))
        assertEquals("https://a.b/x_(y)", trimLink("https://a.b/x_(y)"))
        assertEquals("https://a.b/?x[]=1&y[1]", trimLink("https://a.b/?x[]=1&y[1]"))
        for (s in listOf("”", "“", "«", "».", "’", "]", "…", "”).")) assertEquals(s, "https://a.b/c", trimLink("https://a.b/c$s"))
        assertEquals(listOf("https://a.b/c", "https://a.b/D", "https://Www.a.b"), listOf("Https://a.b/c", "HTTPS://a.b/D", "Www.a.b").map(::href))
        for (s in listOf("Awww... that is cute", "ewwww.gross", "www...", "https://… or http://...", "(https://)")) assertEquals(s, emptyList<IntRange>(), address.each(s).toList())
        val link = "https://shop.example.com/customers/2026/december/orders/invoice-4711.pdf"
        assertEquals("…rs/2026/december/orders/invoice-4711.pdf for the tax", excerpt("$link for the tax", "invoice"))
        assertEquals("…many words before the invoice", excerpt("some of the many words before the invoice", "invoice"))
        for (s in listOf("👍", "❤️ 🎉", "👨‍👩‍👧", "🇸🇰")) assertTrue(s, isBigEmoji(s))
        for (s in listOf("", "ok 👍", "1", "👍👍👍👍", "…", "->")) assertFalse(s, isBigEmoji(s))
    }

    @Test
    fun onlyASingleLinkGetsAPreview() {
        assertEquals("https://a.b/c?d=e#f", onlyLink(" https://a.b/c?d=e#f\n"))
        assertEquals("https://www.a.b", onlyLink("www.a.b"))
        assertEquals("https://a.b", onlyLink("Https://a.b"))
        for (s in listOf("", "hello", "see https://a.b", "https://a.b https://c.d", "https://a.b\nnote", "ftp://a.b", "`https://a.b`", "https://a.b.")) assertEquals(s, null, onlyLink(s))
    }

    /** The same pages as in desktop/src/preview.rs. */
    @Test
    fun theHeadOfAPageIsRead() {
        fun page(html: String) = readHead(html) { it.replace("&quot;", "\"").replace("&amp;", "&") }?.run { "$title|$description" }
        assertEquals("Žltý kôň &|", page("<html><TITLE lang=sk>Žltý\n  kôň &amp;</Title>"))
        assertEquals(
            "It\"s > \"it\"|Long one",
            page(
                """<!-- <title>no</title> --><script>"<title>no</title><meta name=description content=no>"</script>
                <title>Plain</title><meta charset=utf-8><meta content='It&quot;s > "it"' property="og:title"/>
                <META NAME=description CONTENT=short><meta property=og:description content="Long one"><body><title>no</title>""",
            ),
        )
        assertEquals("Same|", page("<title>Same</title><meta name=description content=Same>"))
        for (s in listOf("", "<", "<meta", "<meta =", "<meta content=\"ž", "<title>ž", "<title", "<!--", "<title>\ufffd</title>", "<title> </title>")) assertEquals(s, null, page(s))
        assertEquals(201, readHead("<title>${"ž".repeat(300)}</title>") { it }!!.title.length)
        assertEquals("Big|", page("<script>${"x<y'\"".repeat(200_000)}</script><title>Big</title>"))
    }

    @Test
    fun privateAddressesAreRefused() {
        for (ip in listOf("127.0.0.1", "10.1.2.3", "192.168.1.1", "172.17.0.1", "169.254.169.254", "100.100.1.1", "0.0.0.0", "255.255.255.255", "::1", "::", "fd00::1", "fe80::1", "::ffff:127.0.0.1", "64:ff9b::7f00:1", "2002:7f00:1::")) {
            assertFalse(ip, isPublic(InetAddress.getByName(ip)))
        }
        for (ip in listOf("1.1.1.1", "100.128.0.1", "2606:4700:4700::1111")) assertTrue(ip, isPublic(InetAddress.getByName(ip)))
    }

    /** The same values as in web/tests/crypto.spec.ts. */
    @Test
    fun encryptionMatchesTheWebApp() = runBlocking {
        val key = "07".repeat(32)
        val k = fromPassword("00112233445566778899aabbccddeeff", " Me", "password1")
        assertEquals("3cd67768c8a005a40614344513667b554c7226eaceae78c3a82987aded4274c4", k.auth)
        assertEquals(key, unwrapKey(k.wrap, "dLpU/o5KHxF9OBGqTry9fPkznE5NzaQhvdR+luo6I8lxxFD6W1ti+l4v6yBA+vK7lyMGgtJfg/6W6w1T"))
        assertEquals(null, unwrapKey(ByteArray(32), wrapKey(k.wrap, key)))

        val id = "00000000-0000-7000-8000-000000000001"
        val note = "CyXmIsvqOfFkF5oQz30ZcnXZcNsW9IG4CNus2gfyC4EkGw7W6QCadindULPs9nIYOF/fubso9bkuvTi1yb3hd5LHoQ=="
        assertEquals(Content("Žltý kôň 🐎"), Notes(key).open(id, note))
        assertEquals(Content("x"), Notes(key).run { open(id, seal(id, Content("x"))) })
        assertEquals(null, Notes(key).open("another", note))

        val data = ByteArray(150_000) { (it % 251).toByte() }
        fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).toHexString()
        val sealed = data.asList().chunked(FRAME).flatMapIndexed { i, frame -> sealFrame(key, 0, i.toLong(), frame.toByteArray()).asList() }.toByteArray()
        assertEquals(sealedSize(150_000), sealed.size.toLong())
        assertEquals("c74b51dc2e9c9501456dd003770d8dab3b8945c4c5717e387ad673d4b1b2ae53", sha256(sealed))
        assertEquals("d86fbbebeeb2678cc1c585b8bee1cb69d32666fe53fe2cb27b16516c8c431194", sha256(sealFrame(key, 1, 0, data.copyOf(100))))

        fun open(from: Long, to: Long, sealed: ByteArray) =
            OpenedFile(Buffer().write(sealed, (from / FRAME * SEALED_FRAME).toInt(), sealed.size - (from / FRAME * SEALED_FRAME).toInt()), key, 150_000, from, to).buffer().readByteArray()
        for ((from, to) in listOf(0L to 150_000L, 0L to 2L, 65_535L to 65_537L, 65_536L to 131_072L, 149_999L to 150_000L)) {
            assertArrayEquals(data.copyOfRange(from.toInt(), to.toInt()), open(from, to, sealed))
        }
        assertThrows(IOException::class.java) { open(0, 150_000, sealed.copyOf(2 * SEALED_FRAME)) } // the last piece is missing
        assertThrows(IOException::class.java) { open(0, 10, sealed.copyOfRange(SEALED_FRAME, sealed.size)) }
        Unit
    }

    @Test
    fun searchIgnoresAccents() {
        assertTrue(matcher("  zlt KO ")(searchable("Žltý kôň")))
        assertTrue(matcher("fakt")(searchable("text\nFaktúra 2026.pdf")))
        assertFalse(matcher("ltý")(searchable("Žltý kôň")))
        assertFalse(matcher("\"*()")(searchable("anything")))
    }

    /** The same cases as in web/tests/crypto.spec.ts. */
    @Test
    fun searchKnowsStrokesLanguagesWithoutSpacesAndEmoji() {
        fun found(text: String, query: String) = if (matcher(query)(searchable(text))) matches(text, query).map(text::substring).toList() else null
        assertEquals(listOf("złoty"), found("100 złoty", "zloty"))
        assertEquals(listOf("Tromsø"), found("Trip to Tromsø", "tromso"))
        assertEquals(listOf("Đà", "Nẵng"), found("Đà Nẵng hotel", "da nang"))
        assertEquals(listOf("会议", "会议"), found("明天会议，会议室", "会议"))
        assertEquals(listOf("iPhone"), found("新しいiPhoneの箱", "iphone"))
        assertEquals(listOf("しいiPh"), found("新しいiPhoneの箱", "しいiph"))
        assertEquals(listOf("🎂", "Eva", "🇸🇰"), found("cake🎂 for Eva 🇸🇰", "🎂 eva 🇸🇰"))
        assertEquals(listOf("👍"), found("👍🏽", "👍"))
        assertEquals(listOf("각"), found("각", "가"))
        for ((text, query) in listOf("no cake" to "🎂", "smartphone" to "phone", "议会" to "会议")) assertEquals(query, null, found(text, query))
    }

    @Test
    fun bareAddresses() {
        for (a in listOf("192.168.1.20:8080", "nas", "nas:8080", "nas.local:8080", "[fd00::1]:8080", "notes.home.arpa")) assertEquals("http://$a", withScheme("$a/"))
        for (a in listOf("notes.example.com", "notes.example.com:8443", "example.com/local", "192.168.1.20.example.com")) assertEquals("https://$a", withScheme(" $a"))
        for (a in listOf("http://notes.example.com", "HTTPS://nas")) assertEquals(a, withScheme(a))
    }

    @Test
    fun matchesAreHighlighted() {
        fun found(text: String, query: String) = matches(text, query).map(text::substring).toList()
        assertEquals(listOf("IBAN", "iban"), found("IBANs, liban a iban", "iban"))
        assertEquals(listOf("Môj", "kôň"), found("Môj žltý kôň", "kon MOJ"))
        assertEquals(listOf("Mo\u0302j"), found("Mo\u0302j", "moj"))
        assertEquals(emptyList<String>(), found("anything", " ()"))
        val long = message("a", 1, "filler ".repeat(30) + "the iban\nis here")
        assertTrue("${line(long, "iban")}".startsWith("…filler "))
        assertTrue("${line(long, "iban")}".endsWith("the iban is here"))
        assertEquals("short iban", "${line(message("a", 1, "short iban"), "iban")}")
    }

    @Test
    fun refusalsSayWhatToDo() {
        val full = refusal(507, """{"error":"Your space is full","full":true,"need":70}""", true)
        assertEquals("Your space is full" to 70L, full.message to full.extra.need)
        // Cloudflare's own page when the service has used up its day, which ends at midnight in UTC.
        val busy = refusal(429, "<title>Error 1027</title>", true, now = 90_000_000)
        assertEquals("service" to 172_800_000L, busy.extra.kind to busy.extra.until)
        // Your own server has no such day.
        assertEquals(null, refusal(429, "<title>Error 1027</title>", false).extra.kind)
        assertEquals("The server answered with error 502", refusal(502, "<html>", true).message)
    }

    @Test
    fun limitsAreSaidInTheRightPeriod() {
        assertEquals("You're on a roll today! About 100 more notes will sync, the rest after 2:00.", limitText("changes", 100, "2:00", false, 0))
        assertEquals("Enough uploads for one month. The remaining 3 files go out by themselves after 1 May.", limitText("uploads", 0, "1 May", true, 3))
        assertEquals("Enough uploads for one day. The rest goes out by itself after 2:00.", limitText("uploads", 0, "2:00", false, 1))
    }

    @Test
    fun monthsAreShort() {
        fun at(year: Int, month: Int) = java.util.GregorianCalendar(year, month - 1, 15).timeInMillis
        assertEquals("March 2025", months(at(2025, 3), at(2025, 3)))
        assertEquals("March to May 2025", months(at(2025, 3), at(2025, 5)))
        assertEquals("November 2024 to May 2025", months(at(2024, 11), at(2025, 5)))
    }

    @Test
    fun onlyFilesThatDidNotFitAreWaiting() {
        val files = listOf(FileInfo("sent", "a", "text/plain", 10), FileInfo("big", "b", "text/plain", 5000), FileInfo("next", "c", "text/plain", 20))
        val stuck = op(1, Kind.Create, "n").copy(files = files, need = sealedSize(5000))
        assertEquals(listOf("big", "next"), waitingFiles(listOf(stuck, op(2, Kind.Create, "m"))).map { it.id })
    }

    @Test
    fun waveOfAMemoKeepsItsLoudestMoments() {
        val levels = MutableList(960) { .1 }.apply { this[25] = .5 }
        val wave = shrink(levels)
        assertEquals(BARS, wave.size)
        assertEquals(.5, wave[1], .001)
        assertEquals(.1, wave[0], .001)
        assertEquals(BARS, shrink(emptyList()).size)
        assertEquals(BARS, shrink(listOf(1.0)).size)
    }

    @Test
    fun placesAreReadLikeOnTheWeb() {
        val pin = Place(48.14861, 17.1077, 12.0)
        assertEquals("geo:48.14861,17.10770;u=12", formatPlace(pin))
        assertEquals(pin, parsePlace("geo:48.14861,17.10770;u=12"))
        val live = Place(-0.5, -179.99999, null, 1_800_000_000_000, 1_700_000_000_000)
        assertEquals("geo:-0.50000,-179.99999;live=1800000000000;at=1700000000000", formatPlace(live))
        assertEquals(live, parsePlace(formatPlace(live)))
        assertEquals("geo:1.00000,2.00000;u=13", formatPlace(Place(1.0, 2.0, 12.01)))
        for (bad in listOf("", "geo:", "geo:91,0", "geo:0,181", "geo:1,2 and more", " geo:1,2", "geo:1,2;u=-1", "geo:1e3,2", "geo:1,2;live=1;at=2", "geo:1,2\n", "geo:\u0661,2")) assertEquals(bad, null, parsePlace(bad))
        assertEquals("Location 1.00000, 2.00000", readable("geo:1,2"))
        assertEquals("Live location -0.50000, -179.99999", readable(formatPlace(live)))
        assertEquals("a note", readable("a note"))
    }

    @Test
    fun noiseIsNotAMove() {
        val here = Place(48.14861, 17.1077, 12.0)
        assertEquals(111.2, distance(here, here.copy(lat = here.lat + .001)), .1)
        assertEquals(2.2, distance(Place(0.0, 179.99999), Place(0.0, -179.99999)), .1)
        assertFalse(moved(here, here.copy(lat = here.lat + .0001))) // 11 m, but it can be 12 m off
        assertTrue(moved(here, here.copy(lat = here.lat + .0002)))
        assertFalse(moved(here, here.copy(lat = here.lat + .0002, acc = 50.0)))
        assertFalse(moved(here.copy(acc = 1.0), here.copy(lat = here.lat + .00005, acc = 1.0)))
    }

    @Test
    fun quietEditsNeverReplaceWhatSomebodyWrote() {
        val live = "geo:1.00000,2.00000;live=1800000000000;at=1700000000000"
        fun quiet(body: String) = op(1, Kind.Edit, "a", body).copy(quiet = true)
        assertEquals("text", written("", quiet("text")))
        assertEquals("mine", written("mine", quiet("text")))
        assertEquals("geo:1,2", written("geo:1,2", quiet("text")))
        assertEquals("end", written(live, quiet("end")))
        assertEquals("new", written("mine", op(1, Kind.Edit, "a", "new")))
        assertEquals("one!\n\n  two\nthree", written("one\n\n  two\nthree", op(1, Kind.Edit, "a", "one!\n\n  two").copy(base = "one\n\n  two")))
        assertEquals("mine", written("mine", op(1, Kind.Delete, "a")))
        val shown = overlay(listOf(message("a", 1, "")), listOf(quiet("text"))).single()
        assertEquals("text" to null, shown.body to shown.edited_at)
    }

    @Test
    fun positionsAreSealedLikeOnTheWeb() {
        val key = shareKey("07".repeat(32), "00000000-0000-7000-8000-000000000001")
        assertEquals("ea20dc98c18f06c76d127cc118611012adbf6946b03d851ebd81a0110d8b9556", key)
        val notes = Notes(key)
        val a = Place(1.0, 2.0, null, 1_800_000_000_000, 1_700_000_000_000)
        val b = Place(-48.14861, -117.1077, 12.0, 1_800_000_000_000, 1_700_000_010_000)
        assertEquals(notes.sealPosition(a).length, notes.sealPosition(b).length)
        assertEquals(b, notes.openPosition(notes.sealPosition(b), a))
        // A server can't show an old place again, or one of another note.
        assertEquals(null, notes.openPosition(notes.sealPosition(a), b))
        assertEquals(null, Notes(newKey()).openPosition(notes.sealPosition(b), null))
        assertEquals(null, notes.openPosition("nonsense", null))
    }

    @Test
    fun aMapHasTheTilesAroundThePlace() {
        val t = tiles(Place(48.1439, 17.1097, 14.0), 320f, 180f)
        assertTrue(t.any { it.z == 13 && it.x == 4485 && it.y == 2842 })
        // Together they cover all of it.
        assertTrue(t.minOf { it.left } <= -160 && t.maxOf { it.left } + Tiles.SIZE >= 160 && t.minOf { it.top } <= -90 && t.maxOf { it.top } + Tiles.SIZE >= 90)
        // At the edge of the world the other side follows, and there is nothing above the pole.
        assertTrue(tiles(Place(0.0, 180.0), 320f, 180f).map { it.x }.containsAll(listOf(0, 8191)))
        assertTrue(tiles(Place(90.0, 0.0), 320f, 180f).all { it.y >= 0 })
        assertEquals(0, zoom(Place(0.0, 0.0, 9_000_000.0)))
    }

    /** The same cases are in the web tests. */
    @Test
    fun thePinIsMovedByPixels() {
        val at = Place(48.14861, 17.1077, 12.0)
        val near = shift(at, 100f, 50f, 13)
        assertEquals("geo:48.14718,17.11199", formatPlace(near))
        assertEquals("geo:48.14861,17.10770", formatPlace(shift(near, -100f, -50f, 13)))
        assertEquals(-90.1, shift(Place(0.0, 179.9), 1024f, 0f, 2).lon, 1e-9) // over the date line
        assertEquals(85.0, shift(at, 0f, -99_999f, 0).lat, 0.0)
    }

    /** The same tile is in the web tests. */
    @Test
    fun aTileOfTheMapIsRead() {
        val tile = "1a300a05776174657212121803220e0900001a804000008040ff3f000f1a05636c61737322070a05726976657228802078021a3d0a05706c616365120f1204000001011801220509802080101a05636c6173731a046e616d6522060a04746f776e22090a07c5bd696c696e612880207802".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val layers = Tiles.read(tile)
        assertEquals(listOf(0f, 0f, 1024f, 0f, 1024f, 1024f, 0f, 1024f, 0f, 0f), layers["water"]!!.single().lines.single().toList())
        val town = layers["place"]!!.single()
        assertEquals("Žilina", town["name"])
        assertEquals(listOf(512f, 256f), town.lines.single().toList())
        // A broken one is refused or read wrong, but nothing else happens.
        for (i in tile.indices) for (byte in listOf(0, 127, -1)) try {
            Tiles.read(tile.copyOf().also { it[i] = byte.toByte() })
        } catch (_: java.io.IOException) {
        }
    }

    @Test
    fun speechUsesTheTableOfTheWebApp() {
        val t = json.decodeFromString<Speech.Table>(java.io.File("../../web/src/lib/speech.json").readText())
        assertEquals(setOf("wasm", "relaxed", "lid", "vad", "para"), t.engine.keys)
        val codes = t.models.flatMap { it.languages.keys }
        assertTrue("sk" in codes)
        assertEquals(codes.distinct(), codes)
        assertTrue((t.engine.values + t.models).all { Regex("[0-9a-f]{64}").matches(it.sha256) && it.size > 0 })
    }

    @Test
    fun longTranscriptsFold() {
        assertEquals(null, folded("word ".repeat(80)))
        val short = folded("word ".repeat(200))!!
        assertTrue(short.length <= FOLD + 1 && short.endsWith("word…"))
    }

    /** The same numbers are in the web tests. */
    @Test
    fun musicIsNotABrick() {
        fun thirds(a: Float, b: Float, c: Float) = vary(List(BARS) { listOf(a, b, c)[it / 16] }).let { listOf(it[0], it[20], it[40]) }
        for ((got, want) in listOf(thirds(.9f, .95f, 1f) to listOf(.48f, .7f, 1f), thirds(0f, .5f, 1f) to listOf(0f, .5f, 1f), thirds(1f, 1f, 1f) to listOf(1f, 1f, 1f), thirds(0f, 0f, 0f) to listOf(0f, 0f, 0f)))
            for (i in 0..2) assertEquals(want[i], got[i], .01f)
    }

    @Test
    fun loudnessFillsTheHeight() {
        val h = heights(List(BARS) { if (it < 16) 1e-3 else if (it < 32) 1e-1 else 0.0 })
        assertEquals(listOf(1 / 3f, 1f, 0f), listOf(h[0], h[20], h[40]).map { Math.round(it * 3) / 3f })
        // A quiet sound looks the same, only one with nothing in it is flat.
        val quiet = heights(List(BARS) { if (it < 16) 1e-7 else if (it < 32) 1e-5 else 0.0 })
        for (i in h.indices) assertEquals(h[i], quiet[i], .001f)
        assertTrue(heights(List(BARS) { 1e-8 }).all { it == 1f })
        assertTrue(heights(List(BARS) { 0.0 }).all { it == 0f })
        // While it's recorded, the loudest moment can be one that isn't shown anymore.
        assertEquals(2 / 3f, heights(listOf(1e-5), 1e-4).single(), .001f)
    }

    /* ---------- Checklists. The same cases as in web/tests/lists.spec.ts ---------- */

    /** "milk, *bread" is a checklist where bread is ticked. "Shopping: milk" has a title. */
    private fun list(short: String): String {
        val title = short.substringBefore(": ", "")
        val items = short.substringAfter(": ").split(", ").map { if (it.startsWith("*")) "- [x] ${it.drop(1)}" else "- [ ] $it" }
        return (listOf(title).filter { it.isNotEmpty() } + items).joinToString("\n")
    }

    @Test
    fun changesOfAChecklistAreMergedByItem() {
        val cases = listOf(
            listOf("two ticks", "a1, b2, c3", "*a1, b2, c3", "a1, b2, *c3", "*a1, b2, *c3"),
            listOf("a tick and a new text", "milk, bread", "*milk, bread", "oat milk, bread", "*oat milk, bread"),
            listOf("a tick and an untick", "*milk, bread", "milk, bread", "*milk, *bread", "milk, *bread"),
            listOf("a move and a tick", "a1, b2, c3", "c3, a1, b2", "a1, *b2, c3", "c3, a1, *b2"),
            listOf("a move and an addition", "a1, b2, c3", "c3, a1, b2", "a1, b2, d4, c3", "c3, a1, b2, d4"),
            listOf("additions at the end", "a1", "a1, mine", "a1, theirs", "a1, mine, theirs"),
            listOf("additions in the middle", "a1, b2", "a1, mine, b2", "a1, b2, theirs", "a1, mine, b2, theirs"),
            listOf("the same addition", "a1", "a1, milk", "a1, bread, *milk", "a1, bread, *milk"),
            listOf("the same item twice", "a1", "a1, milk, milk", "a1, milk", "a1, milk, milk"),
            listOf("a deletion and a tick", "a1, b2", "b2", "*a1, b2", "b2"),
            listOf("a deletion and a new text", "milk, bread", "bread", "oat milk, bread", "oat milk, bread"),
            listOf("a new text and a deletion", "milk, bread", "oat milk, bread", "bread", "oat milk, bread"),
            listOf("two new texts", "milk", "oat milk", "milk 2x", "oat milk"),
            listOf("something else in its place isn't ticked", "milk, bread", "milk, eggs", "milk, *bread", "milk, eggs"),
            listOf("a title and a tick", "Shopping: a1", "Shop: a1", "Shopping: *a1", "Shop: *a1"),
            listOf("everything deleted", "a1, b2", "", "a1, *b2", ""),
            listOf("a list that was empty", "", "milk", "eggs", "milk, eggs"),
        )
        for ((what, base, mine, theirs, result) in cases) {
            val r = list(result)
            assertEquals(what, r, mergeNotes(list(base), list(mine), list(theirs)))
            // The answer of the server got lost, and the same change is sent again.
            assertEquals("$what, repeated", r, mergeNotes(list(base), list(mine), r))
        }
        // A line from an app that doesn't know checklists.
        assertEquals("- [x] a1\ncall mum", mergeNotes("- [ ] a1", "- [x] a1", "- [ ] a1\ncall mum"))
        val change = op(1, Kind.Edit, "a", list("*a1, b2")).copy(quiet = true, base = list("a1, b2"))
        assertEquals(list("*a1, *b2"), written(list("a1, *b2"), change))
        // Two changes that wait here don't mark it as edited.
        val shown = overlay(listOf(message("a", 1, list("a1, b2, *c3"))), listOf(change, change.copy(n = 2, body = list("*a1, *b2"), base = list("*a1, b2")))).single()
        assertEquals(list("*a1, *b2, *c3") to null, shown.body to shown.edited_at)
    }

    @Test
    fun whateverPeopleDoAtOnceEverybodyEndsWithTheSameChecklist() {
        val random = kotlin.random.Random(7)
        var added = 0
        fun change(body: String): String {
            val rows = parseList(body)!!.rows.toMutableList()
            val at = random.nextInt(rows.size)
            when (random.nextInt(6)) {
                0, 1 -> rows[at] = rows[at].copy(done = rows[at].done != true)
                2 -> rows.add(at, Entry("new ${++added}"))
                3 -> rows.add(Entry("last ${++added}"))
                4 -> if (rows.size > 2) rows.removeAt(at)
                else -> random.nextInt(rows.size).let { to -> rows.add(to, rows.removeAt(at)) }
            }
            return formatList(Checklist("", rows))
        }
        fun texts(s: String) = parseList(s)!!.rows.map { it.text }
        repeat(3000) {
            val base = list("milk, *bread, eggs, two apples, coffee")
            var note = base
            var copy = base
            repeat(random.nextInt(1, 5)) { note = change(note) }
            repeat(random.nextInt(1, 5)) { copy = change(copy) }
            val both = mergeNotes(base, note, copy)
            // The note is saved and then the app is closed, so another device does it again.
            assertEquals(both.lines().sorted(), mergeNotes(base, both, copy).lines().sorted())
            assertEquals(texts(both).distinct(), texts(both))
            for (t in texts(note) + texts(copy)) if (t.startsWith("new") || t.startsWith("last")) assertTrue(t, t in texts(both))
        }
    }

    @Test
    fun aChecklistIsANoteThatOtherAppsCanRead() {
        val body = "Shopping\n- [ ] milk\n- [x] bread"
        assertEquals(Checklist("Shopping", listOf(Entry("milk", false), Entry("bread", true))), parseList(body))
        assertEquals(body, formatList(parseList(body)!!))
        assertEquals("Shopping\nmilk\nbread", readable(body))
        assertEquals(Entry("call mum", null), parseList("Shopping\ncall mum\n- [ ] milk")!!.rows[0])
        assertEquals(listOf(Entry("")), parseList("- [ ]")!!.rows)
        for (other in listOf("", "milk", "- milk\n- bread", "[x] milk", "a\nb\nc\nd\n- [ ] milk", "geo:1,2")) assertEquals(other, null, parseList(other))
        assertEquals("- [ ] ", formatList(tidy(Checklist(" ", listOf(Entry(" ", true))))))
        assertEquals("- [ ] ", EMPTY_LIST)
        assertEquals(listOf(Entry("a", true)), tidy(Checklist("", listOf(Entry("a ", true), Entry("")))).rows)
    }

    @Test
    fun ticksStayWithTheirLines() {
        fun rows(short: String) = short.split(",").map { Entry(it.removePrefix("*"), it.startsWith("*")) }
        val cases = listOf(
            listOf("*milk,bread", "milk,,bread", "*milk,,bread"), // Enter at the end
            listOf("*milk,bread", ",milk,bread", ",*milk,bread"), // at the start
            listOf("*milk,bread", "mi,lk,bread", "*mi,lk,bread"), // and in the middle
            listOf("*milk,bread", "milkbread", "*milkbread"),
            listOf("milk,*bread", "milk x,bread", "milk x,*bread"),
            listOf("a,*b,c", "a,c", "a,c"),
            listOf("a,*b", "a,x,y,b", "a,x,y,*b"),
            listOf("*a", "", ""),
        )
        for ((before, now, after) in cases) assertEquals("$before > $now", rows(after), retick(rows(before), now.split(",")))
        val lines = pasted("- [x] milk\n* bread\n• eggs\n☑ tea\n[ ] 2 apples\n-5 °C\n")
        assertEquals(listOf("*milk", "bread", "eggs", "*tea", "2 apples", "-5 °C"), lines.map { (if (it.done == true) "*" else "") + it.text })
        // Pages and others have a line break of their own inside of a paragraph.
        val soft = pasted("- [x] milk\u2028from the farm")
        assertEquals(listOf(Entry("milk\u2028from the farm", true)), soft)
        assertEquals(soft, parseList(formatList(Checklist("", soft)))?.rows)
    }

    /** The same as VOTES in web/tests/polls.spec.ts. */
    @Test
    fun votesAreCounted() {
        class Case(val what: String, val multiple: Boolean, val options: List<Int>, val ballots: String, val counts: List<Int>, val voters: Int)
        for (c in listOf(
            Case("one vote each", false, listOf(0, 1), "[[0], [1], [1]]", listOf(1, 2), 3),
            Case("nobody", false, listOf(0, 1), "[]", listOf(0, 0), 0),
            Case("only the first choice counts", false, listOf(0, 1), "[[1, 0]]", listOf(0, 1), 1),
            Case("several choices", true, listOf(0, 1, 2), "[[0, 2], [2]]", listOf(1, 0, 2), 2),
            Case("the same choice twice", true, listOf(0, 1), "[[1, 1, 1]]", listOf(0, 1), 1),
            Case("deleted options", false, listOf(1, 2), "[[0], [0, 2], [1]]", listOf(1, 1), 2),
            Case("nonsense", true, listOf(0, 1), """[null, "0", {"0": 1}, ["0"], [0.5], [-1], [7], [[0]]]""", listOf(0, 0), 0),
        )) {
            val t = tally(c.options, (json.parseToJsonElement(c.ballots) as JsonArray).map { Ballot(choices(it)) }, c.multiple)
            assertEquals(c.what, c.counts to c.voters, c.options.map { t.by.getValue(it).size } to t.voters)
        }
        assertEquals(emptyList<Int>(), choices(null))
    }

    @Test
    fun pollsAreNotes() {
        val body = "Where to eat?\n○ Pizza\n○ Sushi\n#poll names=all revote"
        val poll = NewPoll("Where to eat?", listOf("Pizza", "Sushi"), revote = true)
        assertEquals(poll, parsePoll(body))
        assertEquals(body, formatPoll(poll))
        assertEquals("Where to eat?\n○ Pizza\n○ Sushi", readable(body))
        val all = "a\n○ b\n#poll names=none multiple add revote shuffle right=0 until=1767117600000"
        assertEquals(all, formatPoll(parsePoll(all)!!))
        assertEquals(NewPoll("a b", listOf("c #poll", "d")), parsePoll(formatPoll(NewPoll(" a\nb ", listOf("c\n#poll", "d")))))
        for (other in listOf("", "a", "a\n○ b", "a\n#poll names=all", "a\n○ b\n#poll names=some", "a\nb\n#poll names=all", "\n○ b\n#poll names=all", "a\n○ b\n#poll names=all right=1", "$body\n")) assertEquals(other, null, parsePoll(other))
        assertEquals("😀😀", oneLine(" 😀😀😀", 2))
    }

    @Test
    fun aVoteGoesToTheServerAsItExpects() {
        assertEquals("""{"version":3,"ballots":[1,2],"names":"owner"}""", "${obj("version" to 3L, "ballots" to listOf(1, 2), "names" to Names.owner, "until" to null)}")
        val notes = Notes(newKey())
        assertEquals("[0,2]", "${notes.openPart("vote", notes.sealPart("vote", JsonArray(listOf(0, 2).map(::JsonPrimitive))))}")
        assertEquals(null, notes.openPart("name", notes.sealPart("vote", JsonPrimitive("Ann"))))
        val view = """{"poll":{"data":"q","names":"all","adding":false,"revote":true,"until":null,"over":false,"version":3,"removed":2,"votes":1,"options":[{"id":0,"data":"o"}],"results":true,"answer":null,"since":0,"ballots":[{"id":4,"data":"v","name":"n"}],"mine":null,"read":null,"write":"token"}}"""
        assertEquals(3L to 2L, refusal(409, view, false).extra.poll!!.run { version to removed })
    }

    /* ---------- Snippets. The same cases as in web/tests/snippets.spec.ts ---------- */

    @Test
    fun changesOfATextAreMergedByLines() {
        /** Every letter is a line. */
        fun text(letters: String) = letters.toList().joinToString("\n")
        val cases = listOf(
            listOf("two places", "abcde", "aXcde", "abcYe", "aXcYe"),
            listOf("the start and the end", "abc", "Xabc", "abcY", "XabcY"),
            listOf("two lines under each other", "abc", "Xbc", "aYc", "XYc"),
            listOf("the same line", "abc", "aXc", "aYc", "aYXc"),
            listOf("the same change", "abc", "aXc", "aXc", "aXc"),
            listOf("the same change and another one", "abcd", "aXcd", "aXcY", "aXcY"),
            listOf("both at the end", "ab", "abX", "abY", "abYX"),
            listOf("a deletion and a change somewhere else", "abcde", "acde", "abcdY", "acdY"),
            listOf("a deletion and a change of the same line", "abc", "ac", "aXc", "aXc"),
            listOf("everything deleted", "abc", "", "abc", ""),
            listOf("everything written again", "abc", "XYZ", "abcd", "abcdXYZ"),
            listOf("lines that come again", "aabaa", "aabaaX", "Yaabaa", "YaabaaX"),
        )
        for ((what, base, mine, theirs, result) in cases) {
            assertEquals(what, text(result), mergeText(text(base), text(mine), text(theirs)))
            // The answer of the server got lost, and the same change is sent again.
            assertEquals("$what, repeated", text(result), mergeText(text(base), text(mine), text(result)))
        }
    }

    @Test
    fun whateverIsWrittenAtOnceNothingGetsLost() {
        val random = kotlin.random.Random(7)
        var added = 0
        fun change(text: String): String {
            val lines = text.split("\n").toMutableList()
            val at = random.nextInt(lines.size)
            if (random.nextInt(3) > 0) {
                if (random.nextBoolean()) lines.removeAt(at)
                lines.add(at, "new ${++added}")
            } else lines.removeAt(at)
            return lines.joinToString("\n")
        }
        repeat(5000) {
            val base = List(1 + random.nextInt(12)) { listOf("", "a", "b", "c", "d").random(random) }.joinToString("\n")
            var mine = base
            var theirs = base
            repeat(1 + random.nextInt(4)) { mine = change(mine) }
            repeat(1 + random.nextInt(4)) { theirs = change(theirs) }
            val text = mergeText(base, mine, theirs)
            val both = text.lines()
            // An open field gets only what is different.
            assertEquals(text, changes(mine, text).foldRight(mine) { c, now -> now.replaceRange(c.from, c.to, c.text) })
            for (l in mine.lines() + theirs.lines()) if (l.startsWith("new")) assertEquals("$l of ${listOf(base, mine, theirs, both)}", 1, both.count { it == l })
        }
        val lines = List(20_000) { "line $it" }
        fun with(vararg changes: Pair<Int, String>) = lines.toMutableList().apply { for ((i, l) in changes) this[i] = l }.joinToString("\n")
        val start = System.nanoTime()
        assertEquals(with(10 to "mine", 19_000 to "theirs"), mergeText(with(), with(10 to "mine"), with(19_000 to "theirs")))
        mergeText(with(), lines.joinToString("\n") { "$it!" }, with(5 to "theirs"))
        assertTrue(System.nanoTime() - start < 3e9)
    }

    @Test
    fun aSnippetIsANoteThatOtherAppsCanRead() {
        for (body in listOf("# Title\n\ntext", "#\n\ntext", "#\n\n", "# a # b\n\n\n\n- [ ] x\n")) assertEquals(body, formatSnippet(parseSnippet(body)!!))
        assertEquals(Snippet("Title", "a\nb"), parseSnippet("# Title\n\na\nb"))
        assertEquals("# two lines\n\n", formatSnippet(Snippet(" two\nlines ", "")))
        for (other in listOf("", "text", "# Title", "# Title\ntext", "## Title\n\ntext", "#tag\n\ntext", "\n# Title\n\ntext")) assertEquals(other, null, parseSnippet(other))
        // It isn't a checklist, no matter how many tasks are in it.
        assertEquals(null, parseList("# Title\n\n- [ ] a\n- [x] b"))
        assertEquals("Title\nSome bold text\na_b * c", readable("# Title\n\n## Some **bold** `text`\n- [ ] a_b * c"))
        assertEquals("Title\nan old map, very nice", readable("# Title\n\nan *old* [map](https://a.b/c_d), _very_ **_nice_**"))
        // Titles never end up in two lines, because then it wouldn't be a snippet anymore.
        assertEquals("# b\n\nx\nz", mergeNotes("# a\n\nx\ny", "# b\n\nx\ny", "# c\n\nx\nz"))
        assertEquals("# one\n\ntwo\n\n3", mergeNotes("one\n\ntwo\n\nthree", "# one\n\ntwo\n\nthree", "one\n\ntwo\n\n3"))
        assertEquals("# a\n\nX\n\nY", written("# a\n\nx\n\nY", op(1, Kind.Edit, "a", "# a\n\nX\n\ny").copy(quiet = true, base = "# a\n\nx\n\ny")))
        // What is behind a link has the text of a snippet once, and an older app gets both texts of a checklist.
        assertEquals("""{"body":"a"}""", json.encodeToString(ListCopy("a")))
        assertEquals("""{"body":"a","note":"b"}""", json.encodeToString(ListCopy("a", "b")))
    }

    @Test
    fun aLongerNoteBecomesASnippet() {
        val long = "${"long ".repeat(30)}\n\nend"
        val cases = listOf(
            "Plan\n\n1. a\n2. b" to Snippet("Plan", "1. a\n2. b"),
            "## Plan\n1. a" to Snippet("Plan", "1. a"),
            "Plan\n \n  - a\n  - b" to Snippet("Plan", "  - a\n  - b"),
            "one\ntwo\nthree\nfour" to Snippet("", "one\ntwo\nthree\nfour"),
            "- a\n\n- b" to Snippet("", "- a\n\n- b"),
            "" to Snippet("", ""),
            long to Snippet("", long),
        )
        for ((body, snippet) in cases) assertEquals(body, snippet, toSnippet(body))
        assertEquals("a b c.md", fileName(" a/b: c? "))
        assertEquals("Snippet.md", fileName(""))
        assertTrue(fitsLink("a".repeat(380_000)))
        assertTrue(!fitsLink("č".repeat(200_000)))
    }

    /** "|" is the cursor, or both ends of the selection. */
    @Test
    fun keysAndButtonsChangeTheText() {
        fun run(before: String, sign: String = "|", change: (String, Int, Int) -> Change?): String? {
            val from = before.indexOf(sign)
            val all = before.replace(sign, "")
            val c = change(all, from, if (before.lastIndexOf(sign) > from) before.lastIndexOf(sign) - 1 else from) ?: return null
            val now = all.replaceRange(c.from, c.to, c.text)
            return now.take(c.start) + sign + (if (c.end > c.start) now.substring(c.start, c.end) + sign else "") + now.drop(c.end)
        }
        fun bold(s: String) = run(s) { a, f, t -> mark(a, f, t, "**") }
        assertEquals("a **|bc|** d", bold("a |bc| d"))
        assertEquals("a |bc| d", bold("a **|bc|** d"))
        assertEquals("a |bc| d", bold("a |**bc**| d"))
        assertEquals("a **|bc|** d", bold("a |bc |d"))
        assertEquals("**|word|**", bold("wo|rd"))
        assertEquals("**|**", bold("|"))
        assertEquals("- **|a|**", bold("|- a|"))
        assertEquals("|- **a**\n\n  - [ ] **b**| \nc", bold("|- a\n\n  - [ ] b |\nc"))
        assertEquals("|- a\n> b|", bold("|- **a**\n> **b**|"))
        assertEquals("|**a**\n**b**|", bold("|**a**\nb|"))
        assertEquals("|a\nb|", bold("|**a\nb**|"))
        fun line(s: String, kind: Prefix) = run(s) { a, f, t -> prefix(a, f, t, kind) }
        assertEquals("a\n- b|c\nd", line("a\nb|c\nd", Prefix.Bullet))
        assertEquals("|- a\n\n- b|", line("|a\n\nb|", Prefix.Bullet))
        assertEquals("|a\nb|", line("|- a\n- b|", Prefix.Bullet))
        assertEquals("- |", line("|", Prefix.Bullet))
        assertEquals("  - a|", line("  1. a|", Prefix.Bullet))
        assertEquals("- [ ] a|", line("- a|", Prefix.Task))
        assertEquals("a|", line("- [x] a|", Prefix.Task))
        assertEquals("## a|", line("# a|", Prefix.Heading))
        assertEquals("a|", line("## a|", Prefix.Heading))
        fun enter(s: String) = run(s) { a, f, _ -> newline(a, f) }
        assertEquals("- a\n- |", enter("- a|"))
        assertEquals("- a\n- |b", enter("- a|b"))
        assertEquals("  - [x] a\n  - [ ] |\nb", enter("  - [x] a|\nb"))
        assertEquals("9. a\n10. |", enter("9. a|"))
        assertEquals("- a\n|", enter("- a\n- |"))
        assertEquals("> a\n> |", enter("> a|"))
        assertEquals("|", enter("> |"))
        assertEquals(null, enter("a|"))
        assertEquals(null, enter("-a|"))
        // In tables the cursor is "^".
        fun tab(s: String, back: Boolean = false) = run(s, "^") { a, f, t -> indent(a, f, t, back) }
        fun row(s: String) = run(s, "^") { a, f, _ -> newline(a, f) }
        fun table(row: String, head: String = "| a | b |") = "$head\n|---|---|\n$row"
        assertEquals("- a\n    - b^", tab("- a\n- b^"))
        assertEquals("- a\n- b^", tab("- a\n    - b^", true))
        assertEquals(null, tab("a^"))
        assertEquals(table("| c | d |", "| a | ^b^ |"), tab(table("| c | d |", "| a^ | b |")))
        assertEquals(table("| ^c^ | d |"), tab(table("| c | d |", "| a | b^ |")))
        assertEquals(table("| c | d |\n| ^ |  |"), tab(table("| c | d^ |")))
        assertEquals(table("| c | d |", "| a | ^b^ |"), tab(table("| c^ | d |"), true))
        assertEquals(table("| ^c^ | d |"), tab(table("| c | d^ |"), true))
        assertEquals(table("| c | ^\\|^ |"), tab(table("| c^ | \\| |")))
        assertEquals(table("| c | d |\n| ^ |  |\n\nend"), row(table("| c^ | d |\n\nend")))
        assertEquals(table("| ^ |  |\n| c | d |"), row(table("| c | d |", "| a^ | b |")))
        assertEquals(table("^\n\nend"), row(table("| ^ |  |\n\nend")))
        assertEquals(null, row("a | b^"))
        fun erase(s: String) = run(s, "^") { a, f, _ -> eraseCell(a, f) }
        val rule = "| --- | --- |"
        assertEquals("| a | ^b |\n$rule\n| c | d |", erase("| a | ^b |\n$rule\n| c | d |"))
        assertEquals(null, erase("| a | b^ |\n$rule\n| c | d |"))
        assertEquals(null, erase("| a | b |\n$rule\n| c | \\|^ |"))
        assertEquals("| a | b |\n$rule\n| c | d^ |\n\nend", erase("| a | b |\n$rule\n| c | d |\n|  | ^ |\n\nend"))
        assertEquals("| a | b^ |\n$rule", erase("| a | b |\n$rule\n|  | ^ |"))
        assertEquals("text\n\n^", erase("text\n\n| ^ |  |\n$rule\n|  |  |"))
        assertEquals(null, erase("a | ^b"))
        assertEquals(listOf(2, 2, 3, 6, 7), listOf(0, 1, 4, 5, 9).map { inText("| a | b |", it) })
        assertEquals("text\n\n| ^A^ | B |\n| --- | --- |\n|  |  |\n|  |  |", run("text^", "^") { a, f, _ -> addTable(a, f) })
        assertEquals("text\n\n| ^A^ | B |\n| --- | --- |\n|  |  |\n|  |  |\n\nmore", run("text\n\n^\nmore", "^") { a, f, _ -> addTable(a, f) })
        fun link(s: String, url: String = "") = run(s) { a, f, t -> link(a, f, t, url) }
        assertEquals("see [this](|) too", link("see |this| too"))
        assertEquals("[|](https://a.b)", link("|https://a.b|"))
        assertEquals("a[|]()", link("a|"))
        assertEquals("see [this](https://a.b)|", link("see |this|", "https://a.b"))
    }

    /** What is left of a text when its marks are hidden. */
    @Test
    fun marksAreHiddenWhileTheTextIsWritten() {
        fun shown(text: String, cursor: Int = -9): String {
            val marks = Written().all(text).marks
            val hidden = marks.filter { (it.kind == Draw.Hidden || it.kind == Draw.Empty) && cursor !in it.a..it.b }.flatMapTo(HashSet()) { it.from until it.to }
            val signs = marks.filter { it.kind == Draw.Item && cursor !in it.a..it.b }.associate { it.from to it.info + " " }
            return buildString { for (i in 0..text.length) { signs[i]?.let(::append); if (i < text.length && i !in hidden) append(text[i]) } }
        }
        val cases = listOf(
            "a **b** _c_ ~~d~~ `e` ***f***" to "a b c d e f",
            "## a *b*\n\n# c #" to "a b\n\nc",
            "[a](https://b.c) ![d](e) <https://f.g> [h] [i][j]" to "a d https://f.g [h] [i][j]",
            "- a\n- [ ] b\n    - [x] c\n1. d\n   e" to "• a\n[ ] b\n[x] c\n1. d\ne",
            "  ## a\n\n   > b\n\n  - c" to "  a\n\n   b\n\n• c",
            "> a\n> - b\nc" to "a\n• b\nc",
            "```sh\n**a**\n```\n\n---" to "sh\n**a**\n\n\n",
            "\\*a\\* \\\\ \\b" to "*a* \\ \\b",
            "a\n-" to "a\n-",
            "| a | *b* |\n|---|---|\n| c | d |" to "| a | b |\n\n| c | d |",
        )
        for ((text, result) in cases) assertEquals(text, result, shown(text))
        // They are there where the cursor is.
        assertEquals("a **b** c", shown("a **b** _c_", 3))
        assertEquals("a b _c_", shown("a **b** _c_", 11))
        assertEquals("• a\n- [ ] b", shown("- a\n- [ ] b", 9))
        assertEquals("• a\n[ ] b", shown("- a\n- [ ] b", 10))
    }

    @Test
    fun afterAChangeOnlyWhatIsAroundItIsLookedAt() {
        val random = kotlin.random.Random(3)
        val parts = listOf(
            "\n", "\n\n", "- a\n", "  - [ ] b\n", "1. c\n", "# d\n", "```\n", "~~~\n", "> e\n", "    f\n", "| g | h |\n", "|---|---|\n", "**i** _j_\n",
            "[k](https://l.m)\n", "---\n", "===\n", "<div>\n", "</div>\n", "<!--\n", "n", " ", "*", "`", "-", "#", ">",
        )
        fun some(n: Int) = List(random.nextInt(n)) { parts.random(random) }.joinToString("")
        repeat(20_000) { round ->
            var text = some(40)
            val live = Written()
            var marks = live.all(text).marks.toSet()
            repeat(4) {
                val at = random.nextInt(text.length + 1)
                val removed = if (random.nextBoolean()) 0 else random.nextInt(minOf(12, text.length - at) + 1)
                val added = some(3)
                val before = text
                text = text.replaceRange(at, at + removed, added)
                val d = live.edit(text, at, removed, added.length)
                // Everything else only moves.
                val end = d.to - added.length + removed
                marks = marks.filter { it.to <= d.from || it.from >= end }.mapTo(HashSet()) { if (it.from >= end) it + (added.length - removed) else it } + d.marks
                assertEquals("$round: ${listOf(before, text)}", Written().all(text).marks.toSet(), marks)
            }
        }
        // Not the whole of a long text.
        val long = "## A\n\nSome *words*.\n\n- one\n- two\n\n".repeat(5000)
        val live = Written().apply { all(long) }
        assertTrue(live.edit(long.replaceRange(80_000, 80_000, "x"), 80_000, 0, 1).run { to - from } < 200)
    }

    @Test
    fun tasksAreFoundInTheText() {
        val text = "# a\n\n- [ ] one\n- [x] two\n    - [ ] deep\n\n> 1. [X] quoted\n\n- none"
        fun tasks(n: org.commonmark.node.Node): List<Int> = n.children().flatMap { if (it is org.commonmark.ext.task.list.items.TaskListItemMarker) listOf(it.next!!.at + 1) else tasks(it) }
        val found = parseMarkdown(text).flatMap(::tasks)
        assertEquals(" x X", found.joinToString("") { text.substring(it, it + 1) })
        assertEquals(4, found.count { text[it - 1] == '[' && text[it + 1] == ']' })
        assertEquals("- [x] a", toggle("- [ ] a", 3))
        assertEquals("abc", toggle("abc", 1))
        for (bad in listOf("javascript:alert(1)", "intent://a#Intent;end", "file:///data", "//a.b", "")) assertEquals(bad, null, safeLink(bad))
        // Nothing that somebody writes can be too deep to be drawn.
        fun depth(n: org.commonmark.node.Node): Int = 1 + (n.children().maxOfOrNull(::depth) ?: 0)
        for (deep in listOf("> ".repeat(5000) + "a", "- ".repeat(5000) + "a", "*a ".repeat(5000) + "b*".repeat(5000))) assertTrue(parseMarkdown(deep).maxOf(::depth) < 150)
    }

    /** The same as in web/tests/pictures.spec.ts. */
    @Test
    fun theCropNeverLeavesThePicture() {
        val bad = mutableListOf<String>()
        val random = kotlin.random.Random(1)
        repeat(3000) {
            val sheet = Sheet(random.nextInt(20, 5000).toFloat(), random.nextInt(20, 5000).toFloat())
            var e = Edits(random.nextInt(4), random.nextInt(-90, 91) / 2f)
            val slack = maxOf(sheet.width, sheet.height) / 500
            repeat(8) {
                val from = sheet.cropped(e)
                val least = minOf(from.w, from.h, 20f)
                fun by() = (random.nextFloat() - .5f) * 2 * maxOf(sheet.width, sheet.height)
                e = e.copy(crop = sheet.dragged(e, from, random.nextInt(-1, 2), random.nextInt(-1, 2), by(), by(), least))
                if (random.nextInt(4) == 0) e = e.turned()
                val c = sheet.cropped(e)
                for ((x, y) in listOf(c.x to c.y, c.x + c.w to c.y, c.x to c.y + c.h, c.x + c.w to c.y + c.h)) {
                    val (a, b) = sheet.toPicture(e, x, y)
                    if (a < -slack || b < -slack || a > sheet.width + slack || b > sheet.height + slack) bad += "$sheet $e: $a $b"
                }
                if (c.w < least / 2 || c.h < least / 2) bad += "$sheet $e is too small: $c"
            }
        }
        assertEquals(emptyList<String>(), bad.take(3))
        // Four turns are none, and a corner of the picture stays the same one.
        val e = Edits(crop = Area(-10f, -20f, 5f, 8f))
        assertEquals(e, e.turned().turned().turned().turned())
        val sheet = Sheet(100f, 60f)
        val (x, y) = sheet.fromPicture(e.turned(), 0f, 0f)
        assertEquals(30f, x, .01f)
        assertEquals(-50f, y, .01f)
    }

    /** Written by the previous version, and by this one. */
    @Test
    fun aDraftKeepsItsFiles() {
        val old = FileInfo("a", "p.jpg", "image/jpeg", 9, 4, 3, key = "k")
        val new = Staged(old.copy(id = "b"), old, old.copy(id = "c"), Edits(1, 2.5f, null, listOf(Drawn(-1, 3f, listOf(1f, 2f), "hi"))), photo = true)
        assertEquals(listOf(Staged(old)), stagedFrom(json.encodeToString(listOf(old))))
        assertEquals(listOf(new), stagedFrom(json.encodeToString(listOf(new))))
        assertEquals(setOf("a", "b", "c"), new.ids)
        assertEquals(emptyList<Staged>(), stagedFrom("[]"))
    }

    /** The same numbers as in web/tests/pictures.spec.ts. */
    @Test
    fun aVideoHasSizesThatMakeItSmaller() {
        fun shorts(width: Int, height: Int, size: Long, seconds: Double) = shapes(width, height, size, seconds).map { it.short }
        assertEquals(listOf(1080, 720, 480, 360, 240, 144), shorts(3840, 2160, 60_000_000, 10.0))
        assertEquals(listOf(1080, 720, 480, 360, 240, 144), shorts(1080, 1920, 20_000_000, 10.0))
        assertEquals(listOf(720, 480, 360, 240, 144), shorts(1920, 1080, 5_000_000, 10.0))
        assertEquals(listOf(144), shorts(426, 240, 12_000_000, 200.0))
        for ((size, seconds) in listOf(1000L to 0.0, 0L to 1.0, 1000L to Double.NaN)) assertEquals(emptyList<Int>(), shorts(640, 480, size, seconds))
        for (s in shapes(1081, 607, 3_000_000, 10.0)) assertTrue("$s", s.width % 2 == 0 && s.height % 2 == 0 && s.estimate(10.0) < 3_000_000)
        assertEquals(Shape(720, 720, 1280, 2_500_000), shapes(1080, 1920, 20_000_000, 10.0)[1])
        fun wanted(width: Int, height: Int, size: Long, short: Int) = Staged(FileInfo("a", "a.mp4", "video/mp4", size, width, height), shapes = shapes(width, height, size, 10.0)).pick(short)?.short
        assertEquals(720, wanted(1920, 1080, 20_000_000, 720))
        assertEquals(540, wanted(960, 540, 20_000_000, 720))
        assertNull(wanted(960, 540, 1_000_000, 720))
        assertEquals(480, wanted(960, 540, 1_000_000, 480))
        assertNull(wanted(1920, 1080, 20_000_000, 0))
        assertNull(wanted(1920, 1080, 20_000_000, -1))
    }

    /** The same files as in web/tests/pictures.spec.ts. */
    @Test
    fun picturesAreKnownByTheirParts() {
        fun sample(name: String) = java.io.File("../../web/tests/pictures/$name")
        assertEquals(listOf("moving.webp"), listOf("moving.webp", "clear.png", "clear-lossy.webp", "clear-lossless.webp").filter { animated(sample(it)) })
        assertTrue(isLossy(sample("clear-lossy.webp")))
        assertFalse(isLossy(sample("clear-lossless.webp")))
        val gif = sample("moving.gif").readBytes()
        val frames = gifFrames(gif)
        assertTrue(frames.size > 1 && frames.all { it > 0 && gif[it - 2].toInt() == 4 })
        assertEquals(frames.dropLast(1), gifFrames(gif.copyOf(frames.last() + 4))) // cut off
        assertEquals("a.b.webp", renamed("a.b.png", "image/webp"))
        assertEquals("a.jpg", renamed("a", "image/jpeg"))
        assertTrue(transparent(Base64.getEncoder().encodeToString(byteArrayOf(0, 0, -128))))
        for (hash in listOf(null, "", "?", Base64.getEncoder().encodeToString(byteArrayOf(0, 0, 127)))) assertFalse(transparent(hash))
    }

    /** The same numbers as in memo.spec.ts of the web app. Half a second of noise, then syllables, in decibels. */
    @Test
    fun speechIsAsLoudFromEveryMicrophone() {
        fun amplified(speech: Double, noise: Double, knock: Double = noise): Double {
            val level = Level()
            var gain = 0.0
            for (i in 0 until 200) {
                val db = if (i == 4 || i == 5) knock else if (i < 10 || i % 10 > 6) noise else speech - i % 3 * 3
                gain = 20 * log10(level.next(10.0.pow(db / 10)))
            }
            return gain
        }
        for ((speech, noise, wanted) in listOf(Triple(-20.0, -60.0, 10.0), Triple(-40.0, -65.0, 30.0), Triple(-55.0, -80.0, 36.0), Triple(-5.0, -50.0, -5.0), Triple(-50.0, -50.0, 0.0))) {
            assertEquals(wanted, amplified(speech, noise), .5)
            assertEquals("a knock changes nothing", amplified(speech, noise), amplified(speech, noise, -3.0), 1e-5)
        }
    }

    @Test
    fun aRecordingIsLoudAndNeverDistorted() {
        for (rate in listOf(48_000, 44_100)) for (volume in listOf(.006, .03, .9)) {
            val louder = Louder(rate)
            // Four syllables a second, with a knock before them.
            val sound = ShortArray(louder.block * 100) {
                val t = it.toDouble() / rate
                val loud = if (t < .5) .0001 else volume * abs(sin(PI * 4 * t))
                ((sin(2 * PI * 200 * t) * loud + if (t in .3.. .32) .9 * sin(2 * PI * 300 * t) else .0) * 32767).toInt().coerceIn(-32767, 32767).toShort()
            }
            val out = ((0 until 100).mapNotNull { louder.next(sound.copyOfRange(it * louder.block, (it + 1) * louder.block)) } + louder.end()).flatMap { it.asList() }
            assertEquals(sound.size, out.size)
            assertTrue(out.maxOf { abs(it.toInt()) } <= .851 * 32767)
            val second = out.subList(rate, 2 * rate).sumOf { (it / 32768.0).pow(2) } / rate
            assertEquals("$volume at $rate", -14.5, 10 * log10(second), 1.5)
        }
    }
}
