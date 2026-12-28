package com.noteheim.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import kotlin.random.Random

/* Public links to files, locations, checklists, snippets and polls. The same as in web/src/lib, where they are explained. */

/** Which of the two public links: one to look and one to change a checklist or to vote. Everything else has only the first one. */
enum class LinkKind { read, write }

/** What a link leads to. A [note] is a checklist or a snippet. */
enum class Target { file, place, note, poll }

fun targetOf(x: Shareable) = if (x !is Message) Target.file else if (parsePlace(x.body) != null) Target.place else if (parsePoll(x) != null) Target.poll else Target.note

/**
 * The links of a file or a note, null without one, and the copy that people with a link see. [seq] is of the note that says the same,
 * 0 after somebody with the link has changed the copy.
 */
@Serializable data class Links(val data: String? = null, val version: Long? = null, val seq: Long? = null, val read: String? = null, val write: String? = null) {
    fun token(kind: LinkKind) = if (kind == LinkKind.read) read else write
}

/** One of all the links. */
@Serializable data class Link(val token: String, val kind: String, val message_id: String, val file_id: String? = null, val write: Boolean = false, val created_at: Long) {
    /** Null when a newer app has made it. Then it can only be revoked here. */
    val target get() = Target.entries.find { it.name == kind }
}

/**
 * What is encrypted in [Links.data] for a checklist or a snippet. [note] is what the note said when both were last the same, null if that
 * is [body]. A snippet can be long, so it's there once. A checklist has both, because the page of a link gives [note] back as it is.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable data class ListCopy(val body: String = "", @EncodeDefault(EncodeDefault.Mode.NEVER) val note: String? = null)

/** A note with a copy behind a public link, as the server announces it. Version 0 means that the copy is gone. */
@Serializable data class Linked(val id: String, val version: Long = 0, val seq: Long = 0)

/** After the server has said what is new about some of them. */
fun List<Linked>.with(news: List<Linked>) = filter { l -> news.none { it.id == l.id } } + news.filter { it.version > 0 }

private fun path(target: String) = "/api/links/$target"

/** What decrypts it is in the link, after the #, and never gets to the server. */
private fun keyOf(x: Shareable) = if (x is FileInfo) x.key else shareKey(Repo.api.session.key, x.id)
fun publicLink(x: Shareable, token: String) = Repo.api.url("/s/$token#${keyOf(x)}")

suspend fun allLinks() = Repo.api.call<List<Link>>("GET", "/api/links")
suspend fun linksOf(x: Shareable) = Repo.api.call<Links>("GET", path(x.id))

suspend fun createLink(x: Shareable, kind: LinkKind): Links {
    val target = targetOf(x)
    val content = when (target) {
        Target.poll -> {
            Polls.of(x.id, parsePoll(x as Message)!!).start()
            emptyArray()
        }
        // As the server has it, because that is what its version belongs to.
        Target.note -> (Repo.saved(x.id) ?: throw ApiException(404, "This note no longer exists.")).let { arrayOf("data" to Lists.seal(it.id, it.body), "seq" to it.seq) }
        else -> {
            val content = if (x is FileInfo) Content(files = listOf(x)) else Content((x as Message).body)
            arrayOf("data" to Notes(keyOf(x)).seal("share", content), "until" to parsePlace(content.body)?.live)
        }
    }
    return Repo.api.call("PUT", "${path(x.id)}/$kind", obj("kind" to target, *content))
}

/** Without losing what was changed with it. */
suspend fun revokeLink(id: String, target: Target?, kind: LinkKind): Links {
    if (target == Target.note && kind == LinkKind.write) Lists.bring(id)
    val last = Repo.api.call<Links>("DELETE", "${path(id)}/$kind")
    if (target == Target.note && last.seq == 0L && last.data != null) Lists.take(id, last.data) // while it was being revoked
    return last
}

/** Keeps the copies of checklists and snippets the same as the notes. On the main thread only, like [Repo]. */
object Lists {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** What the server last said. */
    var all = emptyList<Linked>()

    private fun notes(id: String) = Notes(shareKey(Repo.api.session.key, id))
    suspend fun seal(id: String, body: String) = withContext(Dispatchers.Default) { notes(id).sealCopy(ListCopy(body, body.takeIf { parseSnippet(it) == null })) }

    /** What a note says goes along when it's changed, so the server has to be asked only once. */
    suspend fun copy(m: Message, body: String): JsonObject? =
        all.find { it.id == m.id && it.seq != 0L && it.seq == m.seq && fitsLink(body) }?.let { obj("data" to seal(m.id, body), "version" to it.version) }

    fun changed(now: Linked) {
        all = all.map { if (it.id == now.id) now else it }
    }

    /** The note after the changes in a copy. Strangers have written it, so nothing but a checklist or a snippet gets out of it, whichever the note is. */
    suspend fun take(id: String, data: String): Message? {
        val copy = notes(id).openCopy(data) ?: return Repo.saved(id) // the note replaces it
        val saved = Repo.saved(id)
        val body = if (saved != null && parseSnippet(saved) != null) {
            if (parseSnippet(copy.body) == null) return saved
            copy.body
        } else {
            val list = checklistOf(copy.body)
            formatList(tidy(list.copy(rows = list.rows.map { it.copy(done = it.done == true) })))
        }
        return Repo.change(Op(0, Kind.Edit, id, body, lane = Lane.Text, created_at = System.currentTimeMillis(), quiet = true, base = copy.note ?: copy.body))
    }

    /** Makes the note and its copy the same. Several devices can do it at once, only the first one changes something. */
    suspend fun bring(id: String) {
        var copy = Repo.api.call<Links>("GET", path(id))
        while (true) {
            val data = copy.data ?: break
            val note = if (copy.seq == 0L) take(id, data) else Repo.saved(id)
            if (note == null || note.deleted || copy.seq!! >= note.seq || !fitsLink(note.body)) break
            copy = try {
                Repo.api.call("PUT", path(id), obj("data" to seal(id, note.body), "version" to copy.version, "seq" to note.seq))
            } catch (e: ApiException) {
                if (e.status != 409) throw e
                Repo.api.call("GET", path(id)) // somebody was faster
            }
        }
        all = all.mapNotNull { if (it.id != id) it else if (copy.data == null) null else Linked(id, copy.version!!, copy.seq!!) }
    }

    private enum class Old { Note, Copy }

    /** Which of the two is older, null when they are the same. A text that is too long keeps the last copy that wasn't. */
    private suspend fun stale(id: String): Old? {
        val copy = all.find { it.id == id } ?: return null
        if (copy.seq == 0L) return Old.Note
        val note = Repo.saved(id) ?: return null
        return Old.Copy.takeIf { note.seq > copy.seq && fitsLink(note.body) }
    }

    /** When it happens, 0 while it does. */
    private val timers = HashMap<String, Pair<Long, Job>>()

    private fun later(id: String, ms: Long) {
        val at = System.currentTimeMillis() + ms
        val before = timers[id]
        if (before != null && before.first <= at) return
        before?.second?.cancel()
        val job = scope.launch {
            delay(ms)
            // The device that has changed the note usually sends the copy together with it.
            if (stale(id) == null) {
                timers.remove(id)
                return@launch
            }
            timers[id] = 0L to timers.getValue(id).second
            val failed = try {
                bring(id)
                0
            } catch (e: ApiException) {
                e.status
            } catch (_: IOException) {
                1
            }
            timers.remove(id)
            if (failed == 0) check() // there may be more by now
            // Too large stays too large until the next change. The note may also be one that this phone hasn't loaded yet.
            else if (failed != 413 && all.any { it.id == id }) later(id, 30_000)
        }
        timers[id] = at to job
    }

    /**
     * After every change from the server, and with the id of a note that this phone has just changed. What strangers have
     * changed comes in at once, and first on a device that somebody looks at. When the note has changed, the device that
     * did it is faster, and the others only do it if it couldn't.
     */
    suspend fun check(own: String? = null) {
        for ((id) in all) when (stale(id)) {
            Old.Note -> later(id, Random.nextLong(1, 300) + if (Repo.front.value) 0 else 3000)
            Old.Copy -> later(id, if (own == id) 1 else Random.nextLong(3000, 6000))
            null -> {}
        }
    }

    fun forget() {
        all = emptyList()
        timers.values.forEach { it.second.cancel() }
        timers.clear()
    }
}
