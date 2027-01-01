package com.noteheim.app

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.text.Normalizer

/** What can have a public link. */
sealed interface Shareable {
    val id: String
}

private val memo = Regex("""Voice memo \d{4}-.*""")

/** The same shapes as web/src/lib/types.ts. */
@Serializable
data class FileInfo(
    override val id: String,
    val name: String,
    val mime: String,
    val size: Long,
    val width: Int? = null,
    val height: Int? = null,
    val duration: Double? = null,
    val thumbhash: String? = null,
    val has_thumb: Boolean = false,
    /** Of a sound: how loud it is from start to end, 48 bytes in Base64. */
    val waveform: String? = null,
    /** A video without a sound track. Null when it isn't known. */
    val silent: Boolean? = null,
    /** Decrypts the file and its thumbnail. */
    val key: String = "",
) : Shareable {
    val isVideo get() = mime.startsWith("video/")
    val isAudio get() = mime.startsWith("audio/")

    /** Recorded here, and shown without the name and size of a file. */
    val isMemo get() = isAudio && memo.matches(name)
    val isVisual get() = (width ?: 0) > 0 && (height ?: 0) > 0 && (isVideo || mime.startsWith("image/"))
}

@Serializable
data class Message(
    override val id: String,
    val body: String,
    val created_at: Long,
    val edited_at: Long? = null,
    val deleted: Boolean = false,
    /** The account's change number, or 0 while the message only exists on this device. */
    val seq: Long = 0,
    val files: List<FileInfo> = emptyList(),
    /** Only when the body is a single link. The title is empty until a device that can open pages adds it. */
    val preview: Preview? = null,
    /** When to remind, in ms. */
    val remind_at: Long? = null,
    /** When it was pinned, in ms. */
    val pinned_at: Long? = null,
    /** When it was put in the archive, in ms. Null for what is in the chat. */
    val archived_at: Long? = null,
) : Shareable

@Serializable data class Preview(val title: String = "", val description: String = "")

/** What is encrypted in [WireMessage.data]. */
@Serializable
data class Content(val body: String = "", val files: List<FileInfo> = emptyList(), val preview: Preview? = null, val remind_at: Long? = null, val pinned_at: Long? = null, val archived_at: Long? = null)

const val UNREADABLE = "This note can't be decrypted."

/** A message as the server has it. */
@Serializable
data class WireMessage(
    val id: String,
    val data: String? = null,
    val created_at: Long,
    val edited_at: Long? = null,
    val deleted: Boolean = false,
    val seq: Long = 0,
    /** The copy behind its public link, when it was changed together with the note. */
    val linked: Linked? = null,
) {
    /** The answer to a change: the server has stored it. Otherwise this is what it has instead. */
    val stored get() = data == null && !deleted

    /** With [mine] when that is what was [stored], because the server doesn't send it back. */
    fun open(notes: Notes, mine: Content = Content()): Message {
        val content = if (deleted) Content() else if (data == null) mine else notes.open(id, data) ?: Content(UNREADABLE)
        return Message(id, content.body, created_at, edited_at, deleted, seq, content.files, content.preview, content.remind_at, content.pinned_at, content.archived_at)
    }
}

/** A change waiting to reach the server. */
@Serializable
data class Op(
    val n: Long,
    val kind: Kind,
    val id: String,
    val body: String = "",
    val files: List<FileInfo> = emptyList(),
    val remind_at: Long? = null,
    /** Null brings it back to the chat. */
    val archived_at: Long? = null,
    /** Text never waits behind a large upload: each lane is sent in order, independently. */
    val lane: Lane,
    val created_at: Long,
    /** Written before this phone had a server. The note keeps its time there. */
    val moved: Boolean = false,
    /** An edit by the app and not by a person: the end of a live location. It never replaces what somebody wrote, and isn't marked as an edit. */
    val quiet: Boolean = false,
    /** What the note said before this change, so that it can be merged with other changes. */
    val base: String? = null,
    /** Set when the server refused it for good. The user decides what happens next. */
    val error: String? = null,
    /** The cloud has no space for it. This many bytes are needed. */
    val need: Long = 0,
    /** A file is too large for the plan. */
    val big: Boolean = false,
    /** What its videos are compressed to before they are sent, by the id of the file. */
    val shrink: Map<String, Shape> = emptyMap(),
    val pinned_at: Long? = null,
)

/** What somebody has written in a snippet and what isn't in the outbox yet. It comes back if the app or the phone dies. [base] is null for a new one. */
@Serializable data class Draft(val id: String, val base: String? = null, val body: String)

@Serializable enum class Kind { Create, Edit, Remind, Pin, Archive, Delete }

@Serializable enum class Lane { Text, Upload }

@Serializable data class Me(
    val id: Long,
    val name: String,
    val is_admin: Boolean = false,
    /** Only in the cloud: free, plus or power. */
    val plan: String? = null,
    /** The plan is paid by the year, when it could be by the month too. */
    val yearly: Boolean = false,
)

/** Whoever uses the app without a server. This phone has the only copy of the notes. */
val NOBODY = Me(0, "")

@Serializable data class Login(
    val user: Me? = null,
    /** Encrypted. Null until the first device creates it. */
    val key: String? = null,
    val token: String = "",
)

@Serializable data class PairCode(val code: String)

@Serializable data class Page(val messages: List<WireMessage>, val cursor: Long = 0, val more: Boolean = false)

/** What was made of each note in a request, see [Repo]. */
@Serializable data class Answers(val messages: List<JsonObject>)

/** Everything that the server says over the socket. */
@Serializable data class Batch(
    /** Null when it's about something else. */
    val messages: List<WireMessage>? = null,
    val cursor: Long = 0,
    val reset: Boolean = false,
    /** It waits until it's asked for the rest. */
    val more: Boolean = false,
    /** At first, and when the plan has changed. */
    val me: Me? = null,
    /** Some browser of this account is woken up by the server, which needs the times of reminders for it. */
    val push: Boolean? = null,
    /** Only in the cloud. */
    val limit: Limit? = null,
    /** Files that were deleted to make space, only in the cloud. */
    val removed: List<String>? = null,
    /** About a live location, passed on from other devices and from visitors of a public link. The server keeps nothing of it. */
    val watch: Watch? = null,
    val live: Position? = null,
    /** The notes with a copy behind a public link: at first all of them, then only what has changed. */
    val lists: List<Linked>? = null,
    /** Polls that have changed, with the votes that are new. */
    val polls: List<PollView>? = null,
)

@Serializable data class Watch(val id: String, val first: Boolean = false)
@Serializable data class Position(val id: String, val data: String)

/** Fair use: what there is too much of, how many are left, and when it goes on. */
@Serializable data class Limit(val kind: String, val left: Long = 0, val until: Long)

/** What the cloud says about a refusal besides the text. The same as in web/src/lib/api.ts. */
@Serializable data class Refusal(
    val error: String? = null,
    val kind: String? = null,
    val until: Long = 0,
    val full: Boolean = false,
    val need: Long = 0,
    val big: Boolean = false,
    /** Too many devices. One of them has to be signed out first. */
    val devices: List<Device>? = null,
    /** No device with the key has signed in since the password was reset. */
    val locked: Boolean = false,
    /** Only after the check for robots, because there were too many wrong passwords. */
    val human: Boolean = false,
    /** What it's like now, when somebody else was faster. */
    val poll: PollView? = null,
)

/** The server's own key, for [Push.register]. */
@Serializable data class PushKey(val key: String)

@Serializable data class Received(val received: Long)

@Serializable data class Status(val app: String = "", val id: String? = null, val needs_setup: Boolean = false, val api: Int = 0, val cloud: Boolean = false)

@Serializable data class Device(val id: Long, val device: String, val last_seen: Long, val current: Boolean = false)

val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

/** Server state with this device's unsent changes on top, so the UI never waits for the network. */
fun overlay(messages: List<Message>, outbox: List<Op>): List<Message> {
    if (outbox.isEmpty()) return messages
    val ops = outbox.groupBy { it.id }
    val known = messages.mapTo(HashSet()) { it.id }
    val stored = messages.mapNotNull { m ->
        val mine = ops[m.id] ?: return@mapNotNull m
        if (mine.any { it.kind == Kind.Delete }) return@mapNotNull null
        val body = mine.fold(m.body, ::written)
        val by = mine.lastOrNull { it.kind == Kind.Edit && !it.quiet }
        val edited = if (by == null && body == m.body) m else m.copy(body = body, edited_at = by?.created_at ?: m.edited_at, preview = null)
        val remind = mine.lastOrNull { it.kind == Kind.Remind }
        val pin = mine.lastOrNull { it.kind == Kind.Pin }
        val archive = mine.lastOrNull { it.kind == Kind.Archive }
        if (remind == null && pin == null && archive == null) edited
        else edited.copy(
            remind_at = if (remind == null) m.remind_at else remind.remind_at, pinned_at = if (pin == null) m.pinned_at else pin.pinned_at,
            archived_at = if (archive == null) m.archived_at else archive.archived_at,
        )
    }
    val waiting = outbox.filter { it.kind == Kind.Create && it.id !in known }.map { op ->
        val mine = ops.getValue(op.id)
        Message(
            op.id, mine.fold(op.body, ::written), op.created_at, files = op.files,
            remind_at = mine.lastOrNull { it.kind == Kind.Remind }?.remind_at, pinned_at = mine.lastOrNull { it.kind == Kind.Pin }?.pinned_at,
            archived_at = mine.lastOrNull { it.kind == Kind.Archive }?.archived_at,
        )
    }
    // Everything else in the outbox is newer than what the server has.
    return (stored + waiting).let { all -> if (outbox.any { it.moved }) all.sortedBy { it.created_at } else all }
}

/** What is pinned in the chat, the last one first. */
fun pinned(pins: List<Message>, outbox: List<Op>) = overlay(pins.filter { !it.deleted }, outbox).filter { it.pinned_at != null && it.archived_at == null }.sortedByDescending { it.pinned_at }

/** The changes that create these notes on a server, numbered from [n]. */
fun movedOps(messages: List<Message>, now: Long, n: Long): List<Op> {
    var next = n
    return messages.filter { !it.deleted }.flatMap { m ->
        val lane = if (m.files.isEmpty()) Lane.Text else Lane.Upload
        val create = Op(next++, Kind.Create, m.id, m.body, m.files, lane = lane, created_at = m.created_at, moved = true)
        // Other devices would ring again for the ones that are over.
        val remind = m.remind_at?.takeIf { it > now }?.let { Op(next++, Kind.Remind, m.id, remind_at = it, lane = lane, created_at = now) }
        val pin = m.pinned_at?.let { Op(next++, Kind.Pin, m.id, lane = lane, created_at = now, pinned_at = it) }
        val archive = m.archived_at?.let { Op(next++, Kind.Archive, m.id, archived_at = it, lane = lane, created_at = now) }
        listOfNotNull(create, remind, pin, archive)
    }
}

/**
 * What goes out next in a lane, and more than one only if all of them create a note, up to [most]. What is written while
 * the notes of a phone move to an account goes before them, because they can take weeks in the cloud.
 */
fun next(outbox: List<Op>, lane: Lane, most: Int): List<Op> {
    val stuck = outbox.filter { it.error != null }.mapTo(HashSet()) { it.id }
    val ready = outbox.filter { it.lane == lane && it.id !in stuck }
    val old = ready.take(ready.indexOfLast { it.moved } + 1)
    val written = if (old.isEmpty()) emptyList() else ready.drop(old.size).filter { it.kind == Kind.Create }
    val first = written.firstOrNull() ?: ready.firstOrNull() ?: return emptyList()
    return if (first.kind != Kind.Create) listOf(first) else (written + old.ifEmpty { ready }.filter { it.kind == Kind.Create }).take(most)
}

private val marks = Regex("\\p{M}+")
val word = Regex("[\\p{L}\\p{N}\\p{M}]+")

/** Letters with a stroke have no accent that could be taken away. */
private const val STROKED = "đħıłøŧ"
private const val PLAIN = "dhilot"
fun fold(s: String): String {
    val plain = Normalizer.normalize(s, Normalizer.Form.NFD).replace(marks, "").lowercase()
    if (plain.none(STROKED::contains)) return plain
    return String(CharArray(plain.length) { i -> STROKED.indexOf(plain[i]).let { if (it < 0) plain[i] else PLAIN[it] } })
}

/** Written without spaces, so a word can begin anywhere. */
private const val DENSE = """\p{sc=Han}\p{sc=Hiragana}\p{sc=Katakana}\p{sc=Thai}\p{sc=Lao}\p{sc=Khmer}\p{sc=Myanmar}"""

/** Flags have two characters. The colors of skin are left out, so that a hand is found in every one. */
private const val EMOJI = """[\x{1F1E6}-\x{1F1FF}]{2}|[©®\x{203C}\x{2049}\x{2122}\x{2139}\x{2194}-\x{21AA}\x{231A}-\x{23FF}\x{25AA}-\x{27BF}\x{2934}-\x{2B55}\x{3030}\x{303D}\x{3297}\x{3299}\x{1F000}-\x{1F1E5}\x{1F200}-\x{1F3FA}\x{1F400}-\x{1FAFF}]"""

/** What stands together in a text. */
val run = Regex("[\\p{L}\\p{N}\\p{M}]+|$EMOJI")

/** Where a search can begin in it: at every letter of a language without spaces, otherwise only at the start of a word. */
val piece = Regex("[$DENSE]\\p{M}*|[\\p{L}\\p{N}\\p{M}&&[^$DENSE]]+|$EMOJI")
private fun pieces(s: String) = piece.each(s).map { fold(s.substring(it)) }.filter { it.isNotEmpty() }

/** What is searched for. The pieces of one word have to follow each other. */
fun words(s: String) = run.each(s).map { pieces(s.substring(it)).joinToString(" ") }.filter { it.isNotEmpty() }.toList()

/** Like `findAll`, which on Android copies the whole text again for every match. */
fun Regex.each(text: CharSequence) = sequence {
    val m = toPattern().matcher(text)
    while (m.find()) yield(m.start() until m.end())
}

/** The words of a note, each after a space, see [piece]. */
fun searchable(m: Message) = searchable((m.files.map { it.name } + m.body + m.preview?.title.orEmpty() + m.preview?.description.orEmpty()).joinToString("\n"))
fun searchable(text: String) = pieces(text).joinToString("") { " $it" }

/** Every word has to be the beginning of some word in the text, without accents: "zlt ko" finds "Žltý kôň". The text has to be [searchable]. */
fun matcher(query: String): (String) -> Boolean {
    val wanted = words(query)
    return { text -> wanted.isNotEmpty() && wanted.all { " $it" in text } }
}

/** Applies changes from the server to the window of messages in memory, which goes from [oldest] to [newest]. */
fun merge(have: List<Message>, incoming: List<Message>, oldest: Long, newest: Long = Long.MAX_VALUE): List<Message> {
    val byId = have.associateByTo(LinkedHashMap()) { it.id }
    for (m in incoming) {
        val old = byId[m.id]
        when {
            old != null && old.seq >= m.seq -> {}
            m.deleted -> byId.remove(m.id)
            old != null || m.created_at > oldest && m.created_at < newest -> byId[m.id] = m
            // Outside of the window: it is in the database and shows up when scrolled to.
        }
    }
    return byId.values.sortedBy { it.created_at }
}
