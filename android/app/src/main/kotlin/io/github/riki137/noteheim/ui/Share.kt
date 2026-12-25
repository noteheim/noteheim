package io.github.riki137.noteheim.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.riki137.noteheim.FileInfo
import io.github.riki137.noteheim.Repo
import io.github.riki137.noteheim.createShare
import io.github.riki137.noteheim.listShares
import io.github.riki137.noteheim.revokeShare
import io.github.riki137.noteheim.shareLink
import kotlinx.coroutines.launch

/** Makes, copies and revokes the public link of a file. */
@Composable
fun ShareDialog(f: FileInfo, close: () -> Unit) {
    val c = LocalPalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var loaded by remember { mutableStateOf(false) }
    var token by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf("") }
    var ask by remember { mutableStateOf<Question?>(null) }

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
    fun load() = run {
        token = listShares().find { it.file_id == f.id }?.token
        loaded = true
    }
    LaunchedEffect(Unit) { load() }

    val link = token?.let { shareLink(f, it) }
    AlertDialog(
        close,
        title = { Text("Public link", fontSize = 20.sp) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp)) {
                Text(f.name, color = c.ink, fontSize = 16.sp)
                if (link != null) {
                    SelectionContainer { Text(link, color = c.link, fontSize = 14.sp) }
                    Text("Anyone with this link can open the file without signing in, until you revoke it.", color = c.quiet, fontSize = 15.sp)
                } else if (loaded) {
                    Text("Anyone with the link will be able to open this file without signing in. You can revoke it at any time.", color = c.quiet, fontSize = 15.sp)
                    if (!Repo.api.session.cloud) Text("It will lead to ${Repo.api.session.url}, so they have to be able to reach that address.", color = c.quiet, fontSize = 15.sp)
                } else if (failed.isEmpty()) {
                    Text("Loading…", color = c.quiet, fontSize = 15.sp)
                }
                if (failed.isNotEmpty()) Text(failed, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, c.danger, fontSize = 15.sp)
            }
        },
        confirmButton = {
            if (link != null) {
                TextButton({ copy(context, link) }) { Text("Copy link", color = c.link) }
            } else if (loaded) {
                TextButton({ run { token = createShare(f) } }, enabled = !busy) { Text("Create link", color = c.link) }
            } else if (failed.isNotEmpty()) {
                TextButton(::load) { Text("Try again", color = c.link) }
            }
        },
        dismissButton = {
            if (link != null) {
                TextButton({
                    ask = Question("Revoke this link? It stops working for everyone who has it.", "Revoke") {
                        run {
                            revokeShare(f.id)
                            token = null
                        }
                    }
                }, enabled = !busy) { Text("Revoke", color = c.danger) }
            }
            TextButton(close) { Text("Close") }
        },
    )
    ask?.let { Ask(it) { ask = null } }
}
