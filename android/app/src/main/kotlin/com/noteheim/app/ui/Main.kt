package com.noteheim.app.ui

import android.Manifest
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.noteheim.app.ApiException
import com.noteheim.app.Entry
import com.noteheim.app.FileInfo
import com.noteheim.app.Kind
import com.noteheim.app.Live
import com.noteheim.app.Message
import com.noteheim.app.PLAY
import com.noteheim.app.Repo
import com.noteheim.app.Shareable
import com.noteheim.app.Speech
import com.noteheim.app.Updates
import com.noteheim.app.allowExact
import com.noteheim.app.canRing
import com.noteheim.app.exact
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
import com.noteheim.app.pinned
import com.noteheim.app.readable
import com.noteheim.app.tidy
import com.noteheim.app.toSnippet
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.Calendar
import kotlin.math.max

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
    val archive by Repo.archive.collectAsState()
    val archived = archive != null
    val all = remember(stored, outbox, archive) { overlay(archive ?: stored, outbox).asReversed() }
    val messages = remember(all) { all.filter { (it.archived_at != null) == archived } }
    // Not saved: opening the app always starts at the newest message. Back from the archive, the chat is where it was.
    val chat = remember { LazyListState() }
    val list = if (archived) remember { LazyListState() } else chat
    val search = remember { Search(ui, scope) }
    search.list = list
    search.archived = archived
    search.chat = messages
    search.all = if (archive == null) all else remember(stored, outbox, archive) { overlay((archive.orEmpty() + stored).distinctBy { it.id }, outbox) }
    val gone by Repo.gone.collectAsState()
    search.gone = remember(gone, outbox) { gone + outbox.filter { it.kind == Kind.Delete }.map { it.id } }
    LaunchedEffect(gone) { ui.selected -= gone }
    val loaded by Repo.atEnd.collectAsState()
    val atEnd = archived || loaded
    val focus = LocalFocusManager.current
    var ask by remember { mutableStateOf<Question?>(null) }

    fun open(f: FileInfo) {
        if (f.isVisual) {
            ui.viewing = f
            return
        }
        if (f.id in Repo.removed.value) return
        if (PLAY && f.mime == "application/vnd.android.package-archive") return save(context, f) // it may not install apps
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

    fun show(archive: Boolean) {
        if (archive) scope.launch { Repo.openArchive() } else Repo.archive.value = null
    }

    suspend fun toNewest() {
        Repo.toNewest()
        list.scrollToItem(0)
    }

    // Your own new message always scrolls into view. One from another device doesn't move what you are reading.
    val newest = messages.firstOrNull()?.id
    // Before the list is measured with it, so that the others move up to make room.
    val followed = remember(archived) { booleanArrayOf(true) }
    /** A note has come that is further down than what is on the screen. */
    var unseen by remember(archived) { mutableStateOf(false) }
    val latest = remember(archived) { longArrayOf(Long.MAX_VALUE) }
    DisposableEffect(newest) {
        val at = messages.firstOrNull()?.created_at ?: 0
        if (followed[0] && atEnd && at > latest[0] && list.firstVisibleItemIndex > 1) unseen = true
        latest[0] = at
        // Not while the notes after a jump are being loaded.
        if (followed[0] && list.firstVisibleItemIndex <= 1 && !list.isScrollInProgress) list.requestScrollToItem(0)
        onDispose { }
    }
    SideEffect { followed[0] = atEnd }
    LaunchedEffect(list) { snapshotFlow { list.firstVisibleItemIndex == 0 }.collect { if (it) unseen = false } }
    // Starts over when the history is complete: nothing of the first page may be in the chat.
    LaunchedEffect(list, complete) {
        if (!archived) snapshotFlow { list.layoutInfo.run { (visibleItemsInfo.lastOrNull()?.index ?: 0) >= totalItemsCount - 25 } to list.layoutInfo.totalItemsCount }
            .distinctUntilChanged().filter { it.first }.collect { Repo.loadOlder() }
    }
    LaunchedEffect(list, atEnd) {
        if (!atEnd) snapshotFlow { (list.firstVisibleItemIndex < 25) to list.layoutInfo.totalItemsCount }.distinctUntilChanged().filter { it.first }.collect { Repo.loadNewer() }
    }
    LaunchedEffect(search.on) { if (search.on) search.run() else search.forget() }

    // Pressed in a notification. Runs again with every change until the note is here.
    LaunchedEffect(ui.reveal, stored) {
        val m = Repo.find(ui.reveal) ?: return@LaunchedEffect
        ui.reveal = ""
        ui.settings = false
        ui.viewing = null
        search.close()
        search.jump(m)
    }
    // Also for reminders from other devices. Android itself stops asking after the second no.
    val reminders = remember(messages) { messages.any { (it.remind_at ?: 0) > System.currentTimeMillis() } }
    // Whoever has just set one here should know when it can't ring.
    fun answered() {
        if (ui.reminded && !canRing(context)) ask = Question("Notifications of Noteheim are turned off, so reminders can't ring on this phone.", "Open settings", danger = false) {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        } else if (ui.reminded && !exact(context)) {
            // Only once. Later it's in Settings.
            val said = context.getSharedPreferences("said", Context.MODE_PRIVATE)
            if (!said.getBoolean("exact", false)) ask = Question("Reminders can ring late on this phone. To get them right on time, allow Noteheim to set alarms.", "Open settings", danger = false) { allowExact(context) }
            said.edit().putBoolean("exact", true).apply()
        }
        ui.reminded = false
    }
    val notify = rememberLauncherForActivityResult(RequestPermission()) { answered() }
    fun request() = if (android.os.Build.VERSION.SDK_INT >= 33) notify.launch(Manifest.permission.POST_NOTIFICATIONS) else answered()
    LaunchedEffect(ui.reminded) { if (ui.reminded) request() }
    LaunchedEffect(reminders) { if (reminders && !ui.reminded) request() } // set on another device

    val pins by Repo.pins.collectAsState()
    val pinned = remember(pins, outbox, gone, archived) { if (archived) emptyList() else pinned(pins.values.filter { it.id !in gone }, outbox) }
    /** The list of pinned notes is open. */
    var pinning by remember { mutableStateOf(false) }
    if (pinned.size < 2 || search.on) pinning = false
    fun showPin(m: Message) {
        pinning = false
        focus.clearFocus()
        search.jump(m)
    }

    BackHandler(archived) { show(false) }
    BackHandler(search.on) { search.close() }
    BackHandler(pinning) { pinning = false }
    val slop = with(LocalDensity.current) { 10.dp.toPx() }
    val passing = remember(list, slop) { Passing(list, slop) }
    val atNewest by remember { derivedStateOf { !list.canScrollBackward } }
    LaunchedEffect(atNewest, pinned.firstOrNull()?.id) { passing.hidden = false }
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
        AnimatedContent(if (ui.selected.isNotEmpty()) Header.Selected else if (search.on) Header.Search else if (archived) Header.Archive else Header.Plain, Modifier.widthIn(max = 760.dp), { swap() }, label = "header") { header ->
            Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                when (header) {
                    Header.Selected -> {
                        // On its way out it still says how many there were.
                        val some = ui.selected.isNotEmpty()
                        var count by remember { mutableIntStateOf(0) }
                        if (some) count = ui.selected.size
                        IconButton({ ui.selected = emptySet() }) { Icon(Icons.close.value, "Cancel selection") }
                        Title("$count selected", Modifier.weight(1f))
                        IconButton({
                            copy(context, messages.asReversed().filter { it.id in ui.selected && it.body.isNotEmpty() }.joinToString("\n\n") { if (parsePlace(it.body) == null && parsePoll(it.body) == null) it.body else readable(it.body) })
                            ui.selected = emptySet()
                        }, enabled = some) { Icon(Icons.copy.value, "Copy text") }
                        IconButton({
                            Repo.archive(ui.selected, !archived)
                            ui.selected = emptySet()
                        }, enabled = some) { Icon((if (archived) Icons.unarchive else Icons.archive).value, if (archived) "Unarchive" else "Archive") }
                        IconButton({ delete(ui.selected) }, enabled = some) { Icon(Icons.trash.value, "Delete") }
                    }
                    Header.Search -> SearchBar(search, complete, focus)
                    Header.Archive -> {
                        IconButton({ show(false) }) { Icon(Icons.back.value, "Back to the chat") }
                        Title("Archive", Modifier.padding(start = 6.dp).weight(1f))
                        IconButton(search::open) { Icon(Icons.search.value, "Search") }
                    }
                    Header.Plain -> {
                        Box(Modifier.padding(start = 10.dp)) { Logo(30.dp) }
                        Title("Noteheim", Modifier.padding(start = 10.dp))
                        Box(Modifier.weight(1f).padding(start = 10.dp)) { Connecting(!online && !Repo.local) }
                        if (update != null) TextButton({ Repo.update() }, arriving(), enabled = !updating) {
                            if (updating) CircularProgressIndicator(Modifier.padding(end = 8.dp).size(14.dp), color = c.quiet, strokeWidth = 2.dp)
                            Text(if (updating) "Updating…" else "Update", color = if (updating) c.quiet else c.link, fontWeight = FontWeight.SemiBold)
                        }
                        IconButton(search::open) { Icon(Icons.search.value, "Search") }
                        IconButton({ ui.settings = true }) { Icon(Icons.settings.value, "Settings") }
                    }
                }
            }
        }
        AnimatedVisibility(pinned.isNotEmpty() && !search.on && (pinning || !passing.hidden), Modifier.widthIn(max = 760.dp)) {
            PinBar(pinned, pinning) { if (pinned.size > 1) pinning = !pinning else pinned.firstOrNull()?.let(::showPin) }
        }
        Box(Modifier.weight(1f).fillMaxWidth().nestedScroll(passing).background(c.canvas).staff(c.staff), Alignment.TopCenter) {
            if (messages.isEmpty() && archived) Empty("Nothing is archived. Choose \"Archive\" in the menu of a message, and it moves from the chat to here.")
            else if (messages.isEmpty() && !complete && !Repo.local) Late(300) { Empty("Loading your notes…") }
            else if (messages.isEmpty()) Empty("Write something down, or share a file here." + if (Repo.local) "" else " It shows up on all your devices.")
            // With the list of matches open, there is room to bring even the oldest note out from under it.
            key(archived) { Stream(ui, messages, list, if (search.covers) LocalConfiguration.current.screenHeightDp.dp * .45f else 8.dp, search.current?.id, search.query.text.toString(), ::open, { ask = it }) { ids -> delete(ids) } }
            FloatingDay(list, messages)
            val away by remember(list) { derivedStateOf { list.firstVisibleItemIndex > 3 } }
            ToNewest(away || !atEnd || unseen, unseen, Modifier.align(Alignment.BottomEnd)) {
                scope.launch {
                    if (!atEnd) return@launch toNewest()
                    // Only the end of a long way is worth watching.
                    if (list.firstVisibleItemIndex > 15) list.scrollToItem(15)
                    list.animateScrollToItem(0)
                }
            }
            Notice(Modifier.align(Alignment.BottomCenter))
            androidx.compose.animation.AnimatedVisibility(search.covers, enter = fadeIn(tween(120)), exit = fadeOut(tween(120))) {
                Matches(search, complete, {
                    search.close()
                    show(true)
                }) {
                    focus.clearFocus()
                    search.pick(it)
                }
            }
            if (pinning) Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { pinning = false } })
            androidx.compose.animation.AnimatedVisibility(pinning, enter = fadeIn(tween(120)), exit = fadeOut(tween(120))) { PinList(pinned, ::showPin) }
        }
        // In the archive it's only there for changes.
        if (!archived || ui.editing != null) Composer(ui) { scope.launch { toNewest() } }
    }

    Over(ui.list) { editor ->
        val note = all.find { it.id == editor.id }
        // A new one is there a moment after it was sent.
        var known by remember { mutableStateOf(false) }
        LaunchedEffect(note?.body) {
            if (note != null) {
                known = true
                editor.absorb(note.body)
            } else if (known && ui.list == editor && editor.id?.let { Repo.find(it) } == null) {
                say(context, "This checklist was deleted")
                ui.dropList()
            }
        }
        ListScreen(editor, ui::closeList)
    }
    Over(ui.poll) { editor ->
        PollScreen(editor, { ui.poll = null }) {
            ui.sharing = it
            scope.launch { toNewest() }
        }
    }
    Over(ui.snippet) { editor ->
        val note = all.find { it.id == editor.id }
        var known by remember { mutableStateOf(false) }
        LaunchedEffect(note?.body) {
            if (note != null) {
                known = true
                editor.absorb(note.body)
            } else if (known && ui.snippet == editor && Repo.find(editor.id) == null) {
                say(context, if (editor.gone()) "This snippet was deleted on another device. What you wrote is a new note." else "This snippet was deleted")
                ui.dropSnippet()
            }
        }
        SnippetScreen(editor, note, outbox.findLast { it.id == editor.id }, { ui.sharing = it }, ui::closeSnippet)
    }
    Over(ui.viewing, .92f) { first ->
        val waiting = outbox.mapTo(HashSet()) { it.id }
        val gallery = messages.asReversed().filter { it.id !in waiting }.flatMap { m -> m.files.filter { it.isVisual } }
        Viewer(gallery.ifEmpty { listOf(first) }, first) { ui.viewing = null }
    }
    Over(ui.photo) { editor ->
        EditorScreen(editor, { ui.change(context.applicationContext, editor) }) { ui.photo = null }
    }
    Over(ui.video) { video -> QualityScreen(video, { ui.resize(video, it) }) { ui.video = null } }
    ui.sharing?.let {
        ShareDialog(it, {
            ui.sharing = null
            ui.plans = "lists"
        }) { ui.sharing = null }
    }
    val full by Repo.full.collectAsState()
    if (full) FullDialog { Repo.full.value = false }
    ui.plans?.let { if (PLAY) NotInPlan(it) { ui.plans = null } else PlansDialog(it) { ui.plans = null } }
    AnimatedVisibility(ui.settings, enter = fadeIn(tween(150)) + slideInHorizontally(tween(200)) { it / 10 }, exit = fadeOut(tween(120)) + slideOutHorizontally(tween(150)) { it / 10 }) {
        Settings(ui, ui::clear, { ui.connecting = true }) {
            ui.settings = false
            ui.speech = false
        }
    }
}

private enum class Header { Plain, Archive, Search, Selected }

/** Something that covers the chat, null without it. It grows from a [size]. */
@Composable
private fun <T : Any> Over(what: T?, size: Float = 1f, content: @Composable (T) -> Unit) = AnimatedContent(
    what, Modifier.fillMaxSize(), { ContentTransform(fadeIn(tween(150)) + scaleIn(tween(200), size), fadeOut(tween(120)) + scaleOut(tween(150), size), sizeTransform = null) }, label = "over",
) { if (it != null) content(it) }

@Composable
private fun Stream(ui: Ui, messages: List<Message>, list: LazyListState, top: Dp, match: String?, query: String, open: (FileInfo) -> Unit, ask: (Question) -> Unit, delete: (List<String>) -> Unit) {
    val context = LocalContext.current
    val outbox by Repo.outbox.collectAsState()
    val progress = Repo.progress.collectAsState()
    val removed = Repo.removed.collectAsState()
    // A create decides how the bubble looks. An edit under way shows the clock too.
    val ops = remember(outbox) { outbox.filter { it.kind != Kind.Delete }.associateBy { it.id } }
    LazyColumn(
        Modifier.fillMaxSize(), list, PaddingValues(top = top, bottom = 8.dp),
        reverseLayout = true, horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Only those that look alike take over each other's layout.
        itemsIndexed(messages, { _, m -> m.id }, { _, m -> if (m.files.isEmpty()) 0 else if (m.files[0].isVisual) 1 else 2 }) { i, m ->
            Column(Modifier.animateItem(tween(180), tween(180), tween(120)).widthIn(max = 760.dp)) {
                val previous = messages.getOrNull(i + 1)
                if (previous == null || day(previous.created_at) != day(m.created_at)) Day(m.created_at)
                val op = ops[m.id]
                val pruning = ui.pruning == m.id
                // The same ones again, otherwise every bubble would be drawn again with every change.
                val actions = remember(m, op == null, pruning) {
                    BubbleActions(
                        tap = { ui.toggle(m.id) },
                        press = { f -> if (ui.selected.isEmpty()) ui.menu = m to f else ui.toggle(m.id) },
                        openFile = { f -> if (op == null) open(f) },
                        saveFile = { save(context, it) },
                        plans = { ui.plans = "" },
                        list = { add -> ui.openList(m, add) },
                        snippet = { ui.openSnippet(m) },
                        pruning = pruning,
                        pruned = { ui.pruning = "" },
                    )
                }
                CompositionLocalProvider(LocalSearch provides if (m.id == match) query else "", LocalCovered provides (ui.viewing != null || ui.photo != null || ui.video != null || ui.snippet != null)) {
                    Bubble(m, op, progress, removed, ui.selected.isNotEmpty(), m.id in ui.selected || m.id == ui.highlight || m.id == ui.menu?.first?.id || m.id == ui.editing?.id || m.id == ui.list?.id || m.id == ui.snippet?.id, actions)
                }
                // It stays until it has faded out, the way it was when it was open.
                val menu = remember { arrayOfNulls<Pair<Message, FileInfo?>>(1) }
                val shown = ui.menu?.takeIf { it.first.id == m.id }
                if (shown != null) menu[0] = shown
                menu[0]?.let { (note, file) ->
                    Box(Modifier.align(Alignment.End).padding(end = 16.dp)) { Menu(ui, shown != null, note, file, op == null, open, ask, delete) }
                }
            }
        }
    }
}

@Composable
private fun Menu(ui: Ui, shown: Boolean, m: Message, file: FileInfo?, sent: Boolean, open: (FileInfo) -> Unit, ask: (Question) -> Unit, delete: (List<String>) -> Unit) {
    val context = LocalContext.current
    fun choose(run: () -> Unit) = {
        ui.menu = null
        run()
    }
    DropdownMenu(shown, { ui.menu = null }) {
        val target = file ?: m.files.singleOrNull()
        val link = remember(m.body) { Regex("""https?://[^\s<>"]+""", RegexOption.IGNORE_CASE).find(m.body)?.value?.let(::trimLink) }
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
        if (m.archived_at == null) Item(Icons.tack, if (m.pinned_at == null) "Pin" else "Unpin", choose { Repo.pin(m.id, m.pinned_at == null) })
        Item(Icons.bell, if (planned(m) != null) "Change reminder" else "Remind me", choose { remind(context, m) { ui.reminded = true } })
        Item(Icons.select, "Select", choose { ui.toggle(m.id) })
        if (m.archived_at == null) Item(Icons.archive, "Archive", choose { Repo.archive(listOf(m.id), true) })
        else Item(Icons.unarchive, "Unarchive", choose { Repo.archive(listOf(m.id), false) })
        Item(Icons.trash, "Delete", choose { delete(listOf(m.id)) }, danger = true)
    }
}

private fun planned(m: Message) = m.remind_at?.takeIf { it > System.currentTimeMillis() }

private fun remind(context: Context, m: Message, done: () -> Unit) {
    val now = Calendar.getInstance().apply {
        add(Calendar.MINUTE, 90) // the next full hour that is at least half an hour away
        set(Calendar.MINUTE, 0)
    }
    pickTime(context, planned(m) ?: now.timeInMillis, if (planned(m) == null) null else { -> Repo.remind(m.id, null) }) {
        Repo.remind(m.id, it)
        done()
    }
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
private fun ToNewest(show: Boolean, unseen: Boolean, modifier: Modifier, click: () -> Unit) {
    val c = LocalPalette.current
    AnimatedVisibility(show, modifier, fadeIn(tween(150)) + scaleIn(tween(150), .8f), fadeOut(tween(150)) + scaleOut(tween(150), .8f)) {
        Box {
            SmallFloatingActionButton(click, Modifier.padding(12.dp), containerColor = c.bar, contentColor = c.ink) { Icon(Icons.down.value, "Go to the newest message") }
            val dot by animateFloatAsState(if (unseen) 1f else 0f)
            Box(Modifier.align(Alignment.TopEnd).padding(14.dp).size(12.dp).scale(dot).background(Marigold, CircleShape))
        }
    }
}

/** What Repo.notice says. It leaves by itself, or when it's touched. */
@Composable
private fun Notice(modifier: Modifier) {
    val now by Repo.notice.collectAsState()
    var text by remember { mutableStateOf("") }
    if (now.isNotEmpty()) text = now
    LaunchedEffect(now) {
        delay(12_000)
        Repo.notice.value = ""
    }
    AnimatedVisibility(now.isNotEmpty(), modifier, fadeIn(tween(150)) + slideInVertically(tween(180)) { it / 3 }, fadeOut(tween(150))) { Text(
        text,
        Modifier.padding(12.dp).widthIn(max = 480.dp).background(Color(0xF03C4A50), RoundedCornerShape(12.dp)).clickable(onClickLabel = "Close") { Repo.notice.value = "" }
            .semantics { liveRegion = LiveRegionMode.Polite }.padding(horizontal = 16.dp, vertical = 12.dp),
        Color.White, fontSize = 15.sp, lineHeight = 21.sp,
    ) }
}

/** Only worth mentioning when it takes a while. */
@Composable
private fun Connecting(now: Boolean) {
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(now) {
        if (now) delay(1000)
        show = now
    }
    AnimatedVisibility(show, enter = fadeIn(), exit = fadeOut()) { Text("Connecting…", color = LocalPalette.current.quiet, fontSize = 14.sp) }
}

/** What isn't worth a flash if it's over sooner. */
@Composable
fun Late(wait: Long, content: @Composable () -> Unit) {
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(wait)
        show = true
    }
    if (show) Box(arriving()) { content() }
}

@Composable
private fun Empty(text: String) = Text(
    text, Modifier.padding(top = 160.dp).widthIn(max = 280.dp), LocalPalette.current.quiet, fontSize = 16.sp, lineHeight = 22.sp, textAlign = TextAlign.Center,
)

/** For everything that says "Today". */
val LocalToday = compositionLocalOf { 0 }

/** Changes at midnight, and if the phone has slept then, as soon as the app is on the screen. */
@Composable
fun today(): Int {
    var today by remember { mutableIntStateOf(day(System.currentTimeMillis())) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val now = System.currentTimeMillis()
                today = day(now)
                delay(60_000 - now % 60_000)
            }
        }
    }
    return today
}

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
        remember(day(time), LocalToday.current) { dayLabel(context, time) },
        Modifier.background(Color(0xB83C4A50), RoundedCornerShape(12.dp)).padding(horizontal = 11.dp, vertical = 3.dp),
        Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium,
    )
}

/** The pinned messages are out of the way while somebody scrolls up, and come back when they scroll down. */
private class Passing(private val list: LazyListState, private val slop: Float) : NestedScrollConnection {
    var hidden by mutableStateOf(false)
    private var way = 0f

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        way = if (way * consumed.y < 0) consumed.y else way + consumed.y
        // Near the newest one, the notes could all fit without the bar.
        val far = list.firstVisibleItemIndex > 1 || list.firstVisibleItemScrollOffset > 10 * slop
        if (way < -slop || (way > slop && far)) hidden = way > 0
        return Offset.Zero
    }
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
