package com.noteheim.app.ui

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.noteheim.app.Edits
import com.noteheim.app.FileInfo
import com.noteheim.app.Message
import com.noteheim.app.Repo
import com.noteheim.app.Shareable
import com.noteheim.app.Speech
import com.noteheim.app.Staged
import com.noteheim.app.edited
import com.noteheim.app.json
import com.noteheim.app.prepare
import com.noteheim.app.pick
import com.noteheim.app.plain
import com.noteheim.app.stagedFrom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

class PairLink(val server: String, val code: String)

/** A change of a note that was being written when the app was closed. */
@Serializable private class Unfinished(val id: String, val text: String, val base: String? = null)

private const val WAITS = "What you add goes in a new note, after you save or cancel this change."

private fun join(a: CharSequence, b: String) = if (a.isBlank()) b else "$a\n$b"

/** For [Staged.quality]. */
const val ORIGINAL = 0

/** Screen state shared between the composables. Only what is being written is stored. */
class Ui : ViewModel() {
    var link by mutableStateOf<PairLink?>(null)
    var expired by mutableStateOf(false)

    /** Without a server: the screen where one is added. */
    var connecting by mutableStateOf(false)
    val text = TextFieldState()
    val staged = mutableStateListOf<Staged>()

    /** Photos whose changes are being made. Opened now, they would still be without them. */
    val redone = mutableStateListOf<Staged>()

    /** Not stored, so that nobody sends large files forever because of one. */
    var compress by mutableStateOf(true)

    /** The video whose quality is being chosen. */
    var video by mutableStateOf<Staged?>(null)

    /** The photo that is being changed before it's sent. */
    var photo by mutableStateOf<PhotoEditor?>(null)
    var preparing by mutableIntStateOf(0)
        private set
    var editing by mutableStateOf<Message?>(null)
        private set
    var selected by mutableStateOf<Set<String>>(emptySet())
    var menu by mutableStateOf<Pair<Message, FileInfo?>?>(null)
    var viewing by mutableStateOf<FileInfo?>(null)

    /** The checklist that is being edited. */
    var list by mutableStateOf<ListEditor?>(null)
        private set

    /** The snippet that is open. */
    var snippet by mutableStateOf<SnippetEditor?>(null)
        private set

    /** The new poll that is being written. */
    var poll by mutableStateOf<PollEditor?>(null)

    /** The id of the poll whose options can be deleted. */
    var pruning by mutableStateOf("")

    /** The file, location, checklist, snippet or poll whose public link is open. */
    var sharing by mutableStateOf<Shareable?>(null)
    var settings by mutableStateOf(false)

    /** The settings open at the transcripts. */
    var speech by mutableStateOf(false)

    /** The plans are open, and why: "links" if someone on the free one wanted a public link, "live" for a long live location, "lists" for a link to change a checklist. */
    var plans by mutableStateOf<String?>(null)

    /** A reminder was just set on this phone. */
    var reminded by mutableStateOf(false)
    var highlight by mutableStateOf("")

    /** The id of a note to scroll to, as soon as it is here. */
    var reveal by mutableStateOf("")

    private var aside = ""

    /** What the note said when the change was started. Another device may write in it meanwhile. */
    private var base = ""
    private var unfinished: Unfinished? = null
    private var stored: SharedPreferences? = null
    private var restored = false
    val ready get() = if (editing != null) text.text.isNotBlank() || editing!!.files.isNotEmpty() else preparing == 0 && (text.text.isNotBlank() || staged.isNotEmpty())

    /** Nothing to save, so there is a microphone instead of the button for it. */
    val empty get() = editing == null && preparing == 0 && text.text.isBlank() && staged.isEmpty()

    fun restore(prefs: SharedPreferences) {
        if (restored) return
        restored = true
        stored = prefs
        text.setTextAndPlaceCursorAtEnd(prefs.getString("draft", null).orEmpty())
        prefs.getString("staged", null)?.let { staged += stagedFrom(it).filter { s -> s.ids.all { id -> Repo.original(id).exists() } } }
        Repo.tidy(staged.flatMap { it.ids })
        unfinished = prefs.getString("edit", null)?.let { json.decodeFromString(it) } ?: return
        viewModelScope.launch { goOn() }
    }

    private suspend fun goOn() {
        val m = Repo.find(unfinished!!.id)
        val (body, before) = unfinished?.run { text to base } ?: return // signed out meanwhile
        unfinished = null
        if (m == null) text.setTextAndPlaceCursorAtEnd(join(text.text, body)) // it was deleted
        else if (editing == null && m.body != body.trim()) {
            edit(m)
            base = before ?: m.body
            text.setTextAndPlaceCursorAtEnd(body)
        }
    }

    /** Opens a checklist from the chat, or a new one. */
    fun openList(m: Message? = null, add: Boolean = m == null) {
        closeList()
        list = ListEditor(m?.id, m?.body.orEmpty(), add)
    }

    /** It isn't there anymore. */
    fun dropList() {
        list = null
    }

    fun closeList() {
        list?.close()
        list = null
    }

    /** Opens a snippet from the chat, or a new one with a [text]. */
    fun openSnippet(m: Message? = null, text: String = "", write: Boolean = m == null) {
        closeSnippet()
        snippet = SnippetEditor(m, text, write)
    }

    fun dropSnippet() {
        snippet = null
    }

    fun closeSnippet() {
        snippet?.close()
        snippet = null
    }

    /** What is in the text field gets more space and a title. */
    fun expand() {
        val body = text.text.toString()
        text.setTextAndPlaceCursorAtEnd("")
        openSnippet(text = body)
    }

    fun resize(old: Staged, quality: Int) {
        video = null
        // Only a size is stored, so that nobody sends large files forever because of one.
        if (quality != ORIGINAL) stored?.edit()?.putInt("video", quality)?.apply()
        val at = staged.indexOf(old)
        if (at >= 0) staged[at] = old.copy(quality = quality)
    }

    fun save(prefs: SharedPreferences) = prefs.also {
        list?.flush()
        snippet?.flush()
    }.edit()
        .putString("draft", if (editing != null) aside else text.text.toString())
        .putString("edit", (editing?.let { Unfinished(it.id, text.text.toString(), base) } ?: unfinished)?.let { json.encodeToString(it) })
        .putString("staged", json.encodeToString(staged.toList()))
        .apply()

    fun clear() {
        list = null
        poll = null
        snippet = null
        photo = null
        video = null
        unfinished = null
        edit(null)
        text.setTextAndPlaceCursorAtEnd("")
        staged.toList().forEach(::unstage)
        selected = emptySet()
    }

    fun toggle(id: String) {
        selected = if (id in selected) selected - id else selected + id
    }

    /** Starting an edit sets the draft aside, and gives it back afterwards. */
    fun edit(m: Message?) {
        if (m != null) {
            if (m.id == editing?.id) return
            if (editing == null) aside = text.text.toString()
            else if (keep()) Repo.notice.value = "Your change of the other note was saved"
            editing = m
            base = m.body
            text.setTextAndPlaceCursorAtEnd(m.body)
        } else if (editing != null) {
            editing = null
            stored?.edit()?.remove("edit")?.apply() // it would come back if the app crashed now
            text.setTextAndPlaceCursorAtEnd(aside)
        }
    }

    /** Saves the change. False if there is none. */
    private fun keep(): Boolean {
        val body = text.text.trim().toString()
        if (body == base || !ready) return false
        Repo.edit(editing!!.id, base, body)
        return true
    }

    /** To the draft, also while a note is being changed. */
    fun append(s: String) {
        if (editing == null) {
            Repo.archive.value = null
            return text.setTextAndPlaceCursorAtEnd(join(text.text, s))
        }
        aside = join(aside, s)
        Repo.notice.value = WAITS
    }

    fun add(context: Context, uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (editing != null) Repo.notice.value = WAITS else Repo.archive.value = null // new notes are in the chat
        preparing++
        viewModelScope.launch {
            // One after another: decoding many photos at once can exhaust a phone's memory.
            var failed = 0
            for (u in uris) {
                val s = prepare(context, u)
                if (s != null) staged += s.copy(quality = stored?.getInt("video", 720) ?: 720) else failed++
                if (s != null && s.file.isVideo && !s.file.isVisual) say(context, "${s.file.name} can't be read here, so it is sent as a file")
            }
            preparing--
            if (failed > 0) say(context, if (failed == 1) "A file couldn't be read" else "$failed files couldn't be read")
        }
    }

    /** What the editor has made of a photo takes its place. */
    fun change(context: Context, editor: PhotoEditor) {
        val old = editor.staged
        photo = null
        if (editor.edits == (old.edits ?: Edits())) return
        preparing++
        redone += old
        viewModelScope.launch {
            val new = try {
                edited(old, editor.sheet!!, editor.edits)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                say(context, "The photo couldn't be changed")
                null
            }
            preparing--
            redone -= old
            new ?: return@launch
            val at = staged.indexOf(old)
            if (at < 0) return@launch forget(new.ids) // removed in the meantime
            staged[at] = new
            forget(old.ids - new.ids)
        }
    }

    fun unstage(s: Staged) {
        // Its tile can be pressed until it has faded out, and by then the files may belong to a note.
        if (staged.remove(s)) forget(s.ids)
    }

    private fun forget(ids: Set<String>) = ids.forEach {
        Repo.original(it).delete()
        Repo.thumbnail(it).delete()
    }

    /** True if a new message was sent. */
    fun submit(): Boolean {
        if (editing != null) {
            keep()
            edit(null)
            return false
        }
        val body = text.text.trim().toString()
        if (!ready) return false
        // Ten to an album, like a contact sheet. The text belongs to the first.
        val chosen = staged.map { s ->
            val f = if (compress) s.file else if (s.video) s.file.plain() else s.source ?: s.file
            forget(s.ids - f.id)
            if (!f.has_thumb) Repo.thumbnail(f.id).delete()
            f
        }
        val shrink = staged.filter { compress }.mapNotNull { s -> s.pick()?.let { s.file.id to it } }.toMap()
        if (chosen.isEmpty()) Repo.send(body) else chosen.chunked(10).forEachIndexed { i, files -> Speech.wrote(Repo.send(if (i == 0) body else "", files, shrink = shrink.filterKeys { id -> files.any { it.id == id } }), files) }
        staged.clear()
        compress = true
        text.setTextAndPlaceCursorAtEnd("")
        return true
    }
}

fun say(context: Context, text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
