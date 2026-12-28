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
import com.noteheim.app.FileInfo
import com.noteheim.app.Message
import com.noteheim.app.Repo
import com.noteheim.app.Shareable
import com.noteheim.app.Speech
import com.noteheim.app.json
import com.noteheim.app.prepare
import kotlinx.coroutines.launch

class PairLink(val server: String, val code: String)

/** Screen state shared between the composables. Only what is being written is stored. */
class Ui : ViewModel() {
    var link by mutableStateOf<PairLink?>(null)
    var expired by mutableStateOf(false)

    /** Without a server: the screen where one is added. */
    var connecting by mutableStateOf(false)
    val text = TextFieldState()
    val staged = mutableStateListOf<FileInfo>()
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
    var highlight by mutableStateOf("")

    /** The id of a note to scroll to, as soon as it is here. */
    var reveal by mutableStateOf("")

    private var aside = ""
    private var restored = false
    val ready get() = if (editing != null) text.text.isNotBlank() || editing!!.files.isNotEmpty() else preparing == 0 && (text.text.isNotBlank() || staged.isNotEmpty())

    /** Nothing to save, so there is a microphone instead of the button for it. */
    val empty get() = editing == null && preparing == 0 && text.text.isBlank() && staged.isEmpty()

    fun restore(prefs: SharedPreferences) {
        if (restored) return
        restored = true
        text.setTextAndPlaceCursorAtEnd(prefs.getString("draft", null).orEmpty())
        prefs.getString("staged", null)?.let { staged += json.decodeFromString<List<FileInfo>>(it).filter { f -> Repo.original(f.id).exists() }.map(FileInfo::withKey) }
        Repo.tidy(staged.map { it.id })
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

    fun save(prefs: SharedPreferences) = prefs.also {
        list?.flush()
        snippet?.flush()
    }.edit()
        .putString("draft", if (editing != null) aside else text.text.toString())
        .putString("staged", json.encodeToString(staged.toList()))
        .apply()

    fun clear() {
        list = null
        poll = null
        snippet = null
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
            if (editing == null) aside = text.text.toString()
            editing = m
            text.setTextAndPlaceCursorAtEnd(m.body)
        } else if (editing != null) {
            editing = null
            text.setTextAndPlaceCursorAtEnd(aside)
        }
    }

    fun append(s: String) {
        edit(null)
        text.setTextAndPlaceCursorAtEnd(if (text.text.isBlank()) s else "${text.text}\n$s")
    }

    fun add(context: Context, uris: List<Uri>) {
        if (uris.isEmpty()) return
        edit(null)
        preparing++
        viewModelScope.launch {
            // One after another: decoding many photos at once can exhaust a phone's memory.
            var failed = 0
            for (u in uris) {
                val f = prepare(context, u)
                if (f != null) staged += f else failed++
            }
            preparing--
            if (failed > 0) say(context, if (failed == 1) "A file couldn't be read" else "$failed files couldn't be read")
        }
    }

    fun unstage(f: FileInfo) {
        staged.remove(f)
        Repo.original(f.id).delete()
        Repo.thumbnail(f.id).delete()
    }

    /** True if a new message was sent. */
    fun submit(): Boolean {
        val body = text.text.trim().toString()
        editing?.let { m ->
            if (body != m.body && ready) Repo.edit(m.id, body)
            edit(null)
            return false
        }
        if (!ready) return false
        // Ten to an album, like a contact sheet. The text belongs to the first.
        if (staged.isEmpty()) Repo.send(body) else staged.chunked(10).forEachIndexed { i, files -> Speech.wrote(Repo.send(if (i == 0) body else "", files), files) }
        staged.clear()
        text.setTextAndPlaceCursorAtEnd("")
        return true
    }
}

fun say(context: Context, text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
