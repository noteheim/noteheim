package com.noteheim.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noteheim.app.Message

/** Above the chat: the note that was pinned last, and how many there are. */
@Composable
fun PinBar(pinned: List<Message>, open: Boolean, press: () -> Unit) {
    val c = LocalPalette.current
    // On its way out it still says what was there.
    val kept = remember { arrayOf(pinned) }
    if (pinned.isNotEmpty()) kept[0] = pinned
    val last = kept[0].firstOrNull() ?: return
    Row(
        Modifier.fillMaxWidth().clickable(onClickLabel = if (kept[0].size > 1) "Show all pinned messages" else "Go to the message", onClick = press).heightIn(min = 48.dp).padding(horizontal = 16.dp),
        Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
    ) {
        Icon(Icons.tack.value, "Pinned message", Modifier.size(18.dp), c.quiet)
        Text(remember(last) { line(last, "") }, Modifier.weight(1f), c.ink, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (kept[0].size > 1) {
            Text("${kept[0].size}", color = c.quiet, fontSize = 13.sp)
            Icon((if (open) Icons.older else Icons.newer).value, null, Modifier.size(18.dp), c.quiet)
        }
    }
}

/** All of them over the top of the chat, one line each. */
@Composable
fun PinList(pinned: List<Message>, pick: (Message) -> Unit) {
    val c = LocalPalette.current
    BoxWithConstraints(Modifier.fillMaxWidth(), Alignment.TopCenter) {
        val shape = RoundedCornerShape(bottomStart = 14.dp, bottomEnd = 14.dp)
        LazyColumn(Modifier.widthIn(max = 760.dp).fillMaxWidth().heightIn(max = maxHeight * .45f).shadow(6.dp, shape).background(c.bar, shape)) {
            itemsIndexed(pinned, { _, m -> m.id }) { i, m ->
                if (i > 0) HorizontalDivider(color = c.staff)
                NoteRow(m, remember(m) { line(m, "") }, false) { pick(m) }
            }
        }
    }
}
