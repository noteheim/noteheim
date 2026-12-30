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
import com.noteheim.app.Message
import com.noteheim.app.PLAY
import com.noteheim.app.Repo
import com.noteheim.app.Shareable
import com.noteheim.app.Target
import com.noteheim.app.createLink
import com.noteheim.app.fitsLink
import com.noteheim.app.linksOf
import com.noteheim.app.parseList
import com.noteheim.app.parsePlace
import com.noteheim.app.parsePoll
import com.noteheim.app.parseSnippet
import com.noteheim.app.publicLink
import com.noteheim.app.revokeLink
import com.noteheim.app.targetOf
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
    if (work.failed.isNotEmpty()) Text(work.failed, arriving().semantics { liveRegion = LiveRegionMode.Polite }, LocalPalette.current.danger, fontSize = 15.sp)
}

/** Makes, copies and revokes the public links of a file, a location, a checklist, a snippet or a poll. */
@Composable
fun ShareDialog(x: Shareable, plans: () -> Unit, close: () -> Unit) {
    val c = LocalPalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val work = remember { Work(scope) }
    val me by Repo.me.collectAsState()
    val target = remember(x) { targetOf(x) }
    val snippet = remember(x) { (x as? Message)?.let(::parseSnippet) }
    val live = target == Target.place && parsePlace((x as Message).body)?.live != null
    val long = target == Target.note && !remember(x) { fitsLink((x as Message).body) }
    var links by remember { mutableStateOf<Links?>(null) }
    var ask by remember { mutableStateOf<Question?>(null) }
    fun load() = work.run {
        // A poll may have been made a moment ago.
        if (target == Target.poll) withTimeoutOrNull(10_000) { Repo.outbox.first { all -> all.none { it.id == x.id } } } ?: throw IOException()
        links = linksOf(x)
    }
    LaunchedEffect(Unit) { load() }

    @Composable
    fun Section(kind: LinkKind, name: String, text: String) {
        val link = links?.token(kind)?.let { publicLink(x, it) }
        HorizontalDivider(color = c.quiet.copy(alpha = .2f))
        Column {
            if (name.isNotEmpty()) Text(name, Modifier.semantics { heading() }, c.ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Text(text, Modifier.padding(top = 2.dp), c.quiet, fontSize = 15.sp)
            if (link != null) Column(arriving()) {
                SelectionContainer(Modifier.padding(top = 8.dp)) { Text(link, color = c.link, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                    TextButton({
                        ask = Question("Revoke this link? It stops working for everyone who has it.${if (kind == LinkKind.read) "" else if (target == Target.poll) " All votes stay." else " What they have changed stays."}", "Revoke") {
                            work.run { links = revokeLink(x.id, target, kind) }
                        }
                    }, enabled = !work.busy) { Text("Revoke", color = c.danger) }
                    TextButton({ copy(context, link) }) { Text("Copy link", color = c.link) }
                }
            } else Box(arriving().padding(top = 8.dp)) {
                Secondary("Create link", work.busy || long) {
                    // Both of a poll are free, because whoever votes gets to know Noteheim.
                    if (target == Target.note && kind == LinkKind.write && me?.plan == "free") plans() else work.run { links = createLink(x, kind) }
                }
            }
        }
    }
    AlertDialog(
        close,
        title = { Text(if (target == Target.poll || target == Target.note && snippet == null) "Public links" else "Public link", fontSize = 20.sp) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).smooth(), Arrangement.spacedBy(12.dp)) {
                val title = when {
                    x is FileInfo -> x.name
                    target == Target.place -> if (live) "Live location" else "Location"
                    target == Target.poll -> parsePoll(x as Message)!!.question
                    snippet != null -> snippet.title.ifEmpty { "Snippet" }
                    else -> parseList(x as Message)?.title.orEmpty().ifEmpty { "Checklist" }
                }
                Text(title, color = c.ink, fontSize = 16.sp)
                val now = links
                if (now != null) Column(arriving(), Arrangement.spacedBy(12.dp)) {
                    when (target) {
                        Target.poll -> {
                            Section(LinkKind.write, "Link to vote", "Anyone with it can vote, without an account.")
                            Section(LinkKind.read, "Read-only link", "Anyone with it sees the results, and every vote right away.")
                        }
                        Target.note -> {
                            Section(LinkKind.read, "Read-only link", if (snippet != null) "Anyone with it can read the snippet without signing in. When you change it, they see the new text." else "Anyone with it sees the checklist, and every change right away.")
                            if (long) Text("This snippet is too long for a link. ${if (now.read == null) "About 380,000 characters fit into one." else "Whoever has it sees the last version that wasn't."}", color = c.danger, fontSize = 15.sp)
                            val ended = me?.plan == "free" && now.write != null
                            if (snippet == null) Section(LinkKind.write, "Link that can change it", if (ended && PLAY) "On your plan it only shows the checklist." else if (ended) "Without Plus it only shows the checklist." else "Anyone with it can also tick, add, edit and delete items. The rest of your notes stays out of reach.")
                        }
                        else -> Section(LinkKind.read, "", if (live) "Anyone with the link can follow this location without signing in, until it ends or you revoke it." else "Anyone with the link can open this ${if (target == Target.file) "file" else "location"} without signing in, until you revoke it.")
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
