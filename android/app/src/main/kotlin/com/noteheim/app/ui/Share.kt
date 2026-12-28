package com.noteheim.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noteheim.app.FileInfo
import com.noteheim.app.LinkKind
import com.noteheim.app.Links
import com.noteheim.app.Lists
import com.noteheim.app.Message
import com.noteheim.app.Poll
import com.noteheim.app.Polls
import com.noteheim.app.Repo
import com.noteheim.app.Shareable
import com.noteheim.app.createShare
import com.noteheim.app.findShare
import com.noteheim.app.fitsLink
import com.noteheim.app.parseList
import com.noteheim.app.parsePlace
import com.noteheim.app.parsePoll
import com.noteheim.app.parseSnippet
import com.noteheim.app.revokeShare
import com.noteheim.app.shareLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** What a dialog about links does with the server, one thing at a time. */
class Work(private val scope: CoroutineScope) {
    var busy by mutableStateOf(false)
        private set
    var failed by mutableStateOf("")
        private set

    fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        failed = ""
        scope.launch {
            try {
                action()
            } catch (e: Exception) {
                failed = explain(e)
            }
            busy = false
        }
    }
}

@Composable
fun Failed(work: Work) {
    if (work.failed.isNotEmpty()) Text(work.failed, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, LocalPalette.current.danger, fontSize = 15.sp)
}

/** A checklist has a link to look at it and another one to change it, a [poll] one to vote and another one with the results. A [snippet] has only the first one. */
@Composable
private fun TwoLinks(m: Message, title: String, snippet: Boolean, poll: Poll?, plans: () -> Unit, close: () -> Unit) {
    val c = LocalPalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val work = remember { Work(scope) }
    val me by Repo.me.collectAsState()
    val long = snippet && !remember(m.body) { fitsLink(m.body) }
    var copied by remember { mutableStateOf<Links?>(null) }
    val links = if (poll == null) copied else if (poll.known) poll.state.run { Links(read = read, write = write) } else null
    var ask by remember { mutableStateOf<Question?>(null) }
    fun load() = work.run {
        if (poll == null) copied = Lists.links(m.id) else {
            // It may have been made a moment ago.
            withTimeoutOrNull(10_000) { Repo.outbox.first { all -> all.none { it.id == m.id } } } ?: throw IOException()
            poll.load()
        }
    }
    LaunchedEffect(Unit) { load() }

    @Composable
    fun Section(kind: LinkKind, name: String, text: String) {
        val link = links?.token(kind)?.let { shareLink(m, it) }
        HorizontalDivider(color = c.quiet.copy(alpha = .2f))
        Column {
            Text(name, Modifier.semantics { heading() }, c.ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Text(text, Modifier.padding(top = 2.dp), c.quiet, fontSize = 15.sp)
            if (link != null) {
                SelectionContainer(Modifier.padding(top = 8.dp)) { Text(link, color = c.link, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                    TextButton({
                        ask = Question("Revoke this link? It stops working for everyone who has it.${if (kind == LinkKind.read) "" else if (poll != null) " All votes stay." else " What they have changed stays."}", "Revoke") {
                            work.run { if (poll != null) poll.unlink(kind) else copied = Lists.revoke(m.id, kind) }
                        }
                    }, enabled = !work.busy) { Text("Revoke", color = c.danger) }
                    TextButton({ copy(context, link) }) { Text("Copy link", color = c.link) }
                }
            } else Box(Modifier.padding(top = 8.dp)) {
                Secondary("Create link", work.busy || long) {
                    // Both of a poll are free, because whoever votes gets to know Noteheim.
                    if (poll == null && kind == LinkKind.write && me?.plan == "free") plans() else work.run { if (poll != null) poll.link(kind) else copied = Lists.create(m.id, kind) }
                }
            }
        }
    }
    AlertDialog(
        close,
        title = { Text(if (snippet) "Public link" else "Public links", fontSize = 20.sp) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp)) {
                Text(title.ifEmpty { if (snippet) "Snippet" else "Checklist" }, color = c.ink, fontSize = 16.sp)
                if (links != null) {
                    if (poll != null) {
                        Section(LinkKind.write, "Link to vote", "Anyone with it can vote, without an account.")
                        Section(LinkKind.read, "Read-only link", "Anyone with it sees the results, and every vote right away.")
                    } else {
                        Section(LinkKind.read, "Read-only link", if (snippet) "Anyone with it can read the snippet without signing in. When you change it, they see the new text." else "Anyone with it sees the checklist, and every change right away.")
                        if (long) Text("This snippet is too long for a link. ${if (links?.read == null) "About 380,000 characters fit into one." else "Whoever has it sees the last version that wasn't."}", color = c.danger, fontSize = 15.sp)
                        val ended = me?.plan == "free" && links?.write != null
                        if (!snippet) Section(LinkKind.write, "Link that can change it", if (ended) "Without Plus it only shows the checklist." else "Anyone with it can also tick, add, edit and delete items. The rest of your notes stays out of reach.")
                    }
                    if (!Repo.api.session.cloud) Text("Links lead to ${Repo.api.session.url}, so people have to be able to reach that address.", color = c.quiet, fontSize = 15.sp)
                } else if (work.failed.isEmpty()) Late(300) { Text("Loading…", color = c.quiet, fontSize = 15.sp) }
                Failed(work)
            }
        },
        confirmButton = {
            if (links == null && work.failed.isNotEmpty()) TextButton(::load) { Text("Try again", color = c.link) }
            else TextButton(close) { Text("Close", color = c.link) }
        },
    )
    ask?.let { Ask(it) { ask = null } }
}

/** Makes, copies and revokes the public links of a file, a location, a checklist, a snippet or a poll. */
@Composable
fun ShareDialog(x: Shareable, plans: () -> Unit, close: () -> Unit) {
    (x as? Message)?.let(::parseList)?.let { return TwoLinks(x, it.title, false, null, plans, close) }
    (x as? Message)?.let(::parseSnippet)?.let { return TwoLinks(x, it.title, true, null, plans, close) }
    (x as? Message)?.let(::parsePoll)?.let { note -> return TwoLinks(x, note.question, false, remember { Polls.of(x.id, note) }, plans, close) }
    val c = LocalPalette.current
    val place = (x as? Message)?.let { parsePlace(it.body) }
    val live = place?.live != null
    val kind = if (place == null) "file" else "location"
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var loaded by remember { mutableStateOf(false) }
    var token by remember { mutableStateOf<String?>(null) }
    val work = remember { Work(scope) }
    var ask by remember { mutableStateOf<Question?>(null) }

    fun load() = work.run {
        token = findShare(x)?.token
        loaded = true
    }
    LaunchedEffect(Unit) { load() }

    val link = token?.let { shareLink(x, it) }
    AlertDialog(
        close,
        title = { Text("Public link", fontSize = 20.sp) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp)) {
                Text(if (x is FileInfo) x.name else if (live) "Live location" else "Location", color = c.ink, fontSize = 16.sp)
                if (link != null) {
                    SelectionContainer { Text(link, color = c.link, fontSize = 14.sp) }
                    Text(if (live) "Anyone with this link can follow this location without signing in, until it ends or you revoke it." else "Anyone with this link can open the $kind without signing in, until you revoke it.", color = c.quiet, fontSize = 15.sp)
                } else if (loaded) {
                    Text("Anyone with the link will be able to ${if (live) "follow this location until it ends," else "open this $kind"} without signing in. You can revoke it at any time.", color = c.quiet, fontSize = 15.sp)
                    if (!Repo.api.session.cloud) Text("It will lead to ${Repo.api.session.url}, so they have to be able to reach that address.", color = c.quiet, fontSize = 15.sp)
                } else if (work.failed.isEmpty()) {
                    Late(300) { Text("Loading…", color = c.quiet, fontSize = 15.sp) }
                }
                Failed(work)
            }
        },
        confirmButton = {
            if (link != null) {
                TextButton({ copy(context, link) }) { Text("Copy link", color = c.link) }
            } else if (loaded) {
                TextButton({ work.run { token = createShare(x) } }, enabled = !work.busy) { Text("Create link", color = c.link) }
            } else if (work.failed.isNotEmpty()) {
                TextButton(::load) { Text("Try again", color = c.link) }
            }
        },
        dismissButton = {
            if (link != null) {
                TextButton({
                    ask = Question("Revoke this link? It stops working for everyone who has it.", "Revoke") {
                        work.run {
                            revokeShare(x)
                            token = null
                        }
                    }
                }, enabled = !work.busy) { Text("Revoke", color = c.danger) }
            }
            TextButton(close) { Text("Close") }
        },
    )
    ask?.let { Ask(it) { ask = null } }
}
