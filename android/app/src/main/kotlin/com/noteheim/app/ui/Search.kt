package com.noteheim.app.ui

import android.app.DatePickerDialog
import android.content.Context
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noteheim.app.FOUND
import com.noteheim.app.Message
import com.noteheim.app.Repo
import com.noteheim.app.overlay
import com.noteheim.app.parseSnippet
import com.noteheim.app.readable
import com.noteheim.app.unmarked
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Calendar
import java.util.Date
import kotlin.math.max

/** What is looked for in the chat, and which match is shown there. */
class Search(private val ui: Ui, private val scope: CoroutineScope) {
    /** The one that is on the screen, of the chat or of the archive. */
    lateinit var list: LazyListState
    var on by mutableStateOf(false)
    val query = TextFieldState()

    /** Null before anything was searched. */
    var results by mutableStateOf<List<Message>?>(null)
        private set

    /** The match being shown, 0 is the newest. */
    private var at by mutableIntStateOf(0)

    /** The list of matches is open. */
    var listing by mutableStateOf(false)

    /** Only snippets, also all of them. There is a button for it when there are [any]. */
    var only by mutableStateOf(false)
    var any by mutableStateOf(false)
        private set

    /** The archive is open, and not the chat. */
    var archived by mutableStateOf(false)

    /** Something is in the archive. */
    private var stashed by mutableStateOf(false)

    /** There is a button that opens the archive, until something is searched. */
    val shelf get() = stashed && !archived && results == null

    /** The loaded notes with unsent changes, and which of them are on the screen, newest first. */
    var all by mutableStateOf(emptyList<Message>(), referentialEqualityPolicy())
    var chat by mutableStateOf(emptyList<Message>(), referentialEqualityPolicy())

    /** See [Repo.gone]. Also those whose deletion is not sent yet. */
    var gone by mutableStateOf(emptySet<String>())

    /** The matches as they are on this phone now: with unsent edits, and without the deleted ones. */
    val found by derivedStateOf {
        val results = results ?: return@derivedStateOf emptyList()
        val here = all.associateBy { it.id }
        results.mapNotNull { m -> here[m.id] ?: m.takeIf { it.id !in gone } }
    }
    val index get() = minOf(at, found.lastIndex)
    val current get() = found.getOrNull(index)
    val covers get() = on && listing && (results != null || (any || shelf) && query.text.isBlank())
    private var jumping: Job? = null

    fun open() {
        clear()
        on = true
    }

    fun close() {
        on = false
        listing = false
        jumping?.cancel()
        ui.highlight = ""
    }

    /** Only after it has left the screen, so that it doesn't change on the way. */
    suspend fun forget() {
        delay(200)
        clear()
    }

    private fun clear() {
        only = false
        query.edit { replace(0, length, "") }
        results = null
    }

    /** Searches for as long as it's open. */
    suspend fun run() {
        any = Repo.anySnippet()
        var shown = "" to false
        // Searches again when the last of the older notes arrives.
        combine(snapshotFlow { query.text.trim().toString() to only }, Repo.complete) { what, _ -> what }.collect { what ->
            // collect waits for each search to finish, so results can't arrive out of order.
            val (q, some) = what
            stashed = Repo.anyArchived()
            if (q.isEmpty() && !some) {
                results = null
                return@collect
            }
            delay(150)
            if (q != query.text.trim().toString()) return@collect
            val newest = Repo.search(q, some)
            val same = if (what == shown && results != null) newest.indexOfFirst { it.id == current?.id } else -1
            results = newest
            shown = what
            if (same >= 0) at = same else {
                listing = true
                go(0, newest, turn = false)
            }
        }
    }

    /** Shows a match in the chat or in the archive. Higher numbers are older. Only typing doesn't [turn] from one to the other. */
    fun go(to: Int, matches: List<Message> = found, turn: Boolean = true) {
        at = to.coerceIn(0, maxOf(0, matches.lastIndex))
        matches.getOrNull(at)?.let { jump(it, turn) }
    }

    fun pick(i: Int) {
        listing = false
        go(i)
        if (only) found.getOrNull(i)?.let { ui.openSnippet(it) }
    }

    /** Loads the notes around one, and puts it where the list of matches doesn't cover it. */
    fun jump(m: Message, turn: Boolean = true) {
        jumping?.cancel()
        jumping = scope.launch {
            val inside = Repo.find(m.id)?.archived_at != null
            if (inside != (Repo.archive.value != null)) {
                if (!turn) return@launch
                if (inside) Repo.openArchive() else Repo.archive.value = null
            }
            reveal(m)
        }
    }

    private suspend fun reveal(m: Message) {
        if (Repo.archive.value == null) Repo.jump(m.created_at)
        withTimeoutOrNull(1000) { snapshotFlow { chat.any { it.id == m.id } }.first { it } } ?: return
        withFrameNanos { } // it's in the list now, and so is the padding for the list of matches
        list.scrollToItem(chat.indexOfFirst { it.id == m.id }, -list.layoutInfo.viewportSize.height / if (listing) 6 else 3)
        ui.highlight = m.id
        delay(1700)
        ui.highlight = ""
    }

    fun goToDay(context: Context) {
        listing = false
        val now = Calendar.getInstance()
        DatePickerDialog(context, { _, year, month, day ->
            val time = Calendar.getInstance().run {
                clear()
                set(year, month, day)
                timeInMillis
            }
            jumping?.cancel()
            jumping = scope.launch {
                val archived = Repo.archive.value
                if (archived == null) Repo.jump(time)
                val all = overlay(archived ?: Repo.messages.value, Repo.outbox.value).filter { (it.archived_at != null) == (archived != null) }
                (all.find { it.created_at >= time } ?: all.lastOrNull())?.let { reveal(it) }
            }
        }, now.get(Calendar.YEAR), now.get(Calendar.MONTH), now.get(Calendar.DAY_OF_MONTH)).apply { datePicker.maxDate = now.timeInMillis }.show()
    }
}

@Composable
fun RowScope.SearchBar(search: Search, complete: Boolean, focus: FocusManager) {
    val context = LocalContext.current
    val found = search.found
    val index = search.index
    IconButton(search::close) { Icon(Icons.back.value, "Close search") }
    SearchField(search.query, Modifier.weight(1f), { search.listing = true }) {
        focus.clearFocus()
        search.pick(maxOf(0, index))
    }
    if (found.isNotEmpty()) {
        IconButton({ search.go(index + 1) }, enabled = index < found.lastIndex) { Icon(Icons.older.value, "Older match") }
        Text("${index + 1} of ${found.size}${if (complete && found.size < FOUND) "" else "+"}", color = LocalPalette.current.quiet, fontSize = 14.sp, maxLines = 1)
        IconButton({ search.go(index - 1) }, enabled = index > 0) { Icon(Icons.newer.value, "Newer match") }
    } else IconButton({
        focus.clearFocus()
        search.goToDay(context)
    }) { Icon(Icons.calendar.value, "Go to a date") }
}

/** The matches over the top of the chat, one line each. */
@Composable
fun Matches(search: Search, complete: Boolean, archive: () -> Unit, pick: (Int) -> Unit) {
    val c = LocalPalette.current
    val rows = rememberLazyListState()
    val found = search.found
    val index = search.index
    val query = search.query.text.toString()
    val only = search.only
    LaunchedEffect(index, found) {
        val shown = rows.layoutInfo.visibleItemsInfo
        if (index >= 0 && (index <= (shown.firstOrNull()?.index ?: 0) || index >= (shown.lastOrNull()?.index ?: 0))) rows.animateScrollToItem(maxOf(0, index - 1))
    }
    BoxWithConstraints(Modifier.fillMaxWidth(), Alignment.TopCenter) {
        val shape = RoundedCornerShape(bottomStart = 14.dp, bottomEnd = 14.dp)
        Column(Modifier.widthIn(max = 760.dp).fillMaxWidth().shadow(6.dp, shape).background(c.bar, shape).smooth()) {
            if (search.any || search.shelf) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), Arrangement.spacedBy(8.dp)) {
                    if (search.any) Chip(Icons.snippet.value, "Snippets", if (only) OnMarigold else c.ink, Modifier.background(if (only) Marigold else c.field).toggleable(only, role = Role.Button) { search.only = !only })
                    if (search.shelf) Chip(Icons.archive.value, "Archive", c.ink, Modifier.background(c.field).clickable(role = Role.Button, onClick = archive))
                }
                if (search.results != null) HorizontalDivider(color = c.staff)
            }
            if (search.results != null && found.isEmpty()) {
                Text(if (complete) "Nothing found" else "Nothing found yet, older notes are still on their way to this phone.", Modifier.padding(16.dp, 14.dp), c.quiet)
            }
            LazyColumn(Modifier.heightIn(max = this@BoxWithConstraints.maxHeight * .45f), rows) {
                itemsIndexed(found, { _, m -> m.id }) { i, m ->
                    if (i > 0) HorizontalDivider(color = c.staff)
                    NoteRow(m, remember(m, query, only) { line(m, query, only) }, i == index) { pick(i) }
                }
                if (found.isNotEmpty() && !complete) item { Text("Older notes are still on their way to this phone.", Modifier.padding(16.dp, 14.dp), c.quiet) }
            }
        }
    }
}

/** A note in a list over the chat. */
@Composable
fun NoteRow(m: Message, text: AnnotatedString, chosen: Boolean, pick: () -> Unit) {
    val c = LocalPalette.current
    val context = LocalContext.current
    Row(
        Modifier.fillMaxWidth().background(if (chosen) Marigold.copy(alpha = .26f) else Color.Transparent)
            .semantics { selected = chosen }.clickable(onClick = pick).heightIn(min = 48.dp).padding(horizontal = 16.dp),
        Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
    ) {
        Text(text, Modifier.weight(1f), c.ink, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (m.archived_at != null) Icon(Icons.archive.value, "In the archive", Modifier.size(16.dp), c.quiet)
        Text(remember(m.created_at, LocalToday.current) { (if (DateUtils.isToday(m.created_at)) DateFormat.getTimeFormat(context) else DateFormat.getDateFormat(context)).format(Date(m.created_at)) }, color = c.quiet, fontSize = 13.sp, maxLines = 1)
    }
}

@Composable
private fun Chip(icon: ImageVector, text: String, color: Color, modifier: Modifier) = Row(
    Modifier.clip(CircleShape).then(modifier).heightIn(min = 40.dp).padding(start = 12.dp, end = 16.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
) {
    Icon(icon, null, Modifier.size(18.dp), color)
    Text(text, color = color, fontSize = 15.sp)
}

/** One line that starts shortly before the match. With [titled] it's one of a snippet, whose title is always there. */
fun line(m: Message, query: String, titled: Boolean = false): AnnotatedString = buildAnnotatedString {
    val s = if (titled) parseSnippet(m) else null
    if (s == null) return@buildAnnotatedString append(line(m, query))
    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(s.title.ifEmpty { "Snippet" }) }
    append("  ")
    append(line(m.copy(body = unmarked(s.text)), query))
}

private fun line(m: Message, query: String): String {
    val all = listOfNotNull(m.preview?.title, m.preview?.description, readable(m.body)) + m.files.map { it.name }
    val s = all.filter { it.isNotEmpty() }.joinToString(" ").replace(Regex("\\s+"), " ")
    return excerpt(s, query)
}

@Composable
private fun SearchField(query: TextFieldState, modifier: Modifier, focused: () -> Unit, done: () -> Unit) {
    val c = LocalPalette.current
    val focus = remember { FocusRequester() }
    // Not when it comes back after a selection was cancelled.
    LaunchedEffect(Unit) { if (query.text.isEmpty()) focus.requestFocus() }
    BasicTextField(
        query,
        modifier.focusRequester(focus).onFocusChanged { if (it.isFocused) focused() }.padding(end = 8.dp).background(c.field, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 9.dp),
        textStyle = LocalTextStyle.current.merge(color = c.ink, fontSize = 16.sp),
        cursorBrush = SolidColor(c.link),
        lineLimits = TextFieldLineLimits.SingleLine,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        onKeyboardAction = { done() },
        decorator = { field ->
            if (query.text.isEmpty()) Text("Search messages and files", color = c.quiet, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            field()
        },
    )
}
