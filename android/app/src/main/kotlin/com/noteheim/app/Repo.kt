package com.noteheim.app

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.PowerManager
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import coil3.SingletonImageLoader
import com.noteheim.app.ui.Maps
import com.noteheim.app.ui.onlyLink
import com.noteheim.app.ui.say
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.BufferedSink
import okio.buffer
import okio.source
import org.unifiedpush.android.connector.data.PushEndpoint
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min
import kotlin.random.Random

private const val PAGE = 60

/** Texts that go out together: this many, or this many encrypted characters. The server takes 1.9 MB. */
private const val TOGETHER = 200
private const val TOGETHER_SIZE = 1_000_000
private const val MIN_CHUNK = 256L * 1024

/** After this long, a page that can't be reached is left as a plain link. */
private const val GIVE_UP = 7 * 24 * 3600_000L

/** What a repetition doesn't change. */
private val REFUSED = listOf(400, 403, 404, 410, 413, 507)

/** Whoever had a reminder in this time uses them. */
private const val MONTH = 30 * 24 * 3600_000L

/** Local data, the connection and the outbox. The same rules as web/src/lib/sync.ts. State changes on the main thread only. */
@SuppressLint("StaticFieldLeak") // the application context lives as long as the process
object Repo {
    private lateinit var context: Context
    lateinit var api: Api
        private set
    private lateinit var db: Db
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val disk = Dispatchers.IO.limitedParallelism(1)

    val me = MutableStateFlow<Me?>(null)
    val messages = MutableStateFlow<List<Message>>(emptyList())
    /** Everything in the archive, oldest first, while it's open. */
    val archive = MutableStateFlow<List<Message>?>(null)
    val outbox = MutableStateFlow<List<Op>>(emptyList())
    val online = MutableStateFlow(false)

    /** Goes up with every new one. What the server doesn't repeat has to be loaded again then. */
    val connection = MutableStateFlow(0)

    /** Notes that are or were pinned or soon will be, by id, also those that aren't in [messages]. */
    val pins = MutableStateFlow<Map<String, Message>>(emptyMap())

    /** All of the history is on this phone. */
    val complete = MutableStateFlow(false)

    /** Fraction done, by file id, for uploads and for files being fetched to open. */
    val progress = MutableStateFlow<Map<String, Float>>(emptyMap())

    /** The id of the video that is being compressed, [progress] says how far it is. */
    val compressing = MutableStateFlow<String?>(null)

    /** Files the cloud has deleted to make space. Their notes are still here. */
    val removed = MutableStateFlow<Set<String>>(emptySet())

    /** The cloud has no space for a file, and the person should decide. */
    val full = MutableStateFlow(false)

    /** Something to tell that is too long for a toast. */
    val notice = MutableStateFlow("")

    /** Deleted since the app was started, for a search or a selection that has them from before that. */
    val gone = MutableStateFlow<Set<String>>(emptySet())
    val signedOut = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    private var cursor = 0L

    /** What is in [messages] goes back to the oldest note on this phone. */
    private var atStart = false

    /** And up to the newest one. Not after a jump far back. */
    val atEnd = MutableStateFlow(true)

    private class Loaded(val messages: List<Message>, val outbox: List<Op>, val cursor: Long, val complete: Boolean, val removed: Set<String>, val pins: List<Message>)

    private lateinit var loading: FutureTask<Loaded>

    /** Reads the latest messages on another thread while Android is still setting up the window. */
    fun begin(app: Context) {
        context = app
        loading = FutureTask {
            api = Api(app.getSharedPreferences("app", Context.MODE_PRIVATE))
            db = Db(app)
            Live.load(app)
            Maps.load(app)
            Speech.load(app)
            val outbox = db.outbox()
            Loaded(db.before(Long.MAX_VALUE, PAGE), outbox, db.meta("cursor") ?: 0, db.meta("complete") == 1L, db.removed(), db.pinned(outbox))
        }
        Thread(loading, "load").apply { priority = Thread.MAX_PRIORITY }.start()
    }

    /** Waits for [begin], so the first frame already has messages in it. */
    fun ready() {
        if (me.value != null) return
        val l = loading.get()
        me.value = api.session.me ?: return
        messages.value = l.messages
        outbox.value = l.outbox
        track(l.pins)
        cursor = l.cursor
        complete.value = l.complete
        removed.value = l.removed
        atStart = l.messages.size < PAGE
        scope.launch { takeDraft() }
    }

    /** There is no server (yet). */
    val local get() = me.value?.id == NOBODY.id

    /* ---------- Receiving ---------- */

    private val wake = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private suspend fun pause(ms: Long) = withTimeoutOrNull(ms) { wake.first() }
    private fun backoff(attempt: Int) = (min(30_000.0, 500.0 * (1L shl min(attempt, 10))) * Random.nextDouble(0.75, 1.25)).toLong()

    /** The app is on the screen. */
    val front = MutableStateFlow(false)
    private var following: Job? = null
    private var network: Network? = null
    private val networks = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) {
            scope.launch {
                if (network != null && network != n) connect()
                network = n
                wake.tryEmit(Unit)
            }
        }
    }

    val signedIn get() = me.value != null && api.session.run { key.isNotEmpty() && token.isNotEmpty() }

    /** Goes on when the screen that asked for it is closed. */
    fun update() {
        scope.launch {
            try {
                Updates.install(context)
            } catch (_: IOException) {
                say(context, "The update couldn't be downloaded. Please try again later.")
            }
        }
    }

    /** The app came to the front. Never trusts a connection from before: the phone may have slept or moved. */
    fun start() {
        front.value = true
        scope.launch { Updates.check(context) }
        if (me.value != null) scope.launch(Dispatchers.IO) { db.index() }
        if (me.value != null) Speech.transcribeAll()
        if (local) {
            complete.value = true
            Lane.entries.forEach(::pump)
            ring()
            scope.launch { addOldPreviews() }
            Live.resume(context)
            return
        }
        if (!signedIn) return
        hangUp()
        network = null
        context.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networks)
        connect()
        Lane.entries.forEach(::pump)
        wake.tryEmit(Unit)
        ring()
        Live.resume(context)
        scope.launch { askForPushes() }
    }

    private fun hangUp() {
        following?.cancel() ?: return
        following = null
        // Batches without a note don't write it down, see [listen].
        if (cursor > 0) cursor.let { scope.launch(disk) { db.put("cursor", it) } }
        context.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networks)
    }

    /** The app left the screen. While it shares a live location it has to hear when somebody looks. */
    fun stop() {
        front.value = false
        Speech.rest()
        if (Live.here.value == null) rest()
    }

    /** The end of a live location, maybe with the app closed. */
    fun rest() {
        if (front.value || following == null) return
        hangUp()
        if (outbox.value.any { it.error == null }) SendWorker.schedule(context)
        scope.launch { scheduleSync() }
    }

    /**
     * Changed reminders come with a push, and one look a day is for those that got lost. Without pushes the phone has to
     * ask. In the cloud every question counts, so there only whoever uses reminders asks as often as Android allows.
     */
    private suspend fun scheduleSync() {
        val often = !api.session.cloud || withContext(disk) { db.reminders(System.currentTimeMillis() - MONTH).isNotEmpty() }
        if (signedIn) SyncWorker.schedule(context, if (api.session.push > 0) 24 * 60 else if (often) 15 else 240)
    }

    private var asked = false

    /** After signing in, and then once a week, in case one side has lost the address. */
    private suspend fun askForPushes() {
        if (asked || System.currentTimeMillis() - api.session.push < WEEK || !Push.available(context)) return
        asked = true
        try {
            Push.register(context, api.call<PushKey>("GET", "/api/push").key)
        } catch (_: IOException) {
            asked = false
        } catch (_: ApiException) {
        }
    }

    /** Also when Google has changed the address by itself. Then the app may be closed. */
    fun subscribe(to: PushEndpoint) = scope.launch {
        ready()
        val keys = to.pubKeySet ?: return@launch
        if (!signedIn) return@launch
        try {
            api.call<Unit>("PUT", "/api/push", obj("endpoint" to to.url, "p256dh" to keys.pubKey, "auth" to keys.auth, "reminders" to emptyList<String>(), "app" to true))
            api.session = api.session.copy(push = System.currentTimeMillis())
        } catch (_: IOException) {
            asked = false
        } catch (_: ApiException) {
        }
        scheduleSync()
    }

    /** A note whose reminder has changed on another device. Only its id if it was too long for a push. */
    fun pushed(text: String) = scope.launch {
        // Otherwise the phone may fall asleep again before the alarm is set.
        val awake = context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "noteheim:push")
        awake.acquire(20_000)
        try {
            ready()
            if (!signedIn || cursor == 0L) return@launch
            val message = runCatching { json.decodeFromString<WireMessage>(text) }.getOrNull()?.open(api.session.notes) ?: return@launch catchUp()
            if (message.body == UNREADABLE) return@launch // from another account
            withContext(disk) { db.save(listOf(message)) }
            show(listOf(message))
            ring().join()
        } finally {
            if (awake.isHeld) awake.release()
        }
    }

    /** Rings for due reminders and sets the next alarm. Called whenever a reminder may have changed. */
    fun ring(): Job {
        val mine = outbox.value
        return scope.launch(disk) { if (me.value != null) ring(context, db, mine) else alarm(context, null) }
    }

    private fun connect() {
        if (!signedIn) return
        following?.cancel()
        following = scope.launch { follow() }
        val pool = api.http.connectionPool
        scope.launch(Dispatchers.IO) { pool.evictAll() }
    }

    private suspend fun follow() {
        var attempt = 0
        while (true) {
            var rest: Long? = null
            try {
                if (cursor == 0L) firstLoad()
                val backfill = scope.launch { backfill() }
                try {
                    listen {
                        attempt = 0
                        true
                    }
                } finally {
                    backfill.cancel()
                }
            } catch (e: ApiException) {
                if (expired(e)) return
                rest = e.rest
                if (e.status == 403 && attempt == 0) notice.value = e.message!! // suspended
            } catch (_: IOException) {
            }
            online.value = false
            pause(rest ?: backoff(attempt++))
        }
    }

    private var socket: WebSocket? = null

    /** The name of the [socket]. It doesn't get the notes back that this phone sends with it, see [change]. */
    private var name = ""

    /** Receives changes for as long as `more` wants them. Nothing runs on the server between two of them. */
    private suspend fun listen(more: (Batch) -> Boolean) {
        val texts = Channel<String>(Channel.UNLIMITED)
        val opened = AtomicBoolean()
        name = newKey().take(32)
        val ws = api.sockets.newWebSocket(
            Request.Builder().url(api.url("/api/events?since=$cursor&as=$name")).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) = opened.set(true)
                override fun onMessage(webSocket: WebSocket, text: String) {
                    texts.trySend(text)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    texts.close(if (code < 4400) null else refusal(code - 4000, if (reason.startsWith("{")) reason else "${obj("error" to reason)}", true))
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    texts.close(t as? IOException ?: IOException(t))
                }
            },
        )
        socket = ws
        var first = true
        try {
            for (text in texts) {
                val (batch, messages) = withContext(Dispatchers.Default) { json.decodeFromString<Batch>(text).let { it to open(it.messages.orEmpty()) } }
                // Stored before it is shown, in one transaction with the cursor.
                if (!batch.reset && messages.isNotEmpty()) withContext(disk) { db.save(messages, "cursor" to batch.cursor) }
                heard(batch, messages)
                if (first) connection.value++
                first = false
                if (batch.reset || batch.messages != null && !more(batch)) return
                if (batch.more) ws.send("more")
            }
        } catch (e: IOException) {
            // It doesn't say why the connection was refused, but any other request does.
            if (!opened.get()) api.call<Unit>("GET", "/api/me")
            throw e
        } finally {
            ws.close(1000, null)
        }
    }

    private suspend fun heard(batch: Batch, messages: List<Message>) {
        if (me.value == null) return // signed out in the meantime
        val s = api.session
        val now = s.copy(me = batch.me ?: s.me, browsers = batch.push ?: s.browsers)
        if (now != s) api.session = now
        me.value = now.me
        // Only the first message of a connection has both.
        batch.lists?.let { Lists.all = if (batch.me != null) it else Lists.all.with(it) }
        if (batch.messages != null) receive(batch, messages)
        Live.heard(batch)
        if (batch.lists != null || messages.isNotEmpty()) Lists.check()
        batch.polls?.let(Polls::heard)
        batch.limit?.let(::warn)
        batch.removed?.let(::markRemoved)
        if (batch.removed != null || now.me != s.me) retryBig()
    }

    /** About a live location, for whoever shares or watches it. If it gets lost, the next one follows soon. */
    fun signal(what: String, id: String, vararg content: Pair<String, Any?>) {
        if (signedIn) socket?.send("${obj(what to obj("id" to id, *content))}")
    }

    fun markRemoved(files: List<String>) {
        removed.update { it + files }
        scope.launch(disk) { for (f in files) db.put("removed:$f", 1) }
    }

    /** Says it once a day, not for every note that has to wait, and only while somebody is looking. */
    fun warn(l: Limit) = scope.launch {
        if (!front.value) return@launch
        val now = System.currentTimeMillis()
        val prefs = context.getSharedPreferences("said", Context.MODE_PRIVATE)
        val key = "${l.kind} ${if (l.left > 0) "soon" else "now"}"
        val today = DateFormat.getDateFormat(context).format(now)
        if (prefs.getString(key, null) == today) return@launch
        prefs.edit().putString(key, today).apply()
        val month = l.until - now > 24 * 3600_000
        val then = if (month) DateUtils.formatDateTime(context, l.until, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_NO_YEAR) else DateFormat.getTimeFormat(context).format(l.until)
        notice.value = limitText(l.kind, l.left, then, month, outbox.value.sumOf { it.files.size })
    }

    /** For [SyncWorker]: one look at what has changed while the app was closed. */
    suspend fun catchUp() {
        ready()
        if (!signedIn || following != null || cursor == 0L) return
        try {
            listen { it.more }
        } catch (_: IOException) {
        } catch (_: ApiException) {
        }
        if (following == null) online.value = false
        ring().join()
        scheduleSync() // there may be the first reminder now
    }

    private fun open(messages: List<WireMessage>) = api.session.notes.let { notes -> messages.map { it.open(notes) } }

    private suspend fun receive(batch: Batch, messages: List<Message>) {
        if (batch.reset) {
            // The server's database is older than ours (restored from a backup). Unsent changes are kept.
            unload()
            removed.value = emptySet()
            withContext(disk) { db.clear(outboxToo = false) }
            return
        }
        cursor = batch.cursor
        show(messages)
        if (messages.isNotEmpty()) ring()
        addPreviews(messages)
        if (!online.value) {
            online.value = true
            wake.tryEmit(Unit) // the outbox may be waiting for the server to come back
        }
    }

    /** Goes up with every change of [messages], see [read]. */
    private var shown = 0

    private fun track(incoming: List<Message>) {
        val waiting = outbox.value.filter { it.kind == Kind.Pin }.mapTo(HashSet()) { it.id }
        pins.update { have ->
            have + incoming.filter { m -> have[m.id]?.let { it.seq < m.seq } ?: (m.pinned_at != null || m.id in waiting) }.associateBy { it.id }
        }
    }

    private fun show(incoming: List<Message>) {
        if (incoming.isEmpty()) return
        shown++
        track(incoming)
        gone.update { it + incoming.filter { m -> m.deleted }.map { m -> m.id } }
        val have = messages.value
        messages.value = merge(
            have, incoming,
            if (atStart) Long.MIN_VALUE else have.firstOrNull()?.created_at ?: Long.MIN_VALUE,
            if (atEnd.value) Long.MAX_VALUE else have.lastOrNull()?.created_at ?: Long.MAX_VALUE,
        )
        archive.update { all -> all?.let { merge(it, incoming.filter { m -> m.deleted || m.archived_at != null || all.any { a -> a.id == m.id } }, Long.MIN_VALUE) } }
    }

    private fun hide(id: String) {
        shown++
        gone.update { it + id }
        messages.update { all -> all.filter { it.id != id } }
        archive.update { all -> all?.filter { it.id != id } }
    }

    /** Nothing is known to be on this phone anymore. */
    private fun unload() {
        shown++
        gone.value = emptySet()
        messages.value = emptyList()
        pins.value = emptyMap()
        archive.value = null
        cursor = 0
        complete.value = false
        atStart = false
        atEnd.value = true
    }

    /** A new device shows the latest messages at once. Everything older follows in [backfill]. */
    private suspend fun firstLoad() {
        val page = api.call<Page>("GET", "/api/messages")
        val messages = withContext(Dispatchers.Default) { open(page.messages) }
        withContext(disk) {
            db.save(
                messages,
                "cursor" to page.cursor,
                "complete" to if (page.more) 0 else 1,
                "oldest" to (page.messages.lastOrNull()?.created_at ?: 0),
            )
        }
        show(messages)
        complete.value = !page.more
        atStart = complete.value
        cursor = page.cursor
    }

    private val tried = HashSet<Pair<String, Long>>()
    private val previews = Mutex()

    /**
     * The sender only marks a single link. The first device that can open pages adds the title, for all the others too.
     * An unreachable page is tried again when the app is started the next time.
     */
    private fun addPreviews(messages: List<Message>) {
        for (m in messages) {
            val url = onlyLink(m.body)
            if (url == null || m.preview == null || m.preview.title.isNotEmpty() || !tried.add(m.id to m.seq)) continue
            scope.launch {
                try {
                    previews.withLock { addPreview(m, url) }
                } catch (_: IOException) {
                } catch (_: ApiException) {
                } catch (_: IllegalArgumentException) { // not a valid address
                }
            }
        }
    }

    private suspend fun addPreview(m: Message, url: String) {
        val notes = if (local) null else api.session.notes
        val preview = try {
            fetchPreview(url)
        } catch (e: IOException) {
            if (System.currentTimeMillis() - (m.edited_at ?: m.created_at) < GIVE_UP) throw e
            null
        }
        improve(m.copy(preview = preview), notes)
    }

    private suspend fun improve(m: Message, notes: Notes?) {
        if (notes == null) {
            val next = m.copy(seq = m.seq + 1)
            if (withContext(disk) { db.replace(next) }) show(listOf(next))
            return
        }
        // The server ignores it if the note has changed in the meantime. The result arrives through the socket.
        val data = withContext(Dispatchers.Default) { notes.seal(m.id, Content(m.body, m.files, m.preview, m.remind_at, m.pinned_at, m.archived_at)) }
        api.call<WireMessage>("PATCH", "/api/messages/${m.id}", obj("data" to data, "seq" to m.seq, "push_at" to pushAt(future(m.remind_at))))
    }

    /** Links that arrived with the history, or whose page couldn't be reached the last time. */
    private var checkedOld = false
    private suspend fun addOldPreviews() {
        if (checkedOld || !complete.value) return
        checkedOld = true
        addPreviews(withContext(disk) { db.withoutPreview() })
    }

    private suspend fun backfill() {
        try {
            var before = withContext(disk) { db.meta("oldest") } ?: return
            if (!complete.value) coroutineScope {
                fun load(time: Long) = async { api.call<Page>("GET", "/api/messages?before=$time") }
                var next = load(before)
                while (true) {
                    val page = next.await()
                    before = page.messages.lastOrNull()?.created_at ?: before
                    if (page.more) next = load(before) // while this one is being decrypted
                    val messages = withContext(Dispatchers.Default) { open(page.messages) }
                    withContext(disk) { db.save(messages, "oldest" to before, "complete" to if (page.more) 0 else 1) }
                    track(messages)
                    atStart = false // more to scroll to
                    complete.value = !page.more
                    if (messages.any { it.remind_at != null }) ring()
                    if (!page.more) break
                }
            }
            addOldPreviews()
        } catch (_: IOException) {
        } catch (e: ApiException) {
            expired(e)
        } // the next connection continues from `oldest`
    }

    private val window = Mutex()

    /** Again if something has changed while it was being read, because [show] leaves out what isn't loaded. */
    private suspend fun read(from: Db.() -> List<Message>): List<Message> {
        while (true) {
            val before = shown
            val found = withContext(disk) { db.from() }
            if (shown == before) return found
        }
    }

    suspend fun openArchive() {
        // One that was just archived isn't marked in the database yet.
        val waiting = outbox.value.filter { it.kind == Kind.Archive }.map { it.id }
        archive.value = read { (archived() + waiting.mapNotNull(::get).filter { !it.deleted }).distinctBy { it.id }.sortedBy { it.created_at } }
    }

    /** A page of what is before the messages that are loaded. */
    suspend fun loadOlder(): Unit = window.withLock {
        val oldest = messages.value.firstOrNull()
        if (oldest == null || atStart) return
        val page = read { before(oldest.created_at, PAGE) }
        if (messages.value.firstOrNull() !== oldest) return
        atStart = page.size < PAGE
        messages.value = page + messages.value
    }

    /** After a jump: a page of what comes after them. */
    suspend fun loadNewer(): Unit = window.withLock {
        val newest = messages.value.lastOrNull()
        if (newest == null || atEnd.value) return
        val page = read { from(newest.created_at + 1, PAGE) }
        if (messages.value.lastOrNull() !== newest) return
        messages.value += page
        atEnd.value = page.size < PAGE
    }

    /** Loads the notes around a [time] instead of the ones that are loaded, so it doesn't take longer for a note from years ago. */
    suspend fun jump(time: Long): Unit = window.withLock {
        val have = messages.value
        if (have.isNotEmpty() && (atStart || have.first().created_at <= time) && (atEnd.value || have.last().created_at >= time)) return
        val page = read { before(time, PAGE) + from(time, PAGE) }
        messages.value = page
        atStart = page.count { it.created_at < time } < PAGE
        atEnd.value = page.count { it.created_at >= time } < PAGE
    }

    /** Back to the newest notes. */
    suspend fun toNewest(): Unit = window.withLock {
        if (atEnd.value) return
        val page = read { before(Long.MAX_VALUE, PAGE) }
        messages.value = page
        atStart = page.size < PAGE
        atEnd.value = true
    }

    /** With [snippets] only those, and all of them without a [q]. Also what is in the archive. */
    suspend fun search(q: String, snippets: Boolean): List<Message> {
        val mine = outbox.value
        return withContext(Dispatchers.IO) { db.search(q, snippets, mine) }
    }

    suspend fun anySnippet() = outbox.value.any { parseSnippet(it.body) != null } || withContext(Dispatchers.IO) { db.anySnippet() }

    suspend fun anyArchived() = outbox.value.any { it.archived_at != null } || withContext(Dispatchers.IO) { db.anyArchived() }

    private fun expired(e: ApiException): Boolean {
        if (e.status != 401) return false
        // Local data stays until someone signs in, so unsent messages survive an expired session.
        online.value = false
        signedOut.tryEmit(Unit)
        return true
    }

    suspend fun signedIn(session: Session) {
        val before = me.value
        val key = api.session.key
        // Only notes from before there was a server come along.
        if (local && session.me != NOBODY) moveToOutbox()
        // Another account must never see, or send, what the previous one left on this device.
        // The id alone doesn't say it, every server has an account number 1.
        else if (before != null && (before.id != session.me!!.id || key.isNotEmpty() && key != session.key)) forget()
        api.session = session
        me.value = session.me
        start()
    }

    private suspend fun signOut() {
        if (!local) runCatching { api.call<Unit>("POST", "/api/logout") }.onFailure { if (it is CancellationException) throw it }
        forget()
        api.session = Session(url = api.session.url, cloud = api.session.cloud)
    }

    /** Outlives the screen it is called from. */
    fun leave() = scope.launch { signOut() }

    private suspend fun forget() {
        Live.forget()
        Lists.forget()
        Polls.forget()
        Speech.forget()
        hangUp()
        sending.values.forEach { it.cancel() }
        me.value = null
        unload()
        outbox.value = emptyList()
        progress.value = emptyMap()
        removed.value = emptySet()
        full.value = false
        notice.value = ""
        checkedOld = false
        SyncWorker.cancel(context)
        Push.unregister(context)
        asked = false
        ring()
        withContext(disk) {
            db.clear(outboxToo = true)
            File(context.filesDir, "outbox").deleteRecursively()
            draft.delete()
            File(context.cacheDir, "opened").deleteRecursively()
            SingletonImageLoader.get(context).run { memoryCache?.clear(); diskCache?.clear() }
        }
        unload() // it may have been read again just before
    }

    /* ---------- Sending ---------- */

    /** Files wait here until they are on the server. */
    fun original(id: String) = File(context.filesDir, "outbox/$id").apply { parentFile?.mkdirs() }
    fun thumbnail(id: String) = File(context.filesDir, "outbox/$id.thumb")

    /** A compressed video, until it takes the place of the original. */
    private fun small(id: String) = File(context.filesDir, "outbox/$id.mp4")

    /** Files left behind when Android ended the app while they were being added. */
    fun tidy(keep: List<String>) {
        // ponytail: without a server, leftovers stay until there is one. The folder also has the only copies then.
        if (me.value == null || local) return
        val known = keep.toSet() + outbox.value.flatMap { op -> op.files.map { it.id } }
        val yesterday = System.currentTimeMillis() - 24 * 3600_000
        scope.launch(disk) {
            File(context.filesDir, "outbox").listFiles()?.forEach {
                if (it.name.substringBefore('.') !in known && it.lastModified() < yesterday) it.delete()
            }
        }
    }

    private var last = 0L
    private val running = HashSet<Lane>()
    private val sending = HashMap<String, Job>()

    private fun enqueue(kind: Kind, id: String, body: String, files: List<FileInfo>, lane: Lane, remindAt: Long? = null, quiet: Boolean = false, base: String? = null, shrink: Map<String, Shape> = emptyMap(), pinnedAt: Long? = null, archivedAt: Long? = null) {
        val now = System.currentTimeMillis()
        last = maxOf(last + 1, now * 1000)
        val op = Op(last, kind, id, body, files, remindAt, archivedAt, lane, now, quiet = quiet, base = base, shrink = shrink, pinned_at = pinnedAt)
        outbox.update { it + op }
        scope.launch(disk) { db.put(op) }
        pump(lane)
    }

    private fun dequeue(ops: List<Op>, keepFiles: Boolean = false) {
        val gone = ops.mapTo(HashSet()) { it.n }
        val files = ops.flatMap { it.files }
        outbox.update { all -> all.filter { it.n !in gone } }
        progress.update { it - files.mapTo(HashSet()) { f -> f.id } }
        scope.launch(disk) {
            db.remove(ops)
            if (!keepFiles) for (f in files) {
                original(f.id).delete()
                small(f.id).delete()
                thumbnail(f.id).delete()
            }
        }
    }

    /** Returns the id of the new note. [shrink]: what its videos are compressed to first. */
    fun send(body: String, files: List<FileInfo> = emptyList(), id: String = UUID.randomUUID().toString(), shrink: Map<String, Shape> = emptyMap()): String {
        if (body.isNotEmpty() || files.isNotEmpty()) enqueue(Kind.Create, id, body, files, if (files.isEmpty()) Lane.Text else Lane.Upload, shrink = shrink)
        scope.launch { toNewest() } // otherwise it would disappear once it's sent
        return id
    }

    /** Somebody has written [body] in a note that said [base]. */
    fun edit(id: String, base: String, body: String) {
        dequeue(outbox.value.filter { it.id == id && it.kind == Kind.Edit && !it.quiet && it.error != null }) // what was refused would stay in the way
        // A change to a message that is still being sent has to wait for it, in the same lane.
        enqueue(Kind.Edit, id, body, emptyList(), outbox.value.find { it.id == id }?.lane ?: Lane.Text, base = base)
    }

    /** A change of a checklist or a snippet from [base]. It isn't marked as edited, because every tick is one. */
    fun editList(id: String, base: String, body: String) {
        val ops = outbox.value.filter { it.id == id }
        // Two that are waiting become one. Not when the first one is on its way, because the server may have it already.
        val joined = ops.lastOrNull()?.takeIf { it.quiet && it.base != null && it.body == base && (ops.size > 1 || id !in sending) }
        if (joined != null) dequeue(listOf(joined))
        enqueue(Kind.Edit, id, body, emptyList(), outbox.value.find { it.id == id }?.lane ?: Lane.Text, quiet = true, base = joined?.base ?: base)
    }

    private val draft get() = File(context.filesDir, "snippet.json")

    /** Null once it's in the outbox, which is written to the disk before this. */
    fun keepDraft(d: Draft?) = scope.launch(disk) {
        if (d == null) draft.delete()
        else File(context.filesDir, "snippet.new").run {
            writeText(json.encodeToString(d))
            renameTo(draft)
        }
    }

    private suspend fun takeDraft() {
        val d = withContext(disk) { runCatching { json.decodeFromString<Draft>(draft.readText()) }.getOrNull() } ?: return
        if (d.base != null) editList(d.id, d.base, d.body)
        else if (outbox.value.none { it.id == d.id } && saved(d.id) == null) send(d.body, id = d.id)
        keepDraft(null)
    }

    /** Something the app has found out about a note, see [Op.quiet]. */
    fun amend(id: String, body: String) {
        dequeue(outbox.value.filter { it.id == id && it.quiet }) // only the newest counts
        enqueue(Kind.Edit, id, body, emptyList(), outbox.value.find { it.id == id }?.lane ?: Lane.Text, quiet = true)
    }

    /** Null removes the reminder. */
    fun remind(id: String, at: Long?) {
        enqueue(Kind.Remind, id, "", emptyList(), outbox.value.find { it.id == id }?.lane ?: Lane.Text, at)
        ring()
    }

    fun pin(id: String, on: Boolean) {
        enqueue(Kind.Pin, id, "", emptyList(), outbox.value.find { it.id == id }?.lane ?: Lane.Text, pinnedAt = if (on) System.currentTimeMillis() else null)
        track(messages.value.filter { it.id == id })
    }

    /** Into the archive, or back to the chat. */
    fun archive(ids: Collection<String>, on: Boolean) {
        val at = if (on) System.currentTimeMillis() else null
        for (id in ids) enqueue(Kind.Archive, id, "", emptyList(), outbox.value.find { it.id == id }?.lane ?: Lane.Text, archivedAt = at)
        val what = if (ids.size == 1) "Message" else "${ids.size} messages"
        say(context, if (on) "$what archived, search can open the archive" else "$what moved back to the chat")
    }

    /** As the server has it. */
    suspend fun saved(id: String): Message? = messages.value.find { it.id == id } ?: withContext(disk) { db.get(id) }

    /** With this phone's unsent changes. */
    suspend fun find(id: String): Message? {
        val m = saved(id)
        return overlay(listOfNotNull(m?.takeIf { !it.deleted }), outbox.value).find { it.id == id }
    }

    fun delete(id: String) {
        sending[id]?.cancel()
        dequeue(outbox.value.filter { it.id == id })
        // Sent even if the message never left this device: the request may already have been on its way.
        enqueue(Kind.Delete, id, "", emptyList(), Lane.Text)
        ring()
    }

    /** There is a new plan or more space. */
    fun retryBig() = retry(*outbox.value.filter { it.need > 0 || it.big }.map { it.id }.toTypedArray())

    fun retry(vararg ids: String) {
        outbox.update { all -> all.map { if (it.id in ids) it.copy(error = null, need = 0, big = false) else it } }
        val ops = outbox.value.filter { it.id in ids }
        scope.launch(disk) { ops.forEach(db::put) }
        Lane.entries.forEach(::pump)
    }

    private var together = TOGETHER

    private fun pump(lane: Lane) {
        if (!(signedIn || local) || !running.add(lane)) return
        scope.launch {
            try {
                var attempt = 0
                while (me.value != null) {
                    val ops = next(outbox.value, lane, if (lane == Lane.Text || local) together else 1)
                    if (ops.isEmpty()) {
                        if (lane == Lane.Text) together = TOGETHER
                        return@launch
                    }
                    var answers = emptyList<Pair<Op, Exception?>>()
                    val job = launch {
                        answers = try {
                            deliver(ops)
                        } catch (e: IOException) {
                            listOf(ops[0] to e)
                        } catch (e: ApiException) {
                            listOf(ops[0] to e)
                        }
                    }
                    for (op in ops) sending[op.id] = job
                    job.join()
                    for (op in ops) sending.remove(op.id)
                    if (job.isCancelled) continue // one was deleted while sending
                    val done = answers.filter { it.second == null }.map { it.first }
                    if (done.isNotEmpty()) {
                        dequeue(done, keepFiles = local)
                        attempt = 0
                    }
                    var later: Exception? = null
                    for ((op, e) in answers) when {
                        e == null -> {}
                        e is ApiException && expired(e) -> return@launch
                        // Anything but a clear refusal by the server is worth repeating. Repeats are harmless.
                        e !is ApiException || e.status !in REFUSED -> later = later ?: e
                        else -> refused(op, e)
                    }
                    later?.let { e ->
                        val rest = (e as? ApiException)?.rest
                        (e as? ApiException)?.extra?.run { if (kind != null) warn(Limit(kind, 0, until)) }
                        resting.update { if (rest == null) it - lane else it + (lane to System.currentTimeMillis() + rest) }
                        pause(rest ?: backoff(attempt++))
                    }
                }
            } finally {
                running.remove(lane)
            }
        }
    }

    private suspend fun refused(op: Op, e: ApiException) {
        // Nobody loses what they have written for minutes. In a note that is gone there is nothing to try again though.
        val typed = op.kind == Kind.Edit && !op.quiet
        if (typed && e.status == 404) {
            val changes = outbox.value.filter { it.id == op.id }
            val body = changes.last { it.kind == Kind.Edit }.body
            dequeue(changes)
            if (body.isNotEmpty()) {
                notice.value = "This note was deleted on another device. What you wrote is a new note."
                send(body)
            }
            return
        }
        if (op.kind != Kind.Create && !((typed || op.base != null && parseSnippet(op.body) != null) && e.status != 404)) {
            dequeue(listOf(op))
            if (op.kind == Kind.Remind) say(context, "The reminder couldn't be saved")
            if (op.kind == Kind.Pin) say(context, "The message couldn't be ${if (op.pinned_at == null) "un" else ""}pinned")
            if (op.kind == Kind.Archive) say(context, if (op.archived_at != null) "The message couldn't be archived" else "The message couldn't be moved back to the chat")
            if (op.base != null) notice.value = "The ${if (parseSnippet(op.body) == null) "checklist" else "snippet"} couldn't be saved. ${e.message}"
            return
        }
        val now = outbox.value.find { it.n == op.n } ?: op // its videos may have been compressed since
        val failed = now.copy(error = e.message, need = if (e.extra.full) e.extra.need else 0, big = e.extra.big)
        if (e.extra.full && front.value) full.value = true
        outbox.update { all -> all.map { if (it.n == op.n) failed else it } }
        withContext(disk) { db.put(failed) }
    }

    /** What has become of each. Those that aren't in the result come again. */
    private suspend fun deliver(ops: List<Op>): List<Pair<Op, Exception?>> {
        val op = ops[0]
        if (op.kind == Kind.Create) return ops.map { compressed(it) }.let { if (local) settle(it) else create(it) }
        if (local) settle(op)
        else if (op.kind == Kind.Delete) {
            val m = messages.value.find { it.id == op.id } ?: withContext(disk) { db.get(op.id) }
            api.call<Unit>("DELETE", "/api/messages/${op.id}${if (future(m?.remind_at) != null) "?wake=1" else ""}")
            // The tombstone arrives through the socket. Hide the message now, so it can't flash up in between.
            hide(op.id)
        } else {
            change(op)
            Lists.check(op.id)
        }
        return listOf(op to null)
    }

    /**
     * The note with its videos compressed. All of it happens before the first byte is sent, because the rest of a file
     * has to be from the same one. The outbox knows about the new file before it takes the place of the original, so
     * this can go on wherever it was when Android ended the app.
     */
    private suspend fun compressed(op: Op): Op {
        var now = op
        for (f in op.files) {
            val file = original(f.id)
            val small = small(f.id)
            now.shrink[f.id]?.let { shape ->
                compressing.value = f.id
                val done = try {
                    shrink(context, file, shape, small) { report(f.id, it) }
                    small.length() in 1 until file.length()
                } catch (e: CancellationException) {
                    small.delete()
                    throw e
                } catch (e: Exception) {
                    Log.w("noteheim", "The video couldn't be compressed", e)
                    false
                } finally {
                    compressing.value = null
                    report(f.id, null)
                }
                if (!done) small.delete()
                val new = if (done) f.copy(name = renamed(f.name, "video/mp4"), mime = "video/mp4", size = small.length(), width = shape.width, height = shape.height) else f
                now = now.copy(files = now.files.map { if (it.id == f.id) new else it }, shrink = now.shrink - f.id)
                withContext(disk) { db.put(now) }
            }
            // From here to the next pause nothing can come in between, so nobody reads one of them with the size of the other.
            if (small.exists()) small.renameTo(file)
            if (now != op) outbox.update { all -> all.map { if (it.n == op.n) now else it } }
        }
        return now
    }

    /** As many of the notes as fit into one request. One with files is alone. */
    private suspend fun create(ops: List<Op>): List<Pair<Op, Exception?>> {
        val op = ops[0]
        for (f in op.files) upload(f)
        // The file is up. Notes written before it go first, so they stay above it, unless they are stuck.
        if (op.lane == Lane.Upload && !op.moved) {
            withTimeoutOrNull(10_000) { outbox.first { all -> all.none { it.lane == Lane.Text && it.n < op.n && it.error == null } } }
        }
        val notes = api.session.notes
        return withContext(Dispatchers.Default) {
            var size = 0
            val contents = ArrayList<Content>()
            val sealed = ArrayList<JsonObject>()
            for (o in ops) {
                val content = Content(o.body, o.files, preview(o.body, o.files))
                val data = notes.seal(o.id, content)
                size += data.length
                if (size > TOGETHER_SIZE && sealed.isNotEmpty()) break
                contents += content
                sealed += obj("id" to o.id, "data" to data, "files" to o.files.map { it.id }, "created_at" to o.created_at.takeIf { o.moved })
            }
            val answers = try {
                api.call<Answers>("PUT", "/api/messages", obj("messages" to sealed, "from" to name)).messages
            } catch (e: ApiException) {
                // One of them is wrong, or a proxy in front of the server allows only smaller requests.
                if (e.status != 400 && e.status != 413 || sealed.size == 1) return@withContext ops.take(sealed.size).map { it to e }
                together = sealed.size / 2
                return@withContext emptyList()
            }
            if (answers.size != sealed.size) throw IOException("The server has left out some notes")
            val (all, saved) = answers(ops, contents, answers, notes, api.session.cloud)
            keep(saved)
            all
        }
    }

    /** Without a server this phone has the only copy, so a new note is done once it is stored here. Repeating it is harmless. */
    private suspend fun settle(ops: List<Op>): List<Pair<Op, Exception?>> {
        val (known, newest) = withContext(disk) { ops.filter { db.get(it.id) != null } to db.newest() }
        var last = newest
        val answers = (ops - known.toSet()).map { op ->
            op to ApiException(410, "This file is no longer on the phone. Please add it again.").takeIf { op.files.any { !original(it.id).exists() } }
        }
        val messages = answers.filter { it.second == null }.map { (op) ->
            // Two notes never have the same time, otherwise loadOlder() could skip one of them.
            val time = if (op.moved) op.created_at else maxOf(op.created_at, last + 1)
            last = maxOf(last, time)
            Message(op.id, op.body, time, seq = 1, files = op.files, preview = preview(op.body, op.files))
        }
        keep(messages)
        return answers + known.map { it to null }
    }

    private suspend fun settle(op: Op) {
        val old = withContext(disk) { db.get(op.id) } ?: return // deleted
        if (op.kind == Kind.Delete) {
            withContext(disk) {
                db.remove(op.id)
                for (f in old.files) {
                    original(f.id).delete()
                    thumbnail(f.id).delete()
                }
            }
            return hide(op.id)
        }
        val body = written(old.body, op)
        val m = if (op.kind == Kind.Remind) old.copy(remind_at = op.remind_at, seq = old.seq + 1)
        else if (op.kind == Kind.Pin) old.copy(pinned_at = op.pinned_at, seq = old.seq + 1)
        else if (op.kind == Kind.Archive) old.copy(archived_at = op.archived_at, seq = old.seq + 1)
        else old.copy(body = body, edited_at = if (op.quiet) old.edited_at else op.created_at, preview = if (body == old.body) old.preview else preview(body, old.files), seq = old.seq + 1)
        keep(listOf(m))
    }

    /**
     * This phone got a server. All its notes go back to the outbox, which sends them. If the app is closed before the
     * sign-in is complete, it starts without a server again and [settle] puts them back.
     */
    private suspend fun moveToOutbox() {
        // What was just written is still being stored.
        // ponytail: also a video that is being compressed. Stop that if somebody signs in right after adding a long one.
        outbox.first { all -> all.none { it.error == null } }
        val now = System.currentTimeMillis()
        outbox.value = withContext(disk) {
            db.toOutbox(now)
            db.outbox()
        }
        last = maxOf(last, outbox.value.maxOfOrNull { it.n } ?: 0)
        unload()
        checkedOld = false
        tried.clear() // the versions are counted by the server from now on
    }

    private fun preview(body: String, files: List<FileInfo>) = if (files.isEmpty() && onlyLink(body) != null) Preview() else null
    private fun future(at: Long?) = at?.takeIf { it > System.currentTimeMillis() }

    /** The time for the server, if some browser of this account needs it. The socket says so at first. */
    private suspend fun pushAt(at: Long?): Long? {
        if (at != null && following != null) withTimeoutOrNull(5000) { online.first { it } }
        return at?.takeIf { api.session.browsers }
    }

    /** Before the operation leaves the outbox, so the bubble never disappears for a frame. */
    private suspend fun keep(saved: List<Message>) {
        if (saved.isEmpty()) return
        withContext(disk) { db.save(saved) }
        withContext(Dispatchers.Main.immediate) {
            show(saved)
            addPreviews(saved)
        }
    }

    /** Everything in a note is encrypted together, so the parts that stay the same have to be sent again. */
    suspend fun change(op: Op): Message {
        val notes = api.session.notes
        val edited = op.kind == Kind.Edit
        val reminded = op.kind == Kind.Remind
        // The public link to a live location ends with it.
        val ended = op.quiet && parsePlace(op.body)?.live != null
        var m = saved(op.id) ?: throw ApiException(404, "This note no longer exists.")
        while (!m.deleted) {
            val body = written(m.body, op)
            if (op.quiet && !ended && body == m.body) break // somebody has written something in the meantime
            if (!edited && m.body == UNREADABLE) throw ApiException(400, UNREADABLE) // would replace what is there
            val content = Content(
                body, m.files, if (edited) preview(body, m.files) else m.preview,
                if (reminded) op.remind_at else m.remind_at, if (op.kind == Kind.Pin) op.pinned_at else m.pinned_at,
                if (op.kind == Kind.Archive) op.archived_at else m.archived_at,
            )
            // A new reminder is sent even if it's due already, because this phone may have been offline until now.
            val pushAt = pushAt(if (reminded) op.remind_at else future(m.remind_at))
            // Phones that are closed set their own alarm, so they have to know about the change now.
            val wake = reminded || edited && future(m.remind_at) != null
            val now = api.call<WireMessage>("PATCH", "/api/messages/${op.id}", obj(
                "data" to withContext(Dispatchers.Default) { notes.seal(op.id, content) }, "seq" to m.seq, "edited" to (edited && !op.quiet),
                "push_at" to pushAt, "wake" to wake, "copy" to Lists.copy(m, content.body), "unlink" to true.takeIf { ended },
                // Not for what isn't in the outbox: if the app ended right now, the change would never come.
                "from" to name.takeIf { op.n > 0 },
            ))
            now.linked?.let(Lists::changed)
            m = now.open(notes, content)
            keep(listOf(m))
            if (now.stored) break
            // Another device has changed the note in the meantime. Again, with what it says now.
        }
        if (m.deleted && edited && !op.quiet) throw ApiException(404, "This note no longer exists.")
        return m
    }

    private var chunk = 8L * 1024 * 1024

    /** Files that the server may have a part of. */
    private val begun = HashSet<String>()

    /** Uploads what the server doesn't have yet. Calling it again after any failure resumes. */
    private suspend fun upload(f: FileInfo) {
        val file = original(f.id)
        if (!file.exists()) throw ApiException(410, "This file is no longer on the phone. Please add it again.")
        val size = sealedSize(f.size)
        fun piece() = chunk / SEALED_FRAME * SEALED_FRAME
        // What fits into one request doesn't have to be announced before.
        var received = if (begun.add(f.id) && size in 1..piece()) 0 else api.call<Received>("POST", "/api/files", obj("id" to f.id, "size" to size)).received
        while (received < size) {
            // The same bytes come out every time, so it can start again at the beginning of a frame.
            val first = received / SEALED_FRAME
            val start = first * SEALED_FRAME
            val part = Part(f, file, first, min(piece(), size - start)) { sent -> report(f.id, (start + sent).toFloat() / size) }
            try {
                received = json.decodeFromString<Received>(api.send("PATCH", "/api/files/${f.id}?offset=$start${if (start == 0L) "&size=$size" else ""}", part)).received
            } catch (e: ApiException) {
                // A proxy in front of the server allows only smaller requests.
                if (e.status == 413 && !e.extra.big && chunk > MIN_CHUNK) chunk /= 2 else throw e
            }
        }
        val thumb = thumbnail(f.id)
        if (thumb.exists()) api.send("PUT", "/api/files/${f.id}/thumb", withContext(Dispatchers.IO) { sealFrame(f.key, 1, 0, thumb.readBytes()) }.toRequestBody(BINARY))
        begun -= f.id
    }

    /** At most a hundred updates per file, so a fast upload doesn't keep the screen busy. */
    fun report(id: String, part: Float?) = progress.update {
        val old = it[id]
        when {
            part == null -> it - id
            old == null || part - old > 0.01f || part >= 1f || part < old -> it + (id to part)
            else -> it
        }
    }

    /** Lanes that wait because of fair use, and until when. */
    private val resting = MutableStateFlow<Map<Lane, Long>>(emptyMap())

    /** For [SendWorker]: sends what is left after the app was closed. False when the rest has to wait for another day. */
    suspend fun drain(): Boolean {
        ready()
        if (!signedIn) return true
        Lane.entries.forEach(::pump)
        return combine(outbox, resting) { all, resting ->
            val now = System.currentTimeMillis()
            val left = all.filter { it.error == null }
            if (left.isEmpty()) true else if (left.all { (resting[it.lane] ?: 0) > now }) false else null
        }.first { it != null }!!
    }
}

/** What the server says about the [ops] that were sent, and the notes that it has now. */
fun answers(ops: List<Op>, contents: List<Content>, answers: List<JsonObject>, notes: Notes, cloud: Boolean): Pair<List<Pair<Op, Exception?>>, List<Message>> {
    val saved = ArrayList<Message>()
    return answers.mapIndexed { i, a ->
        val status = a["status"]?.jsonPrimitive?.int
        if (status == null) saved += json.decodeFromJsonElement<WireMessage>(a).open(notes, contents[i])
        ops[i] to status?.let { refusal(it, "$a", cloud) }
    } to saved
}

private val BINARY = "application/octet-stream".toMediaType()

/** [length] encrypted bytes, beginning with the frame [first]. */
private class Part(val info: FileInfo, val file: File, val first: Long, val length: Long, val progress: (Long) -> Unit) : RequestBody() {
    override fun contentType() = BINARY
    override fun contentLength() = length
    override fun writeTo(sink: BufferedSink) {
        FileInputStream(file).apply { channel.position(first * FRAME) }.source().buffer().use { source ->
            var sent = 0L
            var frame = first
            while (sent < length) {
                val sealed = sealFrame(info.key, 0, frame++, source.readByteArray(min(FRAME.toLong(), length - sent - 16)))
                sink.write(sealed)
                sent += sealed.size
                progress(sent)
            }
        }
    }
}

/** Finishes sending when the app is closed right after writing something. Not background sync: it runs once and only if needed. */
class SendWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.Main) {
        // Asks again later and later, up to every five hours.
        if (Repo.drain()) Result.success() else Result.retry()
    }

    companion object {
        fun schedule(context: Context) {
            val connected = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            val work = OneTimeWorkRequestBuilder<SendWorker>().setConstraints(connected).build()
            WorkManager.getInstance(context).enqueueUniqueWork("send", ExistingWorkPolicy.KEEP, work)
        }
    }
}
