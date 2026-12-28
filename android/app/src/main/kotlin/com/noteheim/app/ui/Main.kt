package com.noteheim.app.ui

import android.Manifest
import android.app.Activity
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noteheim.app.ApiException
import com.noteheim.app.Entry
import com.noteheim.app.FileInfo
import com.noteheim.app.Kind
import com.noteheim.app.Live
import com.noteheim.app.Message
import com.noteheim.app.Repo
import com.noteheim.app.Shareable
import com.noteheim.app.Speech
import com.noteheim.app.Updates
import com.noteheim.app.coordinates
import com.noteheim.app.formatList
import com.noteheim.app.formatSnippet
import com.noteheim.app.isLive
import com.noteheim.app.isLong
import com.noteheim.app.mapsLink
import com.noteheim.app.openFile
import com.noteheim.app.overlay
import com.noteheim.app.parseList
import com.noteheim.app.parsePlace
import com.noteheim.app.parsePoll
import com.noteheim.app.parseSnippet
import com.noteheim.app.readable
import com.noteheim.app.tidy
import java.io.IOException
import java.util.Calendar
import java.util.Date
import kotlin.math.max
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import com.noteheim.app.toSnippet
import com.noteheim.app.unmarked

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Main(ui: Ui) {
    val c = LocalPalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val stored by Repo.messages.collectAsState()
    val outbox by Repo.outbox.collectAsState()
    val online by Repo.online.collectAsState()
    val complete by Repo.complete.collectAsState()
    val update by Updates.found.collectAsState()
    val updating by Updates.busy.collectAsState()
    // Newest first, because the list is laid out from the bottom.
    val messages = remember(stored, outbox) { overlay(stored, outbox).asReversed() }
    // Not saved: opening the app always starts at the newest message.
    val list = remember { LazyListState() }
    val query = remember { TextFieldState() }
    var searching by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<Message>?>(null) }
    /** The match being shown, 0 is the newest. */
    var at by remember { mutableIntStateOf(0) }
    /** The list of matches is open. */
    var listing by remember { mutableStateOf(false) }
    /** Only snippets, also all of them. There is a button for it when there are any. */
    var only by remember { mutableStateOf(false) }
    var any by remember { mutableStateOf(false) }
    var jumping by remember { mutableStateOf<Job?>(null) }
    val focus = LocalFocusManager.current
    var ask by remember { mutableStateOf<Question?>(null) }
    // The matches as they are on this phone now: with unsent edits, and without the deleted ones.
    val found = remember(results, messages) {
        val here = messages.associateBy { it.id }
        val oldest = stored.firstOrNull()?.created_at ?: Long.MAX_VALUE
        results.orEmpty().mapNotNull { m -> here[m.id] ?: m.takeIf { it.created_at < oldest } }
    }
    val index = minOf(at, found.lastIndex)
    val current by rememberUpdatedState(found.getOrNull(index)?.id)

    fun closeSearch() {
        searching = false
        only = false
        query.edit { replace(0, length, "") }
        results = null
        jumping?.cancel()
        ui.highlight = ""
    }

    fun open(f: FileInfo) {
        if (f.isVisual) {
            ui.viewing = f
            return
        }
        if (f.id in Repo.removed.value) return
        scope.launch {
            try {
                if (!openFile(context, f)) say(context, "No app on this phone can open it")
            } catch (e: IOException) {
                say(context, "The server can't be reached")
            } catch (e: ApiException) {
                say(context, e.message!!)
            }
        }
    }

    fun delete(ids: Collection<String>) {
        val text = "Delete ${if (ids.size == 1) "this message" else "${ids.size} messages"}${if (Repo.local) "" else " on all your devices"}?"
        ask = Question(text, "Delete") {
            ids.forEach(Repo::delete)
            ui.selected = emptySet()
        }
    }

    /** Loads the history back to a note, and puts it where the list of matches doesn't cover it. */
    suspend fun jump(m: Message) {
        fun position() = overlay(Repo.messages.value, Repo.outbox.value).asReversed().indexOfFirst { it.id == m.id }
        while (position() < 0 && Repo.loadOlder(m.created_at)) {
            // loading
        }
        val i = position()
        if (i < 0) return
        withTimeoutOrNull(1000) { snapshotFlow { list.layoutInfo.totalItemsCount }.first { it > i } }
        withFrameNanos { } // the padding for the list of matches is there now
        list.scrollToItem(i, -list.layoutInfo.viewportSize.height / if (listing) 6 else 3)
        ui.highlight = m.id
        delay(1700)
        ui.highlight = ""
    }

    /** Shows a match in the chat. Higher numbers are older. */
    fun go(to: Int, matches: List<Message> = found) {
        at = to.coerceIn(0, maxOf(0, matches.lastIndex))
        val m = matches.getOrNull(at) ?: return
        jumping?.cancel()
        jumping = scope.launch { jump(m) }
    }

    fun pick(i: Int) {
        listing = false
        focus.clearFocus()
        go(i)
        if (only) found.getOrNull(i)?.let { ui.openSnippet(it) }
    }

    fun goToDay() {
        listing = false
        focus.clearFocus()
        val now = Calendar.getInstance()
        DatePickerDialog(context, { _, year, month, day ->
            val time = Calendar.getInstance().run {
                clear()
                set(year, month, day)
                timeInMillis
            }
            jumping?.cancel()
            jumping = scope.launch {
                while ((Repo.messages.value.firstOrNull()?.created_at ?: 0) >= time && Repo.loadOlder(time)) {
                    // loading
                }
                val all = overlay(Repo.messages.value, Repo.outbox.value).asReversed()
                (all.lastOrNull { it.created_at >= time } ?: all.firstOrNull())?.let { jump(it) }
            }
        }, now.get(Calendar.YEAR), now.get(Calendar.MONTH), now.get(Calendar.DAY_OF_MONTH)).apply { datePicker.maxDate = now.timeInMillis }.show()
    }

    // Your own new message always scrolls into view. One from another device doesn't move what you are reading.
    val newest = messages.firstOrNull()?.id
    // Before the list is measured with it, so that the others move up to make room.
    DisposableEffect(newest) {
        if (list.firstVisibleItemIndex <= 1 && !list.isScrollInProgress) list.requestScrollToItem(0)
        onDispose { }
    }
    LaunchedEffect(list) {
        snapshotFlow { list.layoutInfo.run { (visibleItemsInfo.lastOrNull()?.index ?: 0) >= totalItemsCount - 25 } to list.layoutInfo.totalItemsCount }
            .distinctUntilChanged().filter { it.first }.collect { Repo.loadOlder() }
    }
    LaunchedEffect(searching) {
        if (!searching) return@LaunchedEffect
        any = Repo.search("", true).isNotEmpty()
        var shown = "" to false
        // Searches again when the last of the older notes arrives.
        snapshotFlow { Triple(query.text.trim().toString(), only, complete) }.distinctUntilChanged().collect { (q, some) ->
            // collect waits for each search to finish, so results can't arrive out of order.
            if (q.isEmpty() && !some) {
                results = null
                return@collect
            }
            delay(150)
            if (q != query.text.trim().toString()) return@collect
            val newest = Repo.search(q, some)
            val same = if (q to some == shown && results != null) newest.indexOfFirst { it.id == current } else -1
            results = newest
            shown = q to some
            if (same >= 0) {
                at = same
                return@collect
            }
            listing = true
            go(0, newest)
        }
    }

    // Pressed in a notification. Runs again with every change until the note is here.
    LaunchedEffect(ui.reveal, stored) {
        val m = Repo.find(ui.reveal) ?: return@LaunchedEffect
        ui.reveal = ""
        ui.settings = false
        ui.viewing = null
        closeSearch()
        listing = false
        jumping = scope.launch { jump(m) }
    }
    // Also for reminders from other devices. Android itself stops asking after the second no.
    val reminders = remember(messages) { messages.any { (it.remind_at ?: 0) > System.currentTimeMillis() } }
    LaunchedEffect(reminders) {
        if (reminders && android.os.Build.VERSION.SDK_INT >= 33) (context as? Activity)?.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
    }

    BackHandler(searching) { closeSearch() }
    BackHandler(ui.editing != null) { ui.edit(null) }
    BackHandler(ui.selected.isNotEmpty()) { ui.selected = emptySet() }
    ask?.let { Ask(it) { ask = null } }

    // Pasted images, GIFs from the keyboard, and files dropped anywhere in the window.
    val receive = Modifier.contentReceiver { content ->
        if (!content.hasMediaType(MediaType.All) && content.clipEntry.clipData.itemCount == 0) return@contentReceiver content
        val uris = ArrayList<Uri>()
        val rest = content.consume { item -> item.uri?.takeIf { it.scheme == "content" && it.authority != "${context.packageName}.files" }?.let(uris::add) ?: false }
        ui.add(context.applicationContext, uris)
        rest
    }

    Column(Modifier.fillMaxSize().background(c.bar).windowInsetsPadding(WindowInsets.safeDrawing).then(receive).then(if (ui.list == null && ui.poll == null && ui.snippet == null) Modifier else Modifier.clearAndSetSemantics { }), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.widthIn(max = 760.dp).fillMaxWidth().heightIn(min = 54.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (ui.selected.isNotEmpty()) {
                IconButton({ ui.selected = emptySet() }) { Icon(Icons.close.value, "Cancel selection") }
                Title("${ui.selected.size} selected", Modifier.weight(1f))
                IconButton({
                    copy(context, messages.asReversed().filter { it.id in ui.selected && it.body.isNotEmpty() }.joinToString("\n\n") { if (parsePlace(it.body) == null) it.body else readable(it.body) })
                    ui.selected = emptySet()
                }) { Icon(Icons.copy.value, "Copy text") }
                IconButton({ delete(ui.selected) }) { Icon(Icons.trash.value, "Delete") }
            } else if (searching) {
                IconButton(::closeSearch) { Icon(Icons.back.value, "Close search") }
                SearchField(query, Modifier.weight(1f), { listing = true }) { pick(maxOf(0, index)) }
                if (found.isNotEmpty()) {
                    IconButton({ go(index + 1) }, enabled = index < found.lastIndex) { Icon(Icons.older.value, "Older match") }
                    Text("${index + 1} of ${found.size}${if (complete) "" else "+"}", color = c.quiet, fontSize = 14.sp, maxLines = 1)
                    IconButton({ go(index - 1) }, enabled = index > 0) { Icon(Icons.newer.value, "Newer match") }
                } else {
                    IconButton(::goToDay) { Icon(Icons.calendar.value, "Go to a date") }
                }
            } else {
                Box(Modifier.padding(start = 10.dp)) { Logo(30.dp) }
                Title("Noteheim", Modifier.padding(start = 10.dp))
                Box(Modifier.weight(1f).padding(start = 10.dp)) { if (!online && !Repo.local) Connecting() }
                if (update != null) TextButton({
                    scope.launch {
                        try {
                            Updates.install(context.applicationContext)
                        } catch (_: IOException) {
                            say(context, "The update couldn't be downloaded. Please try again later.")
                        }
                    }
                }, enabled = !updating) {
                    if (updating) CircularProgressIndicator(Modifier.padding(end = 8.dp).size(14.dp), color = c.quiet, strokeWidth = 2.dp)
                    Text(if (updating) "Updating…" else "Update", color = if (updating) c.quiet else c.link, fontWeight = FontWeight.SemiBold)
                }
                IconButton({ searching = true }) { Icon(Icons.search.value, "Search") }
                IconButton({ ui.settings = true }) { Icon(Icons.settings.value, "Settings") }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth().background(c.canvas).staff(c.staff), Alignment.TopCenter) {
            if (messages.isEmpty()) Empty("Write something down, or share a file here." + if (Repo.local) "" else " It shows up on all your devices.")
            // With the list of matches open, there is room to bring even the oldest note out from under it.
            val covered = searching && listing && (results != null || any && query.text.isBlank())
            Stream(ui, messages, list, if (covered) LocalConfiguration.current.screenHeightDp.dp * .45f else 8.dp, found.getOrNull(index)?.id, query.text.toString(), ::open, { ask = it }) { ids -> delete(ids) }
            FloatingDay(list, messages)
            val away by remember { derivedStateOf { list.firstVisibleItemIndex > 3 } }
            ToNewest(away, Modifier.align(Alignment.BottomEnd)) {
                scope.launch {
                    // Only the end of a long way is worth watching.
                    if (list.firstVisibleItemIndex > 15) list.scrollToItem(15)
                    list.animateScrollToItem(0)
                }
            }
            Notice(Modifier.align(Alignment.BottomCenter))
            if (covered) Matches(found.takeIf { results != null }, index, query.text.toString(), complete, only.takeIf { any }, { only = !only }, ::pick)
        }
        Composer(ui) { scope.launch { list.scrollToItem(0) } }
    }

    AnimatedContent(ui.list, Modifier.fillMaxSize(), { ContentTransform(fadeIn(tween(150)), fadeOut(tween(120)), sizeTransform = null) }, label = "checklist") { editor ->
        if (editor == null) return@AnimatedContent
        val note = messages.find { it.id == editor.id }
        // A new one is there a moment after it was sent.
        var known by remember { mutableStateOf(false) }
        LaunchedEffect(note?.body) {
            if (note != null) {
                known = true
                editor.absorb(note.body)
            } else if (known && ui.list == editor) {
                say(context, "This checklist was deleted")
                ui.dropList()
            }
        }
        ListScreen(editor, ui::closeList)
    }
    AnimatedContent(ui.poll, Modifier.fillMaxSize(), { ContentTransform(fadeIn(tween(150)), fadeOut(tween(120)), sizeTransform = null) }, label = "poll") { editor ->
        if (editor != null) PollScreen(editor, { ui.poll = null }) {
            ui.sharing = it
            scope.launch { list.scrollToItem(0) }
        }
    }
    AnimatedContent(ui.snippet, Modifier.fillMaxSize(), { ContentTransform(fadeIn(tween(150)), fadeOut(tween(120)), sizeTransform = null) }, label = "snippet") { editor ->
        if (editor == null) return@AnimatedContent
        val note = messages.find { it.id == editor.id }
        var known by remember { mutableStateOf(false) }
        LaunchedEffect(note?.body) {
            if (note != null) {
                known = true
                editor.absorb(note.body)
            } else if (known && ui.snippet == editor) {
                say(context, if (editor.gone()) "This snippet was deleted on another device. What you wrote is a new note." else "This snippet was deleted")
                ui.dropSnippet()
            }
        }
        SnippetScreen(editor, note, outbox.findLast { it.id == editor.id }, { ui.sharing = it }, ui::closeSnippet)
    }
    AnimatedContent(ui.viewing, Modifier.fillMaxSize(), { ContentTransform(fadeIn(tween(150)), fadeOut(tween(120)), sizeTransform = null) }, label = "viewer") { first ->
        if (first == null) return@AnimatedContent
        val waiting = outbox.mapTo(HashSet()) { it.id }
        val gallery = messages.asReversed().filter { it.id !in waiting }.flatMap { m -> m.files.filter { it.isVisual } }
        Viewer(gallery.ifEmpty { listOf(first) }, first) { ui.viewing = null }
    }
    AnimatedContent(ui.photo, Modifier.fillMaxSize(), { ContentTransform(fadeIn(tween(150)), fadeOut(tween(120)), sizeTransform = null) }, label = "photo") { editor ->
        if (editor != null) EditorScreen(editor, { ui.change(context.applicationContext, editor) }) { ui.photo = null }
    }
    ui.sharing?.let {
        ShareDialog(it, {
            ui.sharing = null
            ui.plans = "lists"
        }) { ui.sharing = null }
    }
    val full by Repo.full.collectAsState()
    if (full) FullDialog { Repo.full.value = false }
    ui.plans?.let { PlansDialog(it) { ui.plans = null } }
    AnimatedVisibility(ui.settings, enter = fadeIn(tween(150)) + slideInHorizontally(tween(200)) { it / 10 }, exit = fadeOut(tween(120)) + slideOutHorizontally(tween(150)) { it / 10 }) {
        Settings(ui, ui::clear, { ui.connecting = true }) {
            ui.settings = false
            ui.speech = false
        }
    }
}

@Composable
private fun Stream(ui: Ui, messages: List<Message>, list: LazyListState, top: Dp, match: String?, query: String, open: (FileInfo) -> Unit, ask: (Question) -> Unit, delete: (List<String>) -> Unit) {
    val context = LocalContext.current
    val outbox by Repo.outbox.collectAsState()
    val progress by Repo.progress.collectAsState()
    val removed by Repo.removed.collectAsState()
    // A create decides how the bubble looks. An edit under way shows the clock too.
    val ops = remember(outbox) { outbox.filter { it.kind != Kind.Delete }.associateBy { it.id } }
    LazyColumn(
        Modifier.fillMaxSize(), list, PaddingValues(top = top, bottom = 8.dp),
        reverseLayout = true, horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        itemsIndexed(messages, { _, m -> m.id }) { i, m ->
            Column(Modifier.animateItem(tween(180), tween(180), tween(120)).widthIn(max = 760.dp)) {
                val previous = messages.getOrNull(i + 1)
                if (previous == null || day(previous.created_at) != day(m.created_at)) Day(m.created_at)
                val op = ops[m.id]
                val actions = BubbleActions(
                    tap = { ui.toggle(m.id) },
                    press = { f -> if (ui.selected.isEmpty()) ui.menu = m to f else ui.toggle(m.id) },
                    openFile = { f -> if (op == null) open(f) },
                    saveFile = { save(context, it) },
                    plans = { ui.plans = "" },
                    list = { add -> ui.openList(m, add) },
                    snippet = { ui.openSnippet(m) },
                    pruning = ui.pruning == m.id,
                    pruned = { ui.pruning = "" },
                )
                CompositionLocalProvider(LocalSearch provides if (m.id == match) query else "", LocalCovered provides (ui.viewing != null || ui.photo != null || ui.snippet != null)) {
                    Bubble(m, op, progress, removed, ui.selected.isNotEmpty(), m.id in ui.selected || m.id == ui.highlight || m.id == ui.menu?.first?.id || m.id == ui.editing?.id || m.id == ui.list?.id || m.id == ui.snippet?.id, actions)
                }
                if (ui.menu?.first?.id == m.id) {
                    Box(Modifier.align(Alignment.End).padding(end = 16.dp)) { Menu(ui, m, ui.menu?.second, op == null, open, ask, delete) }
                }
            }
        }
    }
}

@Composable
private fun Menu(ui: Ui, m: Message, file: FileInfo?, sent: Boolean, open: (FileInfo) -> Unit, ask: (Question) -> Unit, delete: (List<String>) -> Unit) {
    val context = LocalContext.current
    fun choose(run: () -> Unit) = {
        ui.menu = null
        run()
    }
    DropdownMenu(true, { ui.menu = null }) {
        val target = file ?: m.files.singleOrNull()
        val link = remember(m.body) { Regex("""https?://[^\s<>"]+""").find(m.body)?.value?.let(::trimLink) }
        val place = if (m.files.isEmpty()) Live.current(m) else null
        val live = isLive(place)
        val list = parseList(m)
        val poll = parsePoll(m) != null
        val text = parseSnippet(m)
        val share = { x: Shareable -> choose { if (Repo.me.value?.plan == "free") ui.plans = "links" else ui.sharing = x } }
        if (place != null) {
            if (live) Item(Icons.stop, "Stop sharing", choose { Live.stop(m.id) })
            Item(Icons.copy, "Copy coordinates", choose { copy(context, coordinates(place)) })
            Item(Icons.pin, "Copy maps link", choose { copy(context, mapsLink(place)) })
            if (sent && (place.live == null || live) && !Repo.local) Item(Icons.link, "Public link", share(m))
        } else if (m.body.isNotEmpty()) Item(Icons.copy, if (link == m.body) "Copy link" else "Copy text", choose { copy(context, if (poll) readable(m.body) else m.body) })
        if (link != null && link != m.body && text == null) Item(Icons.copy, "Copy link", choose { copy(context, link) })
        if (sent && target != null && target.id !in Repo.removed.value) {
            Item(Icons.file, "Open", choose { open(target) })
            Item(Icons.download, "Save file", choose { save(context, target) })
            if (m.id in Speech.working) Item(Icons.stop, "Stop transcribing", choose { Speech.stop(m.id) })
            // A bigger one is hours long, and all of the sound has to fit into the memory.
            else if (m.body.isEmpty() && target.isAudio && target.size < 100_000_000) Item(Icons.text, "Transcribe", choose {
                if (Speech.langs.isNotEmpty()) Speech.start(m.id, target)
                else {
                    ui.speech = true
                    ui.settings = true
                }
            })
            if (!Repo.local) Item(Icons.link, "Public link", share(target))
        }
        if (sent && m.files.size > 1) Item(Icons.download, "Save all ${m.files.size} files", choose { m.files.forEach { save(context, it) } })
        // The one to look is free in the cloud, and both of a poll. Not `sent`, or the menu would change under the finger after a tick.
        if ((list != null || text != null || poll) && m.seq > 0 && !Repo.local) Item(Icons.link, "Public link", choose { ui.sharing = m })
        if (poll) {
            if (m.seq > 0 && !Repo.local) Item(Icons.close, "Delete options", choose { ui.pruning = m.id })
        } else if (list != null) {
            fun change(rows: List<Entry>) = Repo.editList(m.id, m.body, formatList(tidy(list.copy(rows = rows))))
            Item(Icons.edit, "Edit", choose { ui.openList(m) })
            if (list.rows.any { it.done == true }) {
                Item(Icons.square, "Untick all", choose { change(list.rows.map { it.copy(done = it.done?.let { false }) }) })
                Item(Icons.checklist, "Delete ticked items", choose { ask(Question("Delete the ticked items?", "Delete") { change(list.rows.filter { it.done != true }) }) })
            }
        } else if (text != null) Item(Icons.edit, "Edit", choose { ui.openSnippet(m, write = true) })
        else if (place == null) Item(Icons.edit, if (m.body.isEmpty()) "Add a caption" else "Edit", choose { ui.edit(m) })
        if (m.files.isEmpty() && place == null && list == null && text == null && !poll && isLong(m.body)) Item(Icons.snippet, "Turn into a snippet", choose {
            val body = formatSnippet(toSnippet(m.body))
            Repo.editList(m.id, m.body, body)
            ui.openSnippet(m.copy(body = body), write = true)
        })
        Item(Icons.bell, if (planned(m) != null) "Change reminder" else "Remind me", choose { remind(context, m) })
        Item(Icons.select, "Select", choose { ui.toggle(m.id) })
        Item(Icons.trash, "Delete", choose { delete(listOf(m.id)) }, danger = true)
    }
}

private fun planned(m: Message) = m.remind_at?.takeIf { it > System.currentTimeMillis() }

private fun remind(context: Context, m: Message) {
    val now = Calendar.getInstance().apply {
        add(Calendar.MINUTE, 90) // the next full hour that is at least half an hour away
        set(Calendar.MINUTE, 0)
    }
    pickTime(context, planned(m) ?: now.timeInMillis, if (planned(m) == null) null else { -> Repo.remind(m.id, null) }) { Repo.remind(m.id, it) }
}

/** Asks for the day, then for the time. */
fun pickTime(context: Context, at: Long, remove: (() -> Unit)? = null, done: (Long) -> Unit) {
    val c = Calendar.getInstance().apply { timeInMillis = at }
    c.set(Calendar.SECOND, 0)
    c.set(Calendar.MILLISECOND, 0)
    val time = {
        TimePickerDialog(context, { _, hour, minute ->
            c.set(Calendar.HOUR_OF_DAY, hour)
            c.set(Calendar.MINUTE, minute)
            if (c.timeInMillis > System.currentTimeMillis()) done(c.timeInMillis) else say(context, "That time has already passed")
        }, c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), DateFormat.is24HourFormat(context)).show()
    }
    DatePickerDialog(context, { _, year, month, day ->
        c.set(year, month, day)
        time()
    }, c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH)).apply {
        datePicker.minDate = System.currentTimeMillis()
        if (remove != null) setButton(DatePickerDialog.BUTTON_NEUTRAL, "Remove") { _, _ -> remove() }
    }.show()
}

fun copy(context: Context, text: String) {
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Note", text))
    // Newer Android versions show their own confirmation.
    if (android.os.Build.VERSION.SDK_INT < 33) say(context, "Copied")
}

@Composable
private fun Title(text: String, modifier: Modifier) = Text(text, modifier, LocalPalette.current.ink, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)

@Composable
private fun ToNewest(show: Boolean, modifier: Modifier, click: () -> Unit) {
    val c = LocalPalette.current
    AnimatedVisibility(show, modifier, fadeIn(tween(150)) + scaleIn(tween(150), .8f), fadeOut(tween(150)) + scaleOut(tween(150), .8f)) {
        SmallFloatingActionButton(click, Modifier.padding(12.dp), containerColor = c.bar, contentColor = c.ink) { Icon(Icons.down.value, "Go to the newest message") }
    }
}

/** What Repo.notice says. It leaves by itself, or when it's touched. */
@Composable
private fun Notice(modifier: Modifier) {
    val text by Repo.notice.collectAsState()
    if (text.isEmpty()) return
    LaunchedEffect(text) {
        delay(12_000)
        Repo.notice.value = ""
    }
    Text(
        text,
        modifier.padding(12.dp).widthIn(max = 480.dp).background(Color(0xF03C4A50), RoundedCornerShape(12.dp)).clickable(onClickLabel = "Close") { Repo.notice.value = "" }
            .semantics { liveRegion = LiveRegionMode.Polite }.padding(horizontal = 16.dp, vertical = 12.dp),
        Color.White, fontSize = 15.sp, lineHeight = 21.sp,
    )
}

/** Only worth mentioning when it takes a while. */
@Composable
private fun Connecting() = Late(1000) { Text("Connecting…", color = LocalPalette.current.quiet, fontSize = 14.sp) }

/** What isn't worth a flash if it's over sooner. */
@Composable
fun Late(wait: Long, content: @Composable () -> Unit) {
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(wait)
        show = true
    }
    if (show) content()
}

/** The matches over the top of the chat, one line each. Null before anything was searched. [only] snippets are shown, null if there are none. */
@Composable
private fun Matches(matches: List<Message>?, index: Int, query: String, complete: Boolean, only: Boolean?, filter: () -> Unit, pick: (Int) -> Unit) {
    val c = LocalPalette.current
    val context = LocalContext.current
    val rows = rememberLazyListState()
    val found = matches.orEmpty()
    LaunchedEffect(index, found) {
        val shown = rows.layoutInfo.visibleItemsInfo
        if (index >= 0 && (index <= (shown.firstOrNull()?.index ?: 0) || index >= (shown.lastOrNull()?.index ?: 0))) rows.animateScrollToItem(maxOf(0, index - 1))
    }
    BoxWithConstraints(Modifier.fillMaxWidth(), Alignment.TopCenter) {
        val shape = RoundedCornerShape(bottomStart = 14.dp, bottomEnd = 14.dp)
        Column(Modifier.widthIn(max = 760.dp).fillMaxWidth().shadow(6.dp, shape).background(c.bar, shape)) {
            if (only != null) {
                val color = if (only) OnMarigold else c.ink
                Row(
                    Modifier.padding(horizontal = 12.dp, vertical = 8.dp).clip(CircleShape).background(if (only) Marigold else c.field).toggleable(only, role = Role.Button) { filter() }
                        .heightIn(min = 40.dp).padding(start = 12.dp, end = 16.dp),
                    Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
                ) {
                    Icon(Icons.snippet.value, null, Modifier.size(18.dp), color)
                    Text("Snippets", color = color, fontSize = 15.sp)
                }
                if (matches != null) HorizontalDivider(color = c.staff)
            }
            if (matches?.isEmpty() == true) {
                Text(if (complete) "Nothing found" else "Nothing found yet, older notes are still on their way to this phone.", Modifier.padding(16.dp, 14.dp), c.quiet)
            }
            LazyColumn(Modifier.heightIn(max = this@BoxWithConstraints.maxHeight * .45f), rows) {
                itemsIndexed(found, { _, m -> m.id }) { i, m ->
                    if (i > 0) HorizontalDivider(color = c.staff)
                    Row(
                        Modifier.fillMaxWidth().background(if (i == index) Marigold.copy(alpha = .26f) else Color.Transparent)
                            .semantics { selected = i == index }.clickable { pick(i) }.heightIn(min = 48.dp).padding(horizontal = 16.dp),
                        Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
                    ) {
                        Text(remember(m, query, only) { line(m, query, only == true) }, Modifier.weight(1f), c.ink, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(remember(m.created_at) { (if (DateUtils.isToday(m.created_at)) DateFormat.getTimeFormat(context) else DateFormat.getDateFormat(context)).format(Date(m.created_at)) }, color = c.quiet, fontSize = 13.sp, maxLines = 1)
                    }
                }
                if (found.isNotEmpty() && !complete) item { Text("Older notes are still on their way to this phone.", Modifier.padding(16.dp, 14.dp), c.quiet) }
            }
        }
    }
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
    val from = (matches(s, query).firstOrNull()?.first ?: 0) - 24
    return if (from > 0) "…" + s.substring(s.indexOf(' ', from) + 1).take(240) else s.take(240)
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

@Composable
private fun Empty(text: String) = Text(
    text, Modifier.padding(top = 160.dp).widthIn(max = 280.dp), LocalPalette.current.quiet, fontSize = 16.sp, lineHeight = 22.sp, textAlign = TextAlign.Center,
)

private fun day(time: Long): Int = Calendar.getInstance().run {
    timeInMillis = time
    get(Calendar.YEAR) * 1000 + get(Calendar.DAY_OF_YEAR)
}

private fun dayLabel(context: Context, time: Long): String {
    val now = System.currentTimeMillis()
    return when {
        DateUtils.isToday(time) || day(time) == day(now) -> "Today"
        DateUtils.isToday(time + DateUtils.DAY_IN_MILLIS) -> "Yesterday"
        day(time) / 1000 == day(now) / 1000 -> DateUtils.formatDateTime(context, time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_NO_YEAR)
        else -> DateUtils.formatDateTime(context, time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR)
    }
}

@Composable
private fun Day(time: Long) = Box(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 6.dp), Alignment.Center) { DayPill(time) }

@Composable
private fun DayPill(time: Long) {
    val context = LocalContext.current
    Text(
        remember(day(time)) { dayLabel(context, time) },
        Modifier.background(Color(0xB83C4A50), RoundedCornerShape(12.dp)).padding(horizontal = 11.dp, vertical = 3.dp),
        Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium,
    )
}

/** The date of the topmost message, while scrolling. */
@Composable
private fun FloatingDay(list: LazyListState, messages: List<Message>) {
    val top by remember(messages) { derivedStateOf { list.layoutInfo.visibleItemsInfo.lastOrNull()?.index?.let(messages::getOrNull)?.created_at } }
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(list.isScrollInProgress) {
        if (!list.isScrollInProgress) delay(900)
        show = list.isScrollInProgress
    }
    val time = top
    AnimatedVisibility(show && time != null, Modifier.padding(top = 6.dp), fadeIn(tween(120)), fadeOut(tween(200))) { if (time != null) DayPill(time) }
}

/** Five staff lines, the one decoration in the app. The same curve as web/public/staff.svg. */
private fun Modifier.staff(color: Color): Modifier {
    val line = Path().apply {
        moveTo(-20f, 610f)
        cubicTo(260f, 420f, 470f, 380f, 760f, 500f)
        relativeCubicTo(290f, 120f, 560f, 170f, 880f, -110f)
    }
    return drawBehind {
        val scale = max(size.width / 1600, size.height / 1000)
        withTransform({
            clipRect()
            translate((size.width - 1600 * scale) / 2, (size.height - 1000 * scale) / 2)
            scale(scale, scale, androidx.compose.ui.geometry.Offset.Zero)
        }) {
            for (i in 0..4) withTransform({ translate(0f, 34f * i) }) { drawPath(line, color, style = Stroke(3f)) }
        }
    }
}
