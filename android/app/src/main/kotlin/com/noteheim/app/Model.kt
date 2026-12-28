package com.noteheim.app

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.text.Normalizer

/** The same shapes as web/src/lib/types.ts. */
@Serializable
data class FileInfo(
    val id: String,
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
    /** Decrypts the file and its thumbnail. Empty for files that were added in version 0.1. */
    val key: String = "",
) : Shareable {
    fun withKey() = if (key.isEmpty()) copy(key = newKey()) else this

    val isVideo get() = mime.startsWith("video/")
    val isAudio get() = mime.startsWith("audio/")

    /** Recorded here, and shown without the name and size of a file. */
    val isMemo get() = isAudio && Regex("""Voice memo \d{4}-.*""").matches(name)
    val isVisual get() = (width ?: 0) > 0 && (height ?: 0) > 0 && (isVideo || mime.startsWith("image/"))
}

@Serializable
data class Message(
    val id: String,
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
) : Shareable

@Serializable data class Preview(val title: String = "", val description: String = "")

/** What is encrypted in [WireMessage.data]. */
@Serializable
data class Content(val body: String = "", val files: List<FileInfo> = emptyList(), val preview: Preview? = null, val remind_at: Long? = null)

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
    fun open(notes: Notes): Message {
        val content = if (data == null) Content() else notes.open(id, data) ?: Content(UNREADABLE)
        return Message(id, content.body, created_at, edited_at, deleted, seq, content.files, content.preview, content.remind_at)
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
    /** Text never waits behind a large upload: each lane is sent in order, independently. */
    val lane: Lane,
    val created_at: Long,
    /** Written before this phone had a server. The note keeps its time there. */
    val moved: Boolean = false,
    /** An edit by the app and not by a person: the end of a live location. It never replaces what somebody wrote, and isn't marked as an edit. */
    val quiet: Boolean = false,
    /** Of a checklist or a snippet: what it said before this change, so that it can be merged with other changes. */
    val base: String? = null,
    /** Set when the server refused it for good. The user decides what happens next. */
    val error: String? = null,
    /** The cloud has no space for it. This many bytes are needed. */
    val need: Long = 0,
    /** A file is too large for the plan. */
    val big: Boolean = false,
)

/** What somebody has written in a snippet and what isn't in the outbox yet. It comes back if the app or the phone dies. [base] is null for a new one. */
@Serializable data class Draft(val id: String, val base: String? = null, val body: String)

@Serializable enum class Kind { Create, Edit, Remind, Delete }

@Serializable enum class Lane { Text, Upload }

@Serializable data class Me(
    val id: Long,
    val name: String,
    val is_admin: Boolean = false,
    /** Only in the cloud: free, plus or power. */
    val plan: String? = null,
)

/** Whoever uses the app without a server. This phone has the only copy of the notes. */
val NOBODY = Me(0, "")

@Serializable data class Login(
    val user: Me? = null,
    /** Encrypted. Null until the first device creates it. */
    val key: String? = null,
    val token: String = "",
    /** The account still has its password from version 0.1. This is the salt. */
    val legacy: String? = null,
)

@Serializable data class PairCode(val code: String)

@Serializable data class Page(val messages: List<WireMessage>, val cursor: Long = 0, val more: Boolean = false)

@Serializable data class Batch(
    /** Null when it's about something else. The rest below comes only from the cloud. */
    val messages: List<WireMessage>? = null,
    val cursor: Long = 0,
    val reset: Boolean = false,
    /** It waits until it's asked for the rest. */
    val more: Boolean = false,
    val limit: Limit? = null,
    /** Files that were deleted to make space. */
    val removed: List<String>? = null,
    val plan: String? = null,
    /** About a live location, passed on from other devices and from visitors of a public link. The server keeps nothing of it. */
    val watch: Watch? = null,
    val live: Position? = null,
    /** All checklists and snippets with a public link, when something about them has changed. */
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

/** `on`: a browser of this account is woken up by the server, which needs the times of reminders for it. */
@Serializable data class PushStatus(val on: Boolean = false, val key: String = "", /** It can send them to [Push] too. */ val apps: Boolean = false)

@Serializable data class Received(val received: Long)

@Serializable data class Status(val app: String = "", val id: String? = null, val needs_setup: Boolean = false, val dates: Boolean = false, val cloud: Boolean = false)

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
        mine.lastOrNull { it.kind == Kind.Remind }?.let { edited.copy(remind_at = it.remind_at) } ?: edited
    }
    val waiting = outbox.filter { it.kind == Kind.Create && it.id !in known }.map { op ->
        val mine = ops.getValue(op.id)
        Message(op.id, mine.fold(op.body, ::written), op.created_at, files = op.files, remind_at = mine.lastOrNull { it.kind == Kind.Remind }?.remind_at)
    }
    // Everything else in the outbox is newer than what the server has.
    return (stored + waiting).let { all -> if (outbox.any { it.moved }) all.sortedBy { it.created_at } else all }
}

/** The changes that create these notes on a server, numbered from [n]. */
fun movedOps(messages: List<Message>, now: Long, n: Long): List<Op> {
    var next = n
    return messages.filter { !it.deleted }.flatMap { m ->
        val lane = if (m.files.isEmpty()) Lane.Text else Lane.Upload
        val create = Op(next++, Kind.Create, m.id, m.body, m.files, lane = lane, created_at = m.created_at, moved = true)
        // Other devices would ring again for the ones that are over.
        val remind = m.remind_at?.takeIf { it > now }?.let { Op(next++, Kind.Remind, m.id, remind_at = it, lane = lane, created_at = now) }
        listOfNotNull(create, remind)
    }
}

private val marks = Regex("\\p{M}+")
val word = Regex("[\\p{L}\\p{N}\\p{M}]+")
fun fold(s: String) = Normalizer.normalize(s, Normalizer.Form.NFD).replace(marks, "").lowercase()
fun words(s: String) = word.each(s).map { fold(s.substring(it)) }.filter { it.isNotEmpty() }.toList()

/** Like `findAll`, which on Android copies the whole text again for every match. */
fun Regex.each(text: CharSequence) = sequence {
    val m = toPattern().matcher(text)
    while (m.find()) yield(m.start() until m.end())
}

/** The words of a note, each after a space. */
fun searchable(m: Message) = searchable((m.files.map { it.name } + m.body + m.preview?.title.orEmpty() + m.preview?.description.orEmpty()).joinToString("\n"))
fun searchable(text: String) = words(text).joinToString("") { " $it" }

/** Every word has to be the beginning of some word in the text, without accents: "zlt ko" finds "Žltý kôň". The text has to be [searchable]. */
fun matcher(query: String): (String) -> Boolean {
    val wanted = words(query)
    return { text -> wanted.isNotEmpty() && wanted.all { " $it" in text } }
}

/** Applies changes from the server to the window of messages in memory, which starts at `oldest`. */
fun merge(have: List<Message>, incoming: List<Message>, oldest: Long): List<Message> {
    val byId = have.associateByTo(LinkedHashMap()) { it.id }
    for (m in incoming) {
        val old = byId[m.id]
        when {
            old != null && old.seq >= m.seq -> {}
            m.deleted -> byId.remove(m.id)
            old != null || m.created_at > oldest -> byId[m.id] = m
            // Older than the window: it is in the database and shows up when scrolled to.
        }
    }
    return byId.values.sortedBy { it.created_at }
}
