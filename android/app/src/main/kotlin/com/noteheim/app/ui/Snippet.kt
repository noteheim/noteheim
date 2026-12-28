package com.noteheim.app.ui

import android.view.ViewGroup
import android.widget.ScrollView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.noteheim.app.Change
import com.noteheim.app.Draft
import com.noteheim.app.Message
import com.noteheim.app.Op
import com.noteheim.app.Prefix
import com.noteheim.app.Repo
import com.noteheim.app.Snippet
import com.noteheim.app.addTable
import com.noteheim.app.at
import com.noteheim.app.each
import com.noteheim.app.fileName
import com.noteheim.app.formatSnippet
import com.noteheim.app.link
import com.noteheim.app.mark
import com.noteheim.app.mergeText
import com.noteheim.app.parseMarkdown
import com.noteheim.app.parseSnippet
import com.noteheim.app.prefix
import com.noteheim.app.toSnippet
import com.noteheim.app.toggle
import com.noteheim.app.word
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.commonmark.node.Node
import java.io.IOException
import java.util.UUID

/** Every save counts, on the server and in the battery of all other devices. In between, the text is safe on this phone. */
private const val AFTER = 3000L
private const val EVERY = 20_000L

/** A snippet that is open, a new one without a note, which may start with a [body]. The same as web/src/ui/Snippet.svelte. */
class SnippetEditor(m: Message?, body: String, write: Boolean) {
    private val created = m == null
    val id = m?.id ?: UUID.randomUUID().toString()

    /** What this and the other devices last agreed on, null before the first time. */
    private var base by mutableStateOf(m?.body)
    val fresh get() = base == null

    private fun read(body: String) = body.replace("\r\n", "\n").let { parseSnippet(it) ?: Snippet("", it) }
    private val first = if (m == null) toSnippet(body) else read(m.body)
    val title = TextFieldState(first.title)
    var text by mutableStateOf(first.text)
        private set

    /** Where the text is written, once somebody has done that. It stays while they read, with what can be undone. */
    var field: Field? = null

    /** The same, made while somebody still reads. */
    var prepared: Prepared? = null
    var cursor = if (m == null) IntRange(first.text.length, first.text.length) else 0..0
    var writing by mutableStateOf(write)

    private var seen = if (m == null) Snippet("", "") else first
    var dirty by mutableStateOf(false)
        private set
    private var since = 0L
    private var saved = 0L
    private val blank get() = seen.title.isBlank() && seen.text.isBlank()

    /** Without a title there is nothing above the text either. */
    val whole get() = Snippet(title.text.toString(), text).let { if (it.title.isBlank()) it.text else formatSnippet(it) }

    /** After every change of the text. */
    fun typed(next: String = text) {
        text = next
        val now = Snippet(title.text.toString(), text)
        if (now == seen) return
        seen = now
        dirty = true
        if (since == 0L) since = System.currentTimeMillis()
    }

    fun keep() {
        if (dirty) Repo.keepDraft(Draft(id, base, formatSnippet(seen)))
    }

    /** How long the next save can wait. */
    fun rest(now: Long = System.currentTimeMillis()) = minOf(maxOf(AFTER, saved + EVERY - now), since + EVERY - now)

    fun flush() {
        typed()
        if (!dirty) return
        dirty = false
        since = 0
        val before = base
        val body = formatSnippet(seen)
        if (before != body && !(before == null && blank)) {
            saved = System.currentTimeMillis()
            base = body
            if (before == null) Repo.send(body, id = id) else Repo.editList(id, before, body)
        }
        Repo.keepDraft(null)
    }

    fun close() {
        flush()
        // Everything was deleted again.
        if (created && base != null && blank) Repo.delete(id)
    }

    /** It was deleted somewhere else. What was written meanwhile is a new note, under a new id, so it isn't deleted too. True if there is one. */
    fun gone(): Boolean {
        typed()
        if (dirty) Repo.send(formatSnippet(seen))
        Repo.keepDraft(null)
        return dirty
    }

    /** Changes from other devices, also while somebody writes here. */
    fun absorb(body: String) {
        val before = base
        if (before == null || body == before) return
        typed()
        val was = read(before)
        val now = read(body)
        base = body
        if (title.text.toString() == was.title) title.setTextAndPlaceCursorAtEnd(now.title)
        val next = mergeText(was.text, text, now.text)
        field?.absorb(next)
        text = next
        seen = Snippet(title.text.toString(), text)
    }

    fun check(at: Int) {
        val field = field
        if (field != null) field.check(at) else typed(toggle(text, at))
    }
}

private class Tool(val name: String, val icon: Lazy<androidx.compose.ui.graphics.vector.ImageVector>?, val run: (String, Int, Int) -> Change)

private val TOOLS = listOf(
    Tool("Bold", null) { a, f, t -> mark(a, f, t, "**") },
    Tool("Italic", null) { a, f, t -> mark(a, f, t, "_") },
    Tool("Heading", null) { a, f, t -> prefix(a, f, t, Prefix.Heading) },
    Tool("List", Icons.list) { a, f, t -> prefix(a, f, t, Prefix.Bullet) },
    Tool("Task", Icons.checklist) { a, f, t -> prefix(a, f, t, Prefix.Task) },
    Tool("Quote", Icons.quote) { a, f, t -> prefix(a, f, t, Prefix.Quote) },
    Tool("Link", Icons.link) { a, f, t -> link(a, f, t) },
    Tool("Table", Icons.table) { a, f, _ -> addTable(a, f) },
    Tool("Code", Icons.code) { a, f, t -> if ('\n' in a.substring(f, t)) Change(f, t, "```\n${a.substring(f, t)}\n```", f + 3) else mark(a, f, t, "`") },
)

/** [note] is what the chat shows of it, null before the first save. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SnippetScreen(editor: SnippetEditor, note: Message?, op: Op?, share: (Message) -> Unit, close: () -> Unit) {
    val c = LocalPalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val online by Repo.online.collectAsState()
    var words by remember { mutableIntStateOf(0) }
    val some = editor.title.text.isNotEmpty() || editor.text.isNotEmpty()
    /** Where the reader or the cursor goes after changing between reading and writing. */
    var place by remember { mutableIntStateOf(0) }
    /** Where the blocks on the screen are in the text. */
    var visible by remember { mutableStateOf(0..0) }
    fun leave() {
        editor.field?.hide()
        close()
    }
    BackHandler(onBack = ::leave)
    // The keyboard belongs to the search under this, or to the text that isn't here now.
    val focus = LocalFocusManager.current
    LaunchedEffect(editor.writing) { if (!editor.writing) focus.clearFocus() }
    LaunchedEffect(editor) {
        snapshotFlow { editor.title.text to editor.text }.collectLatest { (_, text) ->
            editor.typed()
            delay(300)
            editor.keep()
            words = withContext(Dispatchers.Default) { word.each(text).count() }
            if (!editor.dirty) return@collectLatest
            delay(editor.rest())
            editor.flush()
        }
    }
    LaunchedEffect(editor, editor.text, editor.writing, c) {
        if (!editor.writing && editor.field == null) editor.prepared = withContext(Dispatchers.Default) { Prepared(editor.text, c, context.resources.displayMetrics) }
    }
    val save = rememberLauncherForActivityResult(CreateDocument("text/markdown")) { uri ->
        if (uri != null) scope.launch {
            val all = editor.whole
            try {
                withContext(Dispatchers.IO) { (context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException()).use { it.write(all.toByteArray()) } }
                say(context, "Saved")
            } catch (_: IOException) {
                say(context, "The file couldn't be saved")
            }
        }
    }
    fun turn() {
        editor.field?.hide()
        if (editor.writing) place = editor.cursor.first
        else if (editor.cursor.first !in visible) editor.cursor = visible.first..visible.first
        editor.writing = !editor.writing
    }

    Column(Modifier.fillMaxSize().background(c.bar).pointerInput(Unit) { detectTapGestures { } }.windowInsetsPadding(WindowInsets.safeDrawing), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(::leave) { Icon(Icons.back.value, "Done") }
            Spacer(Modifier.weight(1f))
            IconButton({ copy(context, editor.whole) }, enabled = some) { Icon(Icons.copy.value, "Copy") }
            IconButton({ runCatching { save.launch(fileName(editor.title.text.toString())) }.onFailure { say(context, "There is no app for files") } }, enabled = some) { Icon(Icons.download.value, "Save as .md") }
            if (!Repo.local) IconButton({
                editor.flush()
                share(note!!)
            }, enabled = note != null && note.seq > 0) { Icon(Icons.link.value, "Public link") }
            Button(
                ::turn, Modifier.padding(start = 6.dp, end = 8.dp), contentPadding = PaddingValues(start = 12.dp, end = 16.dp),
                colors = if (editor.writing) ButtonDefaults.buttonColors(c.field, c.ink) else ButtonDefaults.buttonColors(Marigold, OnMarigold),
            ) {
                Icon((if (editor.writing) Icons.read else Icons.edit).value, null, Modifier.padding(end = 7.dp).size(18.dp))
                Text(if (editor.writing) "Read" else "Edit", fontWeight = FontWeight.SemiBold)
            }
        }
        val area = Modifier.widthIn(max = 720.dp).fillMaxWidth().weight(1f)
        if (editor.writing) Write(editor, area.then(arriving())) else Read(editor, place, { visible = it }, area.then(arriving()))
        Coming(Unit.takeIf { editor.writing }) { Column(horizontalAlignment = Alignment.CenterHorizontally) {
            HorizontalDivider(color = c.staff)
            Row(Modifier.widthIn(max = 480.dp).fillMaxWidth().padding(horizontal = 4.dp)) {
                for (t in TOOLS) IconButton({ editor.field?.change(t.run) }, Modifier.weight(1f)) {
                    if (t.icon != null) Icon(t.icon.value, t.name, Modifier.size(21.dp))
                    else Text(
                        t.name.take(1), Modifier.semantics { contentDescription = t.name }, c.ink, fontSize = 18.sp,
                        fontWeight = FontWeight.Bold.takeIf { t.name != "Italic" }, fontStyle = FontStyle.Italic.takeIf { t.name == "Italic" },
                    )
                }
            }
        } }
        if (!WindowInsets.isImeVisible || op?.error != null) {
            HorizontalDivider(color = c.staff)
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 7.dp), Arrangement.spacedBy(16.dp, Alignment.End)) {
                Text("%,d %s".format(words, if (words == 1) "word" else "words"), Modifier.weight(1f), c.quiet, fontSize = 13.sp)
                val status = op?.error ?: if (!editor.dirty && op == null) (if (editor.fresh) "" else "Saved") else if (online || Repo.local) "Saving…" else "Saved on this phone"
                Text(status, color = if (op?.error != null) c.danger else c.quiet, fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun Write(editor: SnippetEditor, modifier: Modifier) {
    val c = LocalPalette.current
    val name = remember { FocusRequester() }
    val context = LocalContext.current
    val links = LocalUriHandler.current
    val field = remember(editor, c) {
        editor.field?.takeIf { it.context == context && it.palette == c }
            ?: Field(context, editor.prepared?.takeIf { it.text == editor.text && it.palette == c } ?: Prepared(editor.text, c, context.resources.displayMetrics), editor::typed, { from, to -> editor.cursor = minOf(from, to)..maxOf(from, to) }, links::openUri).also {
                editor.field = it
                editor.prepared = null
            }
    }
    LaunchedEffect(editor) { if (editor.fresh && editor.text.isEmpty()) name.requestFocus() else field.show(editor.cursor) }
    Column(modifier) {
        val large = LocalTextStyle.current.merge(color = c.ink, fontSize = 24.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold)
        BasicTextField(
            editor.title,
            Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 6.dp).focusRequester(name).semantics { contentDescription = "Title" },
            textStyle = large,
            cursorBrush = SolidColor(c.link),
            lineLimits = TextFieldLineLimits.SingleLine,
            keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences, imeAction = ImeAction.Next),
            onKeyboardAction = {
                field.show(0..0)
            },
            decorator = { inner ->
                if (editor.title.text.isEmpty()) Text("Title", color = c.quiet, style = large)
                inner()
            },
        )
        AndroidView({
            (field.parent as? ViewGroup)?.removeView(field)
            ScrollView(it).apply {
                isFillViewport = true
                addView(field)
            }
        }, Modifier.fillMaxWidth().weight(1f).clipToBounds())
    }
}

@Composable
private fun Read(editor: SnippetEditor, start: Int, visible: (IntRange) -> Unit, modifier: Modifier) {
    val c = LocalPalette.current
    val list = rememberLazyListState()
    val text = editor.text
    var blocks by remember { mutableStateOf<List<Node>?>(null) }
    LaunchedEffect(text) {
        val parsed = withContext(Dispatchers.Default) { pieces(parseMarkdown(text)) }
        val first = blocks == null
        blocks = parsed
        val at = parsed.indexOfLast { it.at in 0..start }
        if (first && start > 0 && at > 0) list.scrollToItem(at + 1) // the title is above them
    }
    val all = blocks ?: return Box(modifier)
    LaunchedEffect(all) {
        snapshotFlow { list.layoutInfo.visibleItemsInfo.run { (firstOrNull()?.index ?: 0) to (lastOrNull()?.index ?: 0) } }.collect { (a, b) ->
            val from = all.getOrNull(a - 1)?.at ?: 0
            visible(from..(all.getOrNull(b)?.at ?: Int.MAX_VALUE))
        }
    }
    val look = remember(c) { Look(17.sp, c.quiet, c.field, copies = true, tick = editor::check) }
    SelectionContainer(modifier) {
        LazyColumn(Modifier.fillMaxSize(), list, PaddingValues(start = 18.dp, end = 18.dp, top = 6.dp, bottom = 40.dp)) {
            item {
                if (editor.title.text.isNotBlank()) Text(
                    editor.title.text.toString(), Modifier.padding(bottom = 14.dp).semantics { heading() }, c.ink, fontSize = 26.sp, lineHeight = 33.sp, fontWeight = FontWeight.SemiBold,
                )
                if (editor.text.isBlank()) Text("Nothing here yet", color = c.quiet, fontSize = 17.sp)
            }
            itemsIndexed(all) { i, n -> Box(if (i == 0) Modifier else Modifier.padding(top = gap(all[i - 1], n))) { MarkdownBlock(n, look) } }
        }
    }
}

/** The chat stays fast, no matter how long the text is. */
private const val START = 1500
private val HEIGHT = 230.dp

/** A snippet in the chat: its title and how it starts, or the place that the search has found. */
@Composable
fun SnippetCard(s: Snippet, m: Message, selecting: Boolean, tap: () -> Unit, press: () -> Unit, open: () -> Unit, stamp: @Composable () -> Unit) {
    val c = LocalPalette.current
    val limit = with(LocalDensity.current) { HEIGHT.roundToPx() }
    val query = LocalSearch.current
    val from = remember(s, query) {
        val found = if (query.isEmpty()) 0 else matches(s.text, query).firstOrNull()?.first ?: 0
        if (found < 300) 0 else s.text.lastIndexOf('\n', found - 1) + 1
    }
    val shown = remember(s, from) {
        val part = s.text.drop(from).take(START)
        if (from + START < s.text.length) part.substringBeforeLast('\n', part) else part
    }
    val blocks = remember(shown) { parseMarkdown(shown) }
    var cut by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().combinedClickable(onClickLabel = "Open", onLongClick = press) { if (selecting) tap() else open() }) {
        if (s.title.isNotEmpty()) Text(marked(s.title), Modifier.padding(bottom = 4.dp), c.ink, fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold)
        else if (shown.isBlank()) Text("Empty snippet", color = c.quietOnNote, fontSize = 16.sp)
        val more = cut || from + shown.length < s.text.trimEnd().length
        val fade = if (!more) Modifier else Modifier.graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen).drawWithContent {
            drawContent()
            drawRect(Brush.verticalGradient(listOf(Color.Black, Color.Transparent), size.height - 56.dp.toPx(), size.height), blendMode = BlendMode.DstIn)
        }
        val look = Look(15.sp, c.quietOnNote, c.noteCode, links = !selecting, tick = if (selecting) null else { at -> Repo.editList(m.id, m.body, formatSnippet(s.copy(text = toggle(s.text, from + at)))) })
        Box(Modifier.fillMaxWidth().heightIn(max = HEIGHT).clipToBounds().then(fade)) {
            Blocks(blocks, look, Modifier.wrapContentHeight(Alignment.Top, unbounded = true).onSizeChanged { cut = it.height > limit })
        }
        Row(Modifier.fillMaxWidth().padding(top = 3.dp), Arrangement.End) { stamp() }
    }
}
