package com.noteheim.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noteheim.app.Checklist
import com.noteheim.app.EMPTY_LIST
import com.noteheim.app.Entry
import com.noteheim.app.Message
import com.noteheim.app.Repo
import com.noteheim.app.checklistOf
import com.noteheim.app.formatList
import com.noteheim.app.mergeRows
import com.noteheim.app.pasted
import com.noteheim.app.retick
import com.noteheim.app.tidy
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Editing a checklist, a new one without an [id]. The items are one text field with a line for each, so everything that
 * works in text works here too: a new line, going back over it, pasting, selecting several, any keyboard. Everything is
 * saved while it's open. The same as web/src/ui/Items.svelte.
 */
class ListEditor(id: String?, body: String, /** It starts with a new item. */ val add: Boolean) {
    var id by mutableStateOf(id)
        private set
    private val created = id == null

    /** What this and the other devices last agreed on. */
    private var base = body

    /** Lines from an older app become items here. */
    private fun read(body: String) = checklistOf(body).let { l -> l.copy(rows = l.rows.map { it.copy(done = it.done == true) }) }
    private val first = read(body).let { l -> if (l.rows.isEmpty() || add && l.rows.last().text.isNotEmpty()) l.copy(rows = l.rows + Entry("")) else l }
    val title = TextFieldState(first.title)
    val items = TextFieldState(text(first.rows))
    private var ticked by mutableStateOf(first.rows)

    /** The items as they are in the field now. */
    val rows by derivedStateOf { retick(ticked, items.text.split("\n")) }
    private var seen = first.title to text(first.rows)
    private var dirty = false

    /** Lines that were pasted with a tick. */
    private var marked = emptySet<Int>()

    private fun text(rows: List<Entry>) = rows.joinToString("\n") { it.text }

    /** After every change of the text. */
    fun typed() {
        val now = title.text.toString() to items.text.toString()
        if (now == seen) return
        seen = now
        ticked = rows.mapIndexed { i, r -> if (i in marked) r.copy(done = r.text.isNotEmpty()) else r }
        marked = emptySet()
        dirty = true
    }

    fun flush() {
        typed()
        if (!dirty) return
        dirty = false
        val now = formatList(tidy(Checklist(title.text.toString(), rows)))
        val note = id
        if (now == base || note == null && now == EMPTY_LIST) return
        if (note != null) Repo.editList(note, base, now) else id = Repo.send(now)
        base = now
    }

    fun close() {
        flush()
        // Everything was deleted again.
        if (created && base == EMPTY_LIST) id?.let(Repo::delete)
    }

    /** Enter at the end does the same. */
    fun append() = items.edit {
        append("\n")
        selection = TextRange(length)
    }

    fun check(i: Int) {
        typed()
        ticked = rows.mapIndexed { at, r -> if (at == i) r.copy(done = r.done != true) else r }
        dirty = true
        flush()
    }

    fun move(from: Int, to: Int): Boolean {
        typed()
        if (from == to || to !in rows.indices || from !in rows.indices) return false
        val order = rows.indices.toMutableList().apply { add(to, removeAt(from)) }
        show(order.map { rows[it] }, order)
        dirty = true
        return true
    }

    /** Changes from other people and devices, also while somebody is typing here. */
    fun absorb(body: String) {
        if (body == base) return
        typed()
        val was = read(base)
        val now = read(body)
        base = body
        if (title.text.toString() == was.title) title.setTextAndPlaceCursorAtEnd(now.title)
        val merged = mergeRows(was.rows, rows, now.rows)
        show(merged.map { it.row }.ifEmpty { listOf(Entry("")) }, merged.map { it.from })
    }

    /** Other rows. The cursor stays in its line, [from] says which one that was. */
    private fun show(next: List<Entry>, from: List<Int>) {
        val before = items.text.toString()
        val after = text(next)
        if (after != before) items.edit {
            fun moved(at: Int): Int {
                val line = before.substring(0, at).count { it == '\n' }
                val column = at - (before.lastIndexOf('\n', at - 1) + 1)
                val to = from.indexOf(line).let { if (it < 0) minOf(line, next.lastIndex) else it }
                return next.take(to).sumOf { it.text.length + 1 } + minOf(column, next[to].text.length)
            }
            val cursor = TextRange(moved(selection.start), moved(selection.end))
            replace(0, length, after)
            selection = cursor
        }
        ticked = next
        seen = title.text.toString() to after
    }

    val input = InputTransformation {
        if (changes.changeCount != 1) return@InputTransformation
        val range = changes.getRange(0)
        val at = changes.getOriginalRange(0)
        val added = asCharSequence().substring(range.start, range.end)
        val line = originalText.lastIndexOf('\n', at.start - 1) + 1
        if (added == "\n") {
            // Another empty item right next to one is never what somebody wants.
            if (at.collapsed && originalText.substring(line).substringBefore('\n').isBlank()) revertAllChanges()
        } else if (!at.collapsed && added.indexOf('\n') == added.lastIndex) {
            // Enter while the keyboard corrects the last word: both come as one change, and it isn't a pasted list.
        } else if (added.length > 1 && ('\n' in added || added[0] in "-*+•☐☑✓✅[")) {
            val lines = pasted(added)
            val plain = text(lines)
            if (plain != added) replace(range.start, range.end, plain)
            val number = originalText.substring(0, at.start).count { it == '\n' }
            marked = lines.indices.filter { lines[it].done == true && (it > 0 || line == at.start) }.mapTo(HashSet()) { number + it }
        }
    }
}

/** Where the lines of the text begin, as lines on the screen. A long item has several there. */
private fun TextLayoutResult.starts(): List<Int> {
    val text = layoutInput.text.text
    return buildList {
        var at = 0
        while (true) {
            add(getLineForOffset(at))
            at = text.indexOf('\n', at) + 1
            if (at == 0) break
        }
    }
}

@Composable
fun ListScreen(editor: ListEditor, close: () -> Unit) {
    val c = LocalPalette.current
    val scroll = rememberScrollState()
    val focus = remember { FocusRequester() }
    BackHandler(onBack = close)
    LaunchedEffect(editor) { if (editor.add) focus.requestFocus() }
    LaunchedEffect(editor) {
        snapshotFlow { editor.title.text to editor.items.text }.collectLatest {
            editor.typed()
            delay(1000)
            editor.flush()
        }
    }

    Column(Modifier.fillMaxSize().background(c.bar).pointerInput(Unit) { detectTapGestures { } }.windowInsetsPadding(WindowInsets.safeDrawing), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(close) { Icon(Icons.back.value, "Done") }
            Text("Checklist", Modifier.padding(start = 6.dp).semantics { heading() }, c.quiet, fontSize = 16.sp)
        }
        Column(
            Modifier.widthIn(max = 620.dp).fillMaxWidth().weight(1f)
                // Next to the items: the end of the last one.
                .pointerInput(editor) {
                    detectTapGestures {
                        editor.items.edit { selection = TextRange(length) }
                        focus.requestFocus()
                    }
                }
                .verticalScroll(scroll),
        ) {
            BasicTextField(
                editor.title,
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).semantics { contentDescription = "Title" },
                textStyle = LocalTextStyle.current.merge(color = c.ink, fontSize = 20.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold),
                cursorBrush = SolidColor(c.link),
                lineLimits = TextFieldLineLimits.SingleLine,
                keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences, imeAction = ImeAction.Next),
                onKeyboardAction = {
                    editor.items.edit { selection = TextRange.Zero }
                    focus.requestFocus()
                },
                decorator = { field ->
                    if (editor.title.text.isEmpty()) Text("Title", color = c.quiet, fontSize = 20.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold)
                    field()
                },
            )
            Items(editor, Modifier.focusRequester(focus))
            AnimatedVisibility(editor.rows.last().text.isNotBlank(), enter = fadeIn(tween(150)), exit = fadeOut(tween(120))) { Row(
                Modifier.clickable {
                    editor.append()
                    focus.requestFocus()
                }.heightIn(min = 44.dp).padding(start = 16.dp, end = 16.dp),
                Arrangement.spacedBy(12.dp),
                Alignment.CenterVertically,
            ) {
                Icon(Icons.plus.value, null, Modifier.size(20.dp), c.quiet)
                Text("Add item", color = c.quiet, fontSize = 17.sp)
            } }
            Spacer(Modifier.height(24.dp))
        }
    }
}

private val LEFT = 48.dp
private val RIGHT = 44.dp

@Composable
private fun Items(editor: ListEditor, modifier: Modifier) {
    val c = LocalPalette.current
    var layout by remember { mutableStateOf<() -> TextLayoutResult?>({ null }) }
    /** The line that is being moved by its handle. */
    var dragged by remember { mutableIntStateOf(-1) }
    val view = remember { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    val style = LocalTextStyle.current.merge(color = c.ink, fontSize = 17.sp, lineHeight = 36.sp)
    val line by remember { derivedStateOf { layout()?.getLineBottom(0) ?: 1f } }
    // The cursor is as high as a line, much more than its text. This paints only the middle of every line.
    val cursor = remember(line, c) {
        Brush.verticalGradient(
            .19f to Color.Transparent, .19f to c.link, .81f to c.link, .81f to Color.Transparent,
            endY = line, tileMode = TileMode.Repeated,
        )
    }
    Box(
        Modifier.fillMaxWidth().bringIntoViewRequester(view).drawBehind {
            val l = layout() ?: return@drawBehind
            val starts = l.starts()
            starts.forEachIndexed { i, line ->
                val top = l.getLineTop(line)
                val end = if (i < starts.lastIndex) l.getLineTop(starts[i + 1]) else size.height
                if (i == dragged) drawRect(Marigold.copy(alpha = .26f), Offset(0f, top), Size(size.width, end - top))
                // Otherwise the lines of a long item look like several.
                if (i > 0) drawLine(c.quiet.copy(alpha = .2f), Offset(LEFT.toPx(), top), Offset(size.width - 16.dp.toPx(), top), 1.dp.toPx())
                if (starts.size > 1) for (dot in 0..5) {
                    val middle = Offset(size.width - RIGHT.toPx() / 2, (top + l.getLineBottom(line)) / 2)
                    drawCircle(c.quiet.copy(alpha = .6f), 1.5.dp.toPx(), middle + Offset((dot % 2 * 6 - 3).dp.toPx(), (dot / 2 * 6 - 6).dp.toPx()))
                }
            }
        },
    ) {
        BasicTextField(
            editor.items,
            modifier.fillMaxWidth().padding(start = LEFT, end = RIGHT).semantics { contentDescription = "Items, one on each line" },
            inputTransformation = editor.input,
            textStyle = style,
            cursorBrush = cursor,
            lineLimits = TextFieldLineLimits.MultiLine(),
            keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences),
            onTextLayout = { layout = it },
            outputTransformation = OutputTransformation {
                var at = 0
                for (r in editor.rows) {
                    if (r.done == true) addStyle(SpanStyle(c.quiet, textDecoration = TextDecoration.LineThrough), at, minOf(at + r.text.length, length))
                    at += r.text.length + 1
                }
            },
            decorator = { field ->
                if (editor.items.text.isEmpty()) Text("Add an item", color = c.quiet, style = style)
                field()
            },
        )
        val rows = editor.rows
        Layout({
            rows.forEachIndexed { i, r ->
                Box(
                    Modifier.size(LEFT, 44.dp)
                        .toggleable(r.done == true, enabled = r.text.isNotBlank(), role = Role.Checkbox) { editor.check(i) }
                        .semantics {
                            contentDescription = r.text.ifBlank { "New item" }
                            customActions = listOf(-1 to "Move up", 1 to "Move down").filter { i + it.first in rows.indices }.map { (step, name) ->
                                CustomAccessibilityAction(name) { editor.move(i, i + step).also { editor.flush() } }
                            }
                        },
                    Alignment.Center,
                ) { Tick(r.done == true, r.text.isNotBlank()) }
            }
        }, Modifier.matchParentSize()) { ticks, space ->
            val l = layout()
            val starts = l?.starts().orEmpty()
            val all = ticks.map { it.measure(Constraints()) }
            layout(space.maxWidth, space.maxHeight) {
                all.zip(starts).forEach { (tick, line) -> tick.place(0, ((l!!.getLineTop(line) + l.getLineBottom(line) - tick.height) / 2).toInt()) }
            }
        }
        Box(Modifier.matchParentSize()) {
            Box(
                Modifier.align(Alignment.CenterEnd).width(RIGHT).fillMaxHeight().pointerInput(editor) {
                    /** Further than half of the next one, otherwise two of different heights would change places all the time. */
                    fun line(y: Float, near: Int): Int {
                        val l = layout() ?: return near
                        val tops = l.starts().map(l::getLineTop) + l.size.height.toFloat()
                        fun middle(i: Int) = (tops[i] + tops[i + 1]) / 2
                        var to = near
                        while (to + 2 < tops.size && y > middle(to + 1)) to++
                        while (to > 0 && y < middle(to - 1)) to--
                        return to
                    }
                    fun drop() {
                        dragged = -1
                        editor.flush()
                    }
                    detectDragGestures(
                        onDragStart = { at ->
                            val l = layout()
                            if (l != null && editor.rows.size > 1) dragged = l.starts().indexOfLast { l.getLineTop(it) <= at.y }
                        },
                        onDragEnd = ::drop, onDragCancel = ::drop,
                    ) { change, _ ->
                        change.consume()
                        if (dragged < 0) return@detectDragGestures
                        val to = line(change.position.y, dragged)
                        if (!editor.move(dragged, to)) return@detectDragGestures
                        dragged = to
                        // A long list scrolls along.
                        val y = change.position.y
                        scope.launch { view.bringIntoView(Rect(0f, y - 72.dp.toPx(), 1f, y + 72.dp.toPx())) }
                    }
                },
            )
        }
    }
}

@Composable
fun Tick(done: Boolean, enabled: Boolean = true, round: Boolean = false) {
    val shape = RoundedCornerShape(if (round) 10.dp else 6.dp)
    val c = LocalPalette.current
    val on by animateFloatAsState(if (done) 1f else 0f, tween(120))
    Box(
        Modifier.size(20.dp).then(if (on < 1) Modifier.border(2.dp, c.quietOnNote.copy(alpha = if (enabled) 1f else .45f), shape) else Modifier).background(Marigold.copy(alpha = on), shape),
        Alignment.Center,
    ) { if (on > 0) Icon(Icons.check.value, null, Modifier.size(16.dp).scale(on), OnMarigold) }
}

/** Text in the chat with its links, but without blocks. */
@Composable
fun Line(text: String, selecting: Boolean, modifier: Modifier = Modifier, done: Boolean = false, weight: FontWeight? = null) {
    val c = LocalPalette.current
    val rich = remember(text, c, selecting) {
        buildAnnotatedString { for (p in parse(text, c, links = !selecting)) if (p is Part.Rich) append(p.text) else append((p as Part.Block).text) }
    }
    Text(marked(rich), modifier, if (done) c.quietOnNote else c.ink, fontSize = 16.sp, lineHeight = 22.sp, fontWeight = weight, textDecoration = TextDecoration.LineThrough.takeIf { done })
}

/** One or two more aren't worth a button. */
private const val SHOWN = 10

/** A checklist in the chat. [press] is for holding it, and for tapping while several notes are being selected. */
@Composable
fun Checks(list: Checklist, m: Message, selecting: Boolean, tap: () -> Unit, press: () -> Unit, open: (add: Boolean) -> Unit, stamp: @Composable () -> Unit) {
    val c = LocalPalette.current
    val searching = LocalSearch.current.isNotEmpty()
    val items = list.rows.filter { it.done != null && it.text.isNotEmpty() }
    fun does(click: () -> Unit) = Modifier.combinedClickable(onLongClick = press) { if (selecting) tap() else click() }

    if (list.title.isNotEmpty()) Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(14.dp)) {
        Text(marked(list.title), Modifier.weight(1f).alignByBaseline(), c.ink, fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold)
        if (items.isNotEmpty()) Text("${items.count { it.done == true }} of ${items.size}", Modifier.alignByBaseline(), c.quietOnNote, fontSize = 13.sp)
    }
    val shown = if (searching || list.rows.size <= SHOWN + 2) list.rows else list.rows.take(SHOWN)
    shown.forEachIndexed { i, r ->
        if (r.done == null) Line(r.text, selecting, Modifier.padding(vertical = 9.dp))
        else if (r.text.isNotEmpty()) Row(
            Modifier.fillMaxWidth().then(does {
                Repo.editList(m.id, m.body, formatList(list.copy(rows = list.rows.mapIndexed { at, row -> if (at == i) row.copy(done = !r.done) else row })))
            }).semantics {
                role = Role.Checkbox
                toggleableState = ToggleableState(r.done)
            }.padding(vertical = 9.dp),
            Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.padding(top = 1.dp)) { Tick(r.done) }
            Line(r.text, selecting, Modifier.weight(1f), r.done)
        }
    }
    if (shown.size < list.rows.size) Text("Show all ${list.rows.size}", Modifier.fillMaxWidth().then(does { open(false) }).padding(vertical = 10.dp), c.link, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.Bottom) {
        Row(does { open(true) }.heightIn(min = 40.dp).padding(end = 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            Icon(Icons.plus.value, null, Modifier.size(20.dp), c.quietOnNote)
            Text("Add item", color = c.quietOnNote, fontSize = 16.sp)
        }
        stamp()
    }
}
