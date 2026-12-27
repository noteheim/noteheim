package com.noteheim.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.noteheim.app.ui.say
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import okhttp3.Request
import okio.HashingSource
import okio.buffer
import okio.sink
import java.io.File
import java.io.IOException
import java.io.InputStream

/** Longer transcripts show only their beginning. */
const val FOLD = 280

/** Null if all of it is shown. */
fun folded(body: String): String? = if (body.length > FOLD * 1.5) body.take(FOLD).replace(Regex("""\s+\S*$"""), "") + "…" else null

/**
 * Turns memos into text on this phone, like web/src/lib/speech.svelte.ts, with the same table of downloads and the same
 * script. It runs in a WebView that nobody sees and that has no network. State changes on the main thread only.
 */
@SuppressLint("StaticFieldLeak") // the application context lives as long as the process
object Speech {
    @Serializable
    data class Source(val path: String, val size: Long, val sha256: String, val languages: Map<String, String> = emptyMap())

    @Serializable
    class Table(val from: String, val engine: Map<String, Source>, val models: List<Source>)

    class Language(val code: String, val name: String, val model: Source)

    @Serializable
    data class Job(
        /** The note that gets the text. */
        val id: String,
        val file: FileInfo,
        /** Somebody waits for it. */
        val asked: Boolean,
        val tries: Int = 0,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences

    private val table by lazy { json.decodeFromString<Table>(context.assets.open("speech.json").reader().use { it.readText() }) }
    val languages by lazy { table.models.flatMap { m -> m.languages.map { (code, name) -> Language(code, name, m) } }.sortedBy { it.name } }
    private fun model(code: String) = languages.first { it.code == code }.model

    /** Transcripts are on when there are any. */
    var langs by mutableStateOf<List<String>>(emptyList())
        private set

    /** How much of a download is done. */
    var part by mutableStateOf<Float?>(null)
        private set

    /** How much of a memo is done, by note. */
    val working = mutableStateMapOf<String, Float>()

    /** Written down, because Android may end the app before the text is ready. */
    private var jobs = emptyList<Job>()

    fun load(app: Context) {
        context = app
        prefs = app.getSharedPreferences("speech", Context.MODE_PRIVATE)
        langs = prefs.getString("langs", null)?.let { json.decodeFromString<List<String>>(it) }.orEmpty().filter { l -> languages.any { it.code == l } }
        jobs = prefs.getString("jobs", null)?.let { json.decodeFromString<List<Job>>(it) }.orEmpty()
    }

    /* ---------- Downloads ---------- */

    private val dir get() = File(context.filesDir, "speech")
    private fun engine(relaxed: Boolean) = table.engine.run { mapOf("wasm" to getValue(if (relaxed) "relaxed" else "wasm"), "lid" to getValue("lid"), "vad" to getValue("vad"), "para" to getValue("para")) }

    private suspend fun download(s: Source, got: (Long) -> Unit = {}) {
        val part = File(dir, "part")
        try {
            dir.mkdirs()
            if (dir.usableSpace < s.size) throw ApiException(0, "There isn't enough space for it.")
            Repo.api.http.newCall(Request.Builder().url(table.from + s.path).build()).run { r ->
                val from = HashingSource.sha256(r.checked().body.source())
                var done = 0L
                part.sink().buffer().use { to ->
                    while (done <= s.size) {
                        val n = from.read(to.buffer, 64 * 1024)
                        if (n < 0) break
                        to.emitCompleteSegments()
                        done += n
                        got(n)
                    }
                }
                if (done != s.size || from.hash.hex() != s.sha256) throw ApiException(0, "The download was damaged and has been thrown away. Please try again.")
                if (!part.renameTo(File(dir, s.sha256))) throw IOException("It can't be saved")
            }
        } catch (e: IOException) {
            throw ApiException(0, "The download has failed. Please try again.")
        } finally {
            part.delete()
        }
    }

    /** Its name. After an update of the app or the WebView it can be another file than the one that is here. */
    private suspend fun get(s: Source): String {
        if (!File(dir, s.sha256).exists()) download(s)
        return s.sha256
    }

    /** What a language would download. */
    fun sizeOf(code: String): Long {
        val model = model(code)
        val some = if (langs.isEmpty()) engine(false).values.toList() else emptyList()
        return (some + listOfNotNull(model.takeUnless { m -> langs.any { model(it) == m } })).sumOf { it.size }
    }

    /** Goes on when the screen it was started from is closed. */
    suspend fun add(code: String) = scope.async {
        if (part != null) return@async
        part = 0f
        try {
            val e = Engine(context)
            val relaxed = try {
                e.hear().relaxed
            } finally {
                e.stop()
            }
            val missing = (engine(relaxed).values + model(code)).filterNot { File(dir, it.sha256).exists() }
            val total = missing.sumOf { it.size }.toFloat()
            var done = 0L
            for (s in missing) download(s) {
                done += it
                val now = done / total
                scope.launch { if (part != null) part = now }
            }
            choose(langs + code)
        } catch (e: Exception) {
            throw e as? ApiException ?: e as? CancellationException ?: ApiException(0, "This phone can't do it. An update of Android System WebView may help.").also { Log.w("Speech", e) }
        } finally {
            part = null
        }
    }.await()

    fun remove(code: String) {
        choose(langs - code)
        val keep = if (langs.isEmpty()) emptyList() else (table.engine.values + langs.map(::model)).map { it.sha256 }
        dir.listFiles()?.forEach { if (it.name !in keep) it.delete() }
    }

    private fun choose(now: List<String>) {
        langs = now
        prefs.edit().putString("langs", json.encodeToString(now)).apply()
    }

    /* ---------- Transcripts ---------- */

    @Serializable
    private class Said(val type: String, val message: String = "", val relaxed: Boolean = false, val lang: String = "", val text: String = "", val part: Float = 0f)

    private const val HOME = "https://speech.invalid/"

    /** What web/public/speech.js says and hears, one question at a time. Everything the page asks for is answered here. */
    @SuppressLint("SetJavaScriptEnabled")
    private class Engine(private val context: Context, private val memo: FileInfo? = null) {
        private val said = Channel<Said>(Channel.UNLIMITED)
        private val web = WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.blockNetworkLoads = true
            addJavascriptInterface(object {
                @JavascriptInterface
                fun said(text: String) {
                    said.trySend(json.decodeFromString(text))
                }
            }, "app")
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                    val data = runCatching { open(request.url.toString().removePrefix(HOME)) }.getOrNull()
                        ?: return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), "".byteInputStream())
                    return WebResourceResponse(
                        if (request.isForMainFrame) "text/html" else "text/javascript", "utf-8", 200, "OK",
                        mapOf("Content-Security-Policy" to "default-src 'none'; script-src 'self' 'unsafe-inline' 'wasm-unsafe-eval'; worker-src 'self'; connect-src 'self'"), data,
                    )
                }

                /** Without this, a memo that is too much for the memory would end the app. */
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    said.close(IOException("The WebView has ended"))
                    return true
                }
            }
            loadUrl(HOME)
        }
        private val downloaded = Regex("[0-9a-f]{64}")

        private fun open(path: String): InputStream? = when {
            path.isEmpty() -> context.assets.open("speech.html")
            path == "speech.js" -> context.assets.open(path)
            path == "memo" && memo != null -> stream(memo)
            downloaded.matches(path) -> File(context.filesDir, "speech/$path").inputStream()
            else -> null
        }

        suspend fun hear(progress: (Float) -> Unit = {}): Said {
            while (true) {
                val s = said.receive()
                if (s.type == "error") throw IOException(s.message)
                if (s.type == "progress") progress(s.part) else return s
            }
        }

        suspend fun ask(type: String, files: Map<String, String> = emptyMap(), vararg more: Pair<String, Any?>, progress: (Float) -> Unit = {}): Said {
            web.evaluateJavascript("ask(${obj("type" to type, *more)}, ${obj(*files.toList().toTypedArray())})", null)
            return hear(progress)
        }

        /** Also because it needs a few hundred MB. */
        fun stop() = web.destroy()
    }

    /** "" when nobody speaks. */
    private suspend fun transcribe(job: Job): String {
        val e = Engine(context, job.file)
        try {
            e.ask("init", engine(e.hear().relaxed).mapValues { get(it.value) })
            val lang = e.ask("listen", mapOf("pcm" to "memo"), "langs" to langs).lang
            if (lang.isEmpty()) return ""
            return e.ask("read", mapOf("model" to get(model(lang))), "lang" to lang) { if (job.id in working) working[job.id] = it }.text
        } finally {
            e.stop()
        }
    }

    @SuppressLint("ApplySharedPref") // it has to be there if the app ends right now
    private fun keep(now: List<Job>) {
        jobs = now
        prefs.edit().putString("jobs", json.encodeToString(now)).commit()
    }

    private fun drop(id: String) {
        keep(jobs.filter { it.id != id })
        working.remove(id)
    }

    private suspend fun blank(id: String) = Repo.find(id)?.body?.isEmpty() == true

    private var running = false
    private var current: Pair<Job, Deferred<String>>? = null

    /** One after another. Also when the app opens. */
    fun transcribeAll() {
        if (running || jobs.isEmpty() || langs.isEmpty()) return
        running = true
        for (j in jobs) working.putIfAbsent(j.id, 0f)
        scope.launch {
            while (true) {
                val job = jobs.firstOrNull() ?: break
                // If it's too much for this phone, it would end the app again and again.
                if (job.tries < 2 && blank(job.id)) {
                    keep(jobs.map { if (it.id == job.id) it.copy(tries = it.tries + 1) else it })
                    val text = scope.async { transcribe(job) }
                    current = job to text
                    try {
                        val t = text.await()
                        if (t.isNotEmpty()) {
                            if (blank(job.id)) Repo.amend(job.id, t)
                        } else if (job.asked) say(context, "Nobody seems to speak in it")
                    } catch (_: CancellationException) { // stopped
                    } catch (e: Exception) {
                        Log.w("Speech", e)
                        say(context, if (job.asked) "It couldn't be turned into text" else "The memo couldn't be turned into text")
                    }
                    current = null
                }
                drop(job.id)
            }
            running = false
        }
    }

    fun start(id: String, file: FileInfo, asked: Boolean = true) {
        keep(jobs.filter { it.id != id } + Job(id, file, asked))
        working[id] = 0f
        transcribeAll()
    }

    fun stop(id: String) {
        drop(id)
        current?.takeIf { it.first.id == id }?.second?.cancel()
    }

    /** A memo that was just recorded here. */
    fun wrote(id: String, files: List<FileInfo>) {
        val memo = files.find { it.waveform != null }
        if (memo != null && langs.isNotEmpty()) start(id, memo, asked = false)
    }

    /** The app left the screen. If Android ends it now, that says nothing about the memo, whose turn comes again later. */
    fun rest() {
        val job = current?.first ?: return
        keep(jobs.map { if (it.id == job.id) it.copy(tries = job.tries) else it })
    }

    /** Signing out. The languages stay. */
    fun forget() {
        keep(emptyList())
        working.clear()
        current?.second?.cancel()
    }
}
