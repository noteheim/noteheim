package com.noteheim.app

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.PowerManager
import android.text.format.DateFormat
import android.text.format.DateUtils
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
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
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
import java.io.IOException
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min
import kotlin.random.Random

private const val PAGE = 60

/** The server sends this many changes at once, and fewer only when there are no more. */
private const val BATCH = 200
private const val MIN_CHUNK = 256L * 1024

/** After this long, a page that can't be reached is left as a plain link. */
private const val GIVE_UP = 7 * 24 * 3600_000L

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
    val outbox = MutableStateFlow<List<Op>>(emptyList())
    val online = MutableStateFlow(false)

    /** Goes up with every new one. What the server doesn't repeat has to be loaded again then. */
    val connection = MutableStateFlow(0)

    /** All of the history is on this phone. */
    val complete = MutableStateFlow(false)

    /** Fraction done, by file id, for uploads and for files being fetched to open. */
    val progress = MutableStateFlow<Map<String, Float>>(emptyMap())

    /** Files the cloud has deleted to make space. Their notes are still here. */
    val removed = MutableStateFlow<Set<String>>(emptySet())

    /** The cloud has no space for a file, and the person should decide. */
    val full = MutableStateFlow(false)

    /** Something to tell that is too long for a toast. */
    val notice = MutableStateFlow("")
    val signedOut = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    private var cursor = 0L
    private var atStart = false

    private class Loaded(val messages: List<Message>, val outbox: List<Op>, val cursor: Long, val complete: Boolean, val removed: Set<String>)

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
            // Files waiting since version 0.1 have no key yet. It has to stay the same for an upload to continue.
            val outbox = db.outbox().map { op ->
                if (op.files.all { it.key.isNotEmpty() }) op else op.copy(files = op.files.map(FileInfo::withKey)).also(db::put)
            }
            Loaded(db.before(Long.MAX_VALUE, PAGE), outbox, db.meta("cursor") ?: 0, db.meta("complete") == 1L, db.removed())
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
        following ?: return
        following?.cancel()
        following = null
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
            val status = api.call<PushStatus>("GET", "/api/push")
            if (status.apps) Push.register(context, status.key)
        } catch (_: IOException) {
            asked = false
        } catch (_: ApiException) { // an older server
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

    /** Receives changes for as long as `more` wants them. */
    private suspend fun listen(more: (Batch) -> Boolean) {
        var first = true
        /** Stored before it is shown, in one transaction with the cursor. */
        fun got(batch: Batch): Boolean {
            val new = first
            first = false
            val messages = open(batch.messages.orEmpty())
            if (!batch.reset && messages.isNotEmpty()) db.save(messages, "cursor" to batch.cursor)
            scope.launch {
                // A new connection doesn't say that there are none.
                if (batch.lists != null || !online.value) Lists.all = batch.lists.orEmpty()
                receive(batch, messages)
                Live.heard(batch)
                Lists.check()
                batch.polls?.let(Polls::heard)
                if (new) connection.value++
            }
            return more(batch)
        }
        if (api.session.cloud) return overSocket(::got)
        val request = Request.Builder().url(api.url("/api/events?since=$cursor")).build()
        api.streaming.newCall(request).run { response ->
            val source = response.checked().body.source()
            while (true) {
                val line = source.readUtf8Line() ?: break
                if (!line.startsWith("data: ")) continue
                if (!got(json.decodeFromString<Batch>(line.substring(6)))) break
            }
        }
    }

    /** In the cloud nothing runs between two changes, and only a WebSocket can stay open meanwhile. */
    private suspend fun overSocket(got: (Batch) -> Boolean) {
        val texts = Channel<String>(Channel.UNLIMITED)
        val opened = AtomicBoolean()
        val ws = api.sockets.newWebSocket(
            // It says if the plan is a different one by now.
            Request.Builder().url(api.url("/api/events?since=$cursor&plan=${me.value?.plan}")).build(),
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
        try {
            for (text in texts) {
                val m = json.decodeFromString<Batch>(text)
                if (m.messages != null) {
                    if (!withContext(Dispatchers.IO) { got(m) }) return
                } else if (m.lists != null) {
                    Lists.all = m.lists
                    Lists.check()
                } else if (m.polls != null) Polls.heard(m.polls)
                else Live.heard(m)
                if (m.more) ws.send("more")
                m.limit?.let(::warn)
                m.removed?.let(::markRemoved)
                m.plan?.let { plan ->
                    me.value = me.value?.copy(plan = plan)
                    api.session = api.session.copy(me = me.value)
                }
                if (m.removed != null || m.plan != null) retryBig()
            }
        } catch (e: IOException) {
            // It doesn't say why the connection was refused, but any other request does.
            if (!opened.get()) api.call<Unit>("GET", "/api/me")
            throw e
        } finally {
            ws.close(1000, null)
        }
    }

    private var socket: WebSocket? = null

    /** About a live location, for whoever shares or watches it. If it gets lost, the next one follows soon. */
    fun signal(what: String, id: String, vararg content: Pair<String, Any?>) {
        if (!signedIn) return
        if (api.session.cloud) {
            socket?.send("${obj(what to obj("id" to id, *content))}")
            return
        }
        scope.launch {
            try {
                api.call<Unit>("POST", "/api/messages/$id/$what", obj(*content))
            } catch (_: IOException) {
            } catch (_: ApiException) {
            }
        }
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
            listen { if (api.session.cloud) it.more else it.messages.orEmpty().size == BATCH }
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
            cursor = 0
            arrived.clear()
            this.messages.value = emptyList()
            complete.value = false
            atStart = false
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

    private val arrived = ArrayList<Message>()
    private val sent = LinkedHashMap<Long, Op>()
    private var showing: Job? = null
    private val moving get() = outbox.value.any { it.moved }

    /**
     * While the notes of a phone move to its new account, the screen changes only once a second. Every change takes
     * longer the more notes there are, so with 100,000 of them it would take hours to do it for each one.
     */
    private fun showSoon() {
        if (showing == null) showing = scope.launch {
            delay(1000)
            showNow()
        }
    }

    private fun showNow() {
        val (messages, ops) = arrived.toList() to sent.values.toList()
        forgetShowing()
        display(messages)
        if (ops.isNotEmpty()) dequeue(ops, keepFiles = local)
    }

    private fun forgetShowing() {
        showing?.cancel()
        showing = null
        arrived.clear()
        sent.clear()
    }

    private fun done(op: Op) {
        if (!moving) return dequeue(listOf(op), keepFiles = local)
        sent[op.n] = op
        showSoon()
    }

    private fun show(incoming: List<Message>) {
        if (!moving) return display(incoming)
        arrived += incoming
        showSoon()
    }

    private fun display(incoming: List<Message>) {
        if (incoming.isEmpty()) return
        val oldest = if (atStart) Long.MIN_VALUE else messages.value.firstOrNull()?.created_at ?: Long.MIN_VALUE
        messages.value = merge(messages.value, incoming, oldest)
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
        // The server ignores it if the note has changed in the meantime. The result arrives through the stream.
        api.call<WireMessage>("PATCH", "/api/messages/${m.id}", obj("data" to notes.seal(m.id, Content(m.body, m.files, m.preview, m.remind_at)), "seq" to m.seq, "push_at" to pushAt(future(m.remind_at))))
    }

    /** A sound that was sent without a waveform, by an older version, gets one for all devices from the first one that plays it. */
    fun addWaveform(id: String, f: FileInfo) {
        if (f.waveform != null || f.size > 50_000_000 || !tried.add(f.id to 0)) return
        val session = api.session
        scope.launch {
            val copy = File(context.cacheDir, "sound ${f.id}")
            try {
                val found = withContext(Dispatchers.IO) {
                    stream(f).use { from -> copy.outputStream().use(from::copyTo) }
                    measured(f, copy)
                }
                val m = withContext(disk) { db.get(id) } ?: return@launch
                if (found.waveform == null || m.deleted || api.session.key != session.key) return@launch
                improve(m.copy(files = m.files.map { if (it.id == f.id) found else it }), if (local) null else session.notes)
            } catch (_: IOException) {
            } catch (_: ApiException) {
            } finally {
                copy.delete()
            }
        }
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
            while (!complete.value) {
                val page = api.call<Page>("GET", "/api/messages?before=$before")
                before = page.messages.lastOrNull()?.created_at ?: before
                withContext(disk) { db.save(open(page.messages), "oldest" to before, "complete" to if (page.more) 0 else 1) }
                atStart = false // more to scroll to
                complete.value = !page.more
                ring()
            }
            addOldPreviews()
        } catch (_: IOException) {
        } catch (e: ApiException) {
            expired(e)
        } // the next connection continues from `oldest`
    }

    private val older = Mutex()

    /** Everything back to [until] and a page of what is before it. False when there is nothing older on this device. */
    suspend fun loadOlder(until: Long = Long.MAX_VALUE): Boolean = older.withLock {
        val oldest = messages.value.firstOrNull()
        if (oldest == null || atStart) return false
        val from = min(until, oldest.created_at)
        val before = withContext(disk) { db.before(from, PAGE) }
        val page = before + if (from < oldest.created_at) withContext(disk) { db.between(from, oldest.created_at) } else emptyList()
        if (messages.value.firstOrNull() !== oldest) return true
        messages.value = page + messages.value
        if (before.size < PAGE) atStart = true
        page.isNotEmpty()
    }

    /** With [snippets] only those, and all of them without a [q]. */
    suspend fun search(q: String, snippets: Boolean = false): List<Message> {
        val mine = outbox.value
        return withContext(Dispatchers.IO) { db.search(q, snippets, mine) }
    }

    /** Null when the note isn't on this phone yet. */
    suspend fun file(message: String, id: String): FileInfo? = withContext(Dispatchers.IO) { db.get(message)?.files?.find { it.id == id } }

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
        forgetShowing()
        sending.values.forEach { it.cancel() }
        me.value = null
        messages.value = emptyList()
        outbox.value = emptyList()
        progress.value = emptyMap()
        removed.value = emptySet()
        full.value = false
        notice.value = ""
        cursor = 0
        complete.value = false
        atStart = false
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
    }

    /* ---------- Sending ---------- */

    /** Files wait here until they are on the server. */
    fun original(id: String) = File(context.filesDir, "outbox/$id").apply { parentFile?.mkdirs() }
    fun thumbnail(id: String) = File(context.filesDir, "outbox/$id.thumb")

    /** Files left behind when Android ended the app while they were being added. */
    fun tidy(keep: List<String>) {
        // ponytail: without a server, leftovers stay until there is one. The folder also has the only copies then.
        if (me.value == null || local) return
        val known = keep.toSet() + outbox.value.flatMap { op -> op.files.map { it.id } }
        val yesterday = System.currentTimeMillis() - 24 * 3600_000
        scope.launch(disk) {
            File(context.filesDir, "outbox").listFiles()?.forEach {
                if (it.name.removeSuffix(".thumb") !in known && it.lastModified() < yesterday) it.delete()
            }
        }
    }

    private var last = 0L
    private val running = HashSet<Lane>()
    private val sending = HashMap<String, Job>()

    private fun enqueue(kind: Kind, id: String, body: String, files: List<FileInfo>, lane: Lane, remindAt: Long? = null, quiet: Boolean = false, base: String? = null) {
        val now = System.currentTimeMillis()
        last = maxOf(last + 1, now * 1000)
        val op = Op(last, kind, id, body, files, remindAt, lane, now, quiet = quiet, base = base)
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
                thumbnail(f.id).delete()
            }
        }
    }

    /** Returns the id of the new note. */
    fun send(body: String, files: List<FileInfo> = emptyList(), id: String = UUID.randomUUID().toString()): String {
        if (body.isNotEmpty() || files.isNotEmpty()) enqueue(Kind.Create, id, body, files, if (files.isEmpty()) Lane.Text else Lane.Upload)
        return id
    }

    fun edit(id: String, body: String) {
        // A change to a message that is still being sent has to wait for it, in the same lane.
        enqueue(Kind.Edit, id, body, emptyList(), outbox.value.find { it.id == id }?.lane ?: Lane.Text)
    }

    /** A change of a checklist or a snippet from [base]. It isn't marked as edited, because every tick is one. */
    fun editList(id: String, base: String, body: String) {
        val ops = outbox.value.filter { it.id == id }
        // Two that are waiting become one. Not when the first one is on its way, because the server may have it already.
        val joined = ops.lastOrNull()?.takeIf { it.base != null && it.body == base && (ops.size > 1 || id !in sending) }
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

    /** What is written while the notes of a phone move to an account goes before them, because they can take weeks in the cloud. */
    private fun next(lane: Lane): Op? {
        val all = outbox.value
        val stuck = all.filter { it.error != null }.mapTo(HashSet()) { it.id }
        fun ready(op: Op) = op.lane == lane && op.n !in sent && op.id !in stuck
        val written = if (moving) all.subList(all.indexOfLast { it.moved } + 1, all.size) else emptyList()
        return written.find { it.kind == Kind.Create && ready(it) } ?: all.find(::ready)
    }

    private fun pump(lane: Lane) {
        if (!(signedIn || local) || !running.add(lane)) return
        scope.launch {
            try {
                var attempt = 0
                while (me.value != null) {
                    val op = next(lane) ?: return@launch
                    var failure: Exception? = null
                    val job = launch {
                        try {
                            deliver(op)
                        } catch (e: IOException) {
                            failure = e
                        } catch (e: ApiException) {
                            failure = e
                        }
                    }
                    sending[op.id] = job
                    job.join()
                    sending.remove(op.id)
                    val e = failure
                    when {
                        job.isCancelled -> {} // deleted while sending
                        e == null -> {
                            done(op)
                            attempt = 0
                        }
                        e is ApiException && expired(e) -> return@launch
                        // Anything but a clear refusal by the server is worth repeating. Repeats are harmless.
                        e !is ApiException || e.status !in listOf(400, 403, 404, 410, 413, 507) -> {
                            val rest = (e as? ApiException)?.rest
                            resting.update { if (rest == null) it - lane else it + (lane to System.currentTimeMillis() + rest) }
                            pause(rest ?: backoff(attempt++))
                        }
                        // Nobody loses what they have written for minutes. In a note that is gone there is nothing to try again though.
                        op.kind != Kind.Create && !(op.base != null && e.status != 404 && parseSnippet(op.body) != null) -> {
                            dequeue(listOf(op))
                            if (op.kind == Kind.Remind) say(context, "The reminder couldn't be saved")
                            if (op.base != null) notice.value = "The ${if (parseSnippet(op.body) == null) "checklist" else "snippet"} couldn't be saved. ${e.message}"
                        }
                        else -> {
                            val failed = op.copy(error = e.message, need = if (e.extra.full) e.extra.need else 0, big = e.extra.big)
                            if (e.extra.full && front.value) full.value = true
                            outbox.update { all -> all.map { if (it.n == op.n) failed else it } }
                            withContext(disk) { db.put(failed) }
                        }
                    }
                }
            } finally {
                running.remove(lane)
            }
        }
    }

    private suspend fun deliver(op: Op) {
        if (local) return settle(op)
        val path = "/api/messages/${op.id}"
        if (op.kind == Kind.Delete) {
            val m = messages.value.find { it.id == op.id } ?: withContext(disk) { db.get(op.id) }
            api.call<Unit>("DELETE", if (future(m?.remind_at) != null) "$path?wake=1" else path)
            // The tombstone arrives through the stream. Hide the message now, so it can't flash up in between.
            messages.update { all -> all.filter { it.id != op.id } }
            return
        }
        if (op.kind != Kind.Create) {
            change(op)
            return Lists.check(op.id)
        }
        for (f in op.files) upload(f)
        // The file is up. Notes written before it go first, so they stay above it, unless they are stuck.
        if (op.lane == Lane.Upload && !op.moved) {
            withTimeoutOrNull(10_000) { outbox.first { all -> all.none { it.lane == Lane.Text && it.n < op.n && it.error == null } } }
        }
        val notes = api.session.notes
        val data = notes.seal(op.id, Content(op.body, op.files, preview(op.body, op.files)))
        keep(api.call<WireMessage>("PUT", path, obj("data" to data, "files" to op.files.map { it.id }, "created_at" to op.created_at.takeIf { op.moved })).open(notes))
    }

    /** Without a server this phone has the only copy, so a change is done once it is stored here. Repeating it is harmless. */
    private suspend fun settle(op: Op) {
        val old = withContext(disk) { db.get(op.id) }
        if (op.kind == Kind.Delete) {
            withContext(disk) {
                db.remove(op.id)
                for (f in old?.files.orEmpty()) {
                    original(f.id).delete()
                    thumbnail(f.id).delete()
                }
            }
            messages.update { all -> all.filter { it.id != op.id } }
            return
        }
        if ((op.kind == Kind.Create) == (old != null)) return // done already, or deleted
        val m = when (op.kind) {
            Kind.Create -> {
                if (op.files.any { !original(it.id).exists() }) throw ApiException(410, "This file is no longer on the phone. Please add it again.")
                // Two notes never have the same time, otherwise loadOlder() could skip one of them.
                val time = if (op.moved) op.created_at else maxOf(op.created_at, (messages.value.lastOrNull()?.created_at ?: 0) + 1)
                Message(op.id, op.body, time, seq = 1, files = op.files, preview = preview(op.body, op.files))
            }
            Kind.Edit -> {
                val body = written(old!!.body, op)
                old.copy(body = body, edited_at = if (op.quiet) old.edited_at else op.created_at, preview = if (body == old.body) old.preview else preview(body, old.files), seq = old.seq + 1)
            }
            else -> old!!.copy(remind_at = op.remind_at, seq = old.seq + 1)
        }
        keep(m)
        addPreviews(listOf(m))
    }

    /**
     * This phone got a server. All its notes go back to the outbox, which sends them. If the app is closed before the
     * sign-in is complete, it starts without a server again and [settle] puts them back.
     */
    private suspend fun moveToOutbox() {
        showNow()
        outbox.first { all -> all.none { it.error == null } } // what was just written is still being stored
        val now = System.currentTimeMillis()
        outbox.value = withContext(disk) {
            db.toOutbox(now)
            db.outbox()
        }
        last = maxOf(last, outbox.value.maxOfOrNull { it.n } ?: 0)
        messages.value = emptyList()
        cursor = 0
        complete.value = false
        atStart = false
        checkedOld = false
        tried.clear() // the versions are counted by the server from now on
    }

    private fun preview(body: String, files: List<FileInfo>) = if (files.isEmpty() && onlyLink(body) != null) Preview() else null
    private fun future(at: Long?) = at?.takeIf { it > System.currentTimeMillis() }

    /** The time for the server, if some browser of this account needs it. */
    private suspend fun pushAt(at: Long?): Long? = try {
        at?.takeIf { api.call<PushStatus>("GET", "/api/push").on }
    } catch (e: ApiException) {
        if (e.status == 404) null else throw e // an older server
    }

    /** Shown before the operation leaves the outbox, so the bubble never disappears for a frame. */
    private suspend fun keep(saved: Message) {
        show(listOf(saved))
        withContext(disk) { db.save(listOf(saved)) }
    }

    /** Everything in a note is encrypted together, so the parts that stay the same have to be sent again. */
    suspend fun change(op: Op): Message {
        val notes = api.session.notes
        val edited = op.kind == Kind.Edit
        var m = saved(op.id) ?: throw ApiException(404, "This note no longer exists.")
        while (!m.deleted) {
            if (op.quiet && written(m.body, op) == m.body) break // somebody has written something in the meantime
            if (!edited && m.body == UNREADABLE) throw ApiException(400, UNREADABLE) // would replace what is there
            if (m.files.any { it.key.isEmpty() }) throw IOException("the server is still encrypting this note from version 0.1")
            val body = written(m.body, op)
            val content = if (edited) Content(body, m.files, preview(body, m.files), m.remind_at) else Content(m.body, m.files, m.preview, op.remind_at)
            val data = notes.seal(op.id, content)
            // A new reminder is sent even if it's due already, because this phone may have been offline until now.
            val pushAt = pushAt(if (edited) future(m.remind_at) else op.remind_at)
            // Phones that are closed set their own alarm, so they have to know about the change now.
            val wake = !edited || future(m.remind_at) != null
            val fields = arrayOf("data" to data, "seq" to m.seq, "edited" to (edited && !op.quiet), "push_at" to pushAt, "wake" to wake)
            val copy = Lists.copy(m, content.body)
            val now = api.call<WireMessage>("PATCH", "/api/messages/${op.id}", if (copy == null) obj(*fields) else obj(*fields, "copy" to copy))
            now.linked?.let(Lists::changed)
            m = now.open(notes)
            keep(m)
            if (now.data == data) break
            // Another device has changed the note in the meantime. Again, with what it says now.
        }
        // The public link to a live location ends with it. There may be none, or the server is older than such links.
        if (op.quiet && parsePlace(op.body)?.live != null) try {
            api.call<Unit>("DELETE", "/api/messages/${op.id}/share")
        } catch (e: ApiException) {
            if (e.status != 404 && e.status != 405) throw e
        }
        return m
    }

    private var chunk = 8L * 1024 * 1024

    /** Uploads what the server doesn't have yet. Calling it again after any failure resumes. */
    private suspend fun upload(f: FileInfo) {
        val file = original(f.id)
        if (!file.exists()) throw ApiException(410, "This file is no longer on the phone. Please add it again.")
        val size = sealedSize(f.size)
        var received = api.call<Received>("POST", "/api/files", obj("id" to f.id, "size" to size)).received
        while (received < size) {
            // The same bytes come out every time, so it can start again at the beginning of a frame.
            val first = received / SEALED_FRAME
            val start = first * SEALED_FRAME
            val part = Part(f, file, first, min(chunk / SEALED_FRAME * SEALED_FRAME, size - start)) { sent -> report(f.id, (start + sent).toFloat() / size) }
            try {
                received = json.decodeFromString<Received>(api.send("PATCH", "/api/files/${f.id}?offset=$start", part)).received
            } catch (e: ApiException) {
                // A proxy in front of the server allows only smaller requests.
                if (e.status == 413 && chunk > MIN_CHUNK) chunk /= 2 else throw e
            }
        }
        val thumb = thumbnail(f.id)
        if (thumb.exists()) api.send("PUT", "/api/files/${f.id}/thumb", sealFrame(f.key, 1, 0, thumb.readBytes()).toRequestBody(BINARY))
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

private val BINARY = "application/octet-stream".toMediaType()

/** [length] encrypted bytes, beginning with the frame [first]. */
private class Part(val info: FileInfo, val file: File, val first: Long, val length: Long, val progress: (Long) -> Unit) : RequestBody() {
    override fun contentType() = BINARY
    override fun contentLength() = length
    override fun writeTo(sink: BufferedSink) {
        file.source().buffer().use { source ->
            source.skip(first * FRAME)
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
