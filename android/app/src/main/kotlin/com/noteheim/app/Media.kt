package com.noteheim.app

import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import android.util.LruCache
import android.webkit.MimeTypeMap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.FileProvider
import androidx.core.graphics.scale
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.noteheim.app.ui.say
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.Request
import java.io.InputStream
import okio.buffer
import okio.sink
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.DecimalFormat
import java.util.Locale
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt

private const val THUMB = 960

private const val PHOTO = 2560

/** The server takes 512 KB, with a little for the encryption. */
private const val THUMB_LIMIT = 500_000L

/** Everything can open these, so nothing is gained when the compressed one isn't smaller. */
private val COMMON = setOf("image/png", "image/jpeg", "image/webp")

/** A file that waits in the text field. */
@Serializable
data class Staged(
    val file: FileInfo,
    /** Of a photo or a GIF: the same as it was before it was compressed. It can be sent instead, as a plain file. */
    val source: FileInfo? = null,
    /** What the [source] was before the [edits]. */
    val original: FileInfo? = null,
    val edits: Edits? = null,
    /** It can be opened in the editor. */
    val photo: Boolean = false,
    /** The original is transparent. */
    val clear: Boolean = false,
    /** What a video can be compressed to. That happens after it was sent, because it takes a while. */
    val shapes: List<Shape> = emptyList(),
    /** What it is compressed to, by the pixels of the shorter side. 0: it stays as it is. */
    val quality: Int = 720,
) {
    /** Only a GIF has a [source] and moves, and that one is small already. */
    val video get() = source == null && file.isVideo && file.isVisual

    val ids get() = setOfNotNull(file.id, source?.id, original?.id)
}

/** Version 0.2 stored only the files. */
fun stagedFrom(stored: String): List<Staged> = runCatching { json.decodeFromString<List<Staged>>(stored) }
    .getOrElse { json.decodeFromString<List<FileInfo>>(stored).map(::Staged) }

/** Copies a picked, pasted or shared file into the outbox and prepares it. Null if it can't be read. */
suspend fun prepare(context: Context, uri: Uri): Staged? = withContext(Dispatchers.IO) {
    val resolver = context.contentResolver
    val id = UUID.randomUUID().toString()
    val original = Repo.original(id)
    try {
        resolver.openInputStream(uri)!!.use { from -> original.outputStream().use(from::copyTo) }
    } catch (_: Exception) {
        original.delete()
        return@withContext null
    }
    val shown = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
    val types = MimeTypeMap.getSingleton()
    val extension = shown?.substringAfterLast('.', "")?.lowercase().orEmpty()
    val mime = resolver.getType(uri)?.takeIf { it != "application/octet-stream" && '*' !in it }
        ?: types.getMimeTypeFromExtension(extension) ?: "application/octet-stream"
    val name = when {
        shown.isNullOrBlank() -> "file.${types.getExtensionFromMimeType(mime) ?: "bin"}"
        extension.isEmpty() -> types.getExtensionFromMimeType(mime)?.let { "$shown.$it" } ?: shown
        else -> shown
    }
    stage(FileInfo(id, name, mime, original.length(), key = newKey()))
}

/** Compresses photos, measures what can be shown or heard, and makes the thumbnails here, because the server can't see what is in a file. */
suspend fun stage(info: FileInfo): Staged = withContext(Dispatchers.IO) {
    val file = Repo.original(info.id)
    try {
        when {
            info.mime == "image/svg+xml" -> Staged(info)
            info.mime == "image/gif" -> gif(info, file)
            info.mime.startsWith("image/") -> picture(info, file)
            info.mime.startsWith("video/") -> video(info, file).let { Staged(it, shapes = if (it.isVisual) shapes(it.width!!, it.height!!, it.size, it.duration ?: 0.0) else emptyList()) }
            info.isAudio -> Staged(measured(info, file))
            else -> Staged(info)
        }
    } catch (_: Exception) {
        Staged(info) // this phone can't show it, but it is still saved, as a plain file
    } catch (_: OutOfMemoryError) {
        Staged(info)
    }
}

/** The photo with other [edits], or without any. The files of [old] that aren't needed anymore are the caller's to delete. */
suspend fun edited(old: Staged, sheet: Sheet, edits: Edits): Staged = withContext(Dispatchers.IO) {
    val original = old.original ?: old.source!!
    if (edits == Edits()) return@withContext stage(original)
    val mime = if (old.clear) "image/png" else "image/jpeg"
    val source = FileInfo(UUID.randomUUID().toString(), renamed(original.name, mime), mime, 0, key = newKey())
    val file = Repo.original(source.id)
    try {
        sheet.render(Repo.original(original.id), edits, old.clear, file)
    } catch (e: Throwable) {
        file.delete()
        throw e
    }
    // From here on it's like a photo that was added this way.
    stage(source.copy(size = file.length())).copy(original = original, edits = edits, clear = old.clear)
}

fun renamed(name: String, mime: String) = "${name.substringBeforeLast('.')}.${mime.substringAfter('/').replace("jpeg", "jpg")}"

class Decoded(val bitmap: Bitmap, val width: Int, val height: Int)

/** Turned like the camera was held, and at most [most] pixels on the longest side. With its full size, too. */
fun decode(file: File, most: Int = Int.MAX_VALUE): Decoded {
    var width = 0
    var height = 0
    val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, header, _ ->
        width = header.size.width
        height = header.size.height
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        val scale = minOf(1f, most.toFloat() / max(width, height))
        decoder.setTargetSize(max(1, (width * scale).roundToInt()), max(1, (height * scale).roundToInt()))
    }
    return Decoded(bitmap, width, height)
}

private fun Bitmap.within(most: Int): Bitmap {
    val s = minOf(1f, most.toFloat() / max(width, height))
    return if (s == 1f) this else scale(max(1, (width * s).roundToInt()), max(1, (height * s).roundToInt()))
}

private fun Bitmap.webp(to: File) {
    @Suppress("DEPRECATION")
    val format = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
    to.outputStream().use { compress(format, 80, it) }
}

private fun picture(source: FileInfo, file: File): Staged {
    // Animations keep moving, so they stay as they are.
    if (animated(file)) return Staged(still(source, file))
    val decoded = decode(file, PHOTO)
    val small = source.copy(id = UUID.randomUUID().toString(), name = renamed(source.name, "image/webp"), mime = "image/webp", key = newKey())
    val to = Repo.original(small.id)
    decoded.bitmap.webp(to)
    var info = small.copy(size = to.length(), width = decoded.bitmap.width, height = decoded.bitmap.height)
    if (info.size >= source.size && source.mime in COMMON) {
        to.delete()
        info = source.copy(width = decoded.width, height = decoded.height)
    }
    info = thumbnail(info, decoded.bitmap.within(THUMB))
    return Staged(info, source, photo = true, clear = transparent(info.thumbhash))
}

/** Only its size and blurred preview. It is shown from the file itself. */
private fun still(info: FileInfo, file: File) = decode(file, THUMB).run { thumbnail(info.copy(width = width, height = height), bitmap, false) }

private fun gif(source: FileInfo, file: File): Staged {
    val bytes = file.readBytes()
    val frames = gifFrames(bytes)
    if (frames.size == 1) return picture(source, file)
    val video = source.copy(id = UUID.randomUUID().toString(), name = renamed(source.name, "video/mp4"), mime = "video/mp4", key = newKey())
    val to = Repo.original(video.id)
    try {
        if (toVideo(bytes, frames, to) && to.length() < source.size) {
            val moving = video(video.copy(size = to.length()), to)
            if (moving.isVisual) return Staged(moving, source)
        }
    } catch (_: Exception) {
        // It stays a GIF.
    }
    to.delete()
    return Staged(still(source, file), source)
}

private fun video(info: FileInfo, file: File): FileInfo = MediaMetadataRetriever().run {
    try {
        setDataSource(file.path)
        val seconds = extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.div(1000.0)
        val silent = extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == null
        val frame = getFrameAtTime(100_000) ?: return info
        thumbnail(info.copy(width = frame.width, height = frame.height, duration = seconds, silent = true.takeIf { silent }), frame.within(THUMB))
    } finally {
        release()
    }
}

private fun thumbnail(info: FileInfo, bitmap: Bitmap, keep: Boolean = true): FileInfo {
    val tiny = bitmap.within(100)
    val pixels = IntArray(tiny.width * tiny.height).also { tiny.getPixels(it, 0, tiny.width, 0, 0, tiny.width, tiny.height) }
    val hash = Base64.encodeToString(ThumbHash.encode(tiny.width, tiny.height, pixels), Base64.NO_WRAP)
    val file = Repo.thumbnail(info.id)
    if (keep) {
        bitmap.webp(file)
        if (file.length() > if (info.isVideo) THUMB_LIMIT else minOf(info.size, THUMB_LIMIT)) file.delete()
    }
    return info.copy(thumbhash = hash, has_thumb = file.exists())
}

/** What the parts of a PNG or WebP are called, until [found] says that is enough. */
private fun part(file: File, found: (String) -> Boolean): String? = RandomAccessFile(file, "r").use { f ->
    val b = ByteArray(12)
    fun read(at: Long) = (at + 12 <= f.length()).also { if (it) f.apply { seek(at) }.readFully(b) }
    fun name(at: Int) = String(b, at, 4, Charsets.ISO_8859_1)
    if (!read(0)) return null
    val png = name(0) == "\u0089PNG"
    if (!png && !(name(0) == "RIFF" && name(8) == "WEBP")) return name(8).takeIf(found) // AVIF has its kind there
    var at = if (png) 8L else 12L
    while (read(at)) {
        name(if (png) 4 else 0).let { if (found(it)) return it }
        val size = ByteBuffer.wrap(b, if (png) 0 else 4, 4).order(if (png) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN).int.toUInt().toLong()
        at += if (png) size + 12 else size + 8 + size % 2
    }
    null
}

fun animated(file: File): Boolean {
    val moving = setOf("ANIM", "ANMF", "acTL", "avis")
    return part(file) { it in moving || it in setOf("VP8 ", "VP8L", "IDAT") } in moving
}

/** The PNG of a picture that has lost quality before would only be several times larger. */
fun isLossy(file: File) = part(file) { it == "VP8 " || it == "VP8L" } == "VP8 "

/** People can do little with a WebP outside of a browser, so [file] becomes what it was before, or what everything opens. Returns its new name and type. */
private fun forSaving(f: FileInfo, file: File): FileInfo {
    val clear = transparent(f.thumbhash)
    if (animated(file) || clear && isLossy(file)) return f
    val mime = if (clear) "image/png" else "image/jpeg"
    val bitmap = decode(file).bitmap
    file.outputStream().use { bitmap.compress(if (clear) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 92, it) }
    return f.copy(name = renamed(f.name, mime), mime = mime)
}

/** Whether something can be seen through the picture. The hash has a bit for it. */
fun transparent(hash: String?) = hash != null && runCatching { java.util.Base64.getDecoder().decode(hash)[2] < 0 }.getOrDefault(false)

/** Moves in the chat without a tap and without a sound, like a GIF. Not a big one, that could be expensive on mobile data. */
val FileInfo.movesAlone get() = isVideo && size <= 20_000_000

/** It's on this phone, or getting it costs nothing. */
fun free(context: Context, f: FileInfo) = here(f) != null || copyOf(context, f).length() == f.size || !context.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered

private val blurs = LruCache<String, ImageBitmap>(200)

/** The tiny blurred preview that fills the space until the picture arrives. A transparent one has none, it would stay visible behind it. */
fun blur(hash: String?): ImageBitmap? {
    if (hash == null || transparent(hash)) return null
    blurs[hash]?.let { return it }
    return runCatching {
        val i = ThumbHash.decode(Base64.decode(hash, Base64.DEFAULT))
        Bitmap.createBitmap(i.argb, i.width, i.height, Bitmap.Config.ARGB_8888).asImageBitmap()
    }.getOrNull()?.also { blurs.put(hash, it) }
}

/* Files that aren't on a server, or not yet, are read from this phone. */
private fun here(f: FileInfo) = Repo.original(f.id).takeIf { it.exists() }
fun fileSource(f: FileInfo): Any = here(f) ?: Repo.api.file(f)
fun thumbSource(f: FileInfo): Any = Repo.thumbnail(f.id).takeIf { it.exists() } ?: Repo.api.thumb(f)

/** All of a file, not on the main thread. It can move from here to the server at any time. */
fun stream(f: FileInfo): InputStream = here(f)?.let { runCatching { it.inputStream() }.getOrNull() }
    ?: Repo.api.http.newCall(Request.Builder().url(Repo.api.file(f)).build()).execute().checked().body.byteStream()

private suspend fun fetch(f: FileInfo, open: () -> OutputStream) {
    val file = here(f) ?: return download(f, open)
    withContext(Dispatchers.IO) { open().use { to -> file.inputStream().use { it.copyTo(to) } } }
}

private suspend fun download(f: FileInfo, open: () -> OutputStream) = try {
    Repo.report(f.id, 0f)
    Repo.api.http.newCall(Request.Builder().url(Repo.api.file(f)).build()).run { r ->
        val from = r.checked().body.source()
        open().sink().buffer().use { to ->
            var done = 0L
            while (true) {
                val n = from.read(to.buffer, 64 * 1024)
                if (n < 0) break
                to.emitCompleteSegments()
                done += n
                Repo.report(f.id, done.toFloat() / max(1, f.size))
            }
        }
    }
} finally {
    Repo.report(f.id, null)
}

/** A copy that stays when the file moves from here to the server. */
fun copyOf(context: Context, f: FileInfo) = File(context.cacheDir, "opened/${f.id}/${f.name.replace('/', '_')}")

suspend fun fetched(context: Context, f: FileInfo): File {
    val dir = File(context.cacheDir, "opened/${f.id}").apply { mkdirs() }
    val file = copyOf(context, f)
    if (file.length() != f.size) {
        val partial = File(dir, ".partial")
        try {
            fetch(f) { partial.outputStream() }
            if (!partial.renameTo(file)) throw IOException("rename failed")
        } finally {
            partial.delete()
        }
    }
    return file
}

/** Fetches the file if needed and opens it in another app. An APK goes to the system installer. False if nothing can open it. */
suspend fun openFile(context: Context, f: FileInfo) = view(context, fetched(context, f), f.mime)

/** False if nothing can open it. */
fun view(context: Context, file: File, mime: String): Boolean {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    return try {
        context.startActivity(view)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
}

/** Into the Downloads folder. Android's download manager can't decrypt, so this does the same: it goes on when the app is closed. */
class SaveWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        var f = json.decodeFromString<FileInfo>(inputData.getString("file")!!)
        val resolver = applicationContext.contentResolver
        val temporary = File(applicationContext.cacheDir, "saving-${f.id}")
        var uri: Uri? = null
        var complete = false
        try {
            if (f.isVisual && f.mime == "image/webp") {
                fetch(f) { temporary.outputStream() }
                f = withContext(Dispatchers.IO) {
                    runCatching { forSaving(f, temporary) }.getOrElse {
                        temporary.delete() // it may be half written, so the original is fetched once more
                        f
                    }
                }
            }
            val row = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, f.name.replace('/', '_'))
                put(MediaStore.Downloads.MIME_TYPE, f.mime)
                put(MediaStore.Downloads.IS_PENDING, 1) // hidden from other apps until it is complete
            }
            uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, row) ?: return Result.failure()
            val open = { resolver.openOutputStream(uri) ?: throw IOException("can't write") }
            if (temporary.exists()) withContext(Dispatchers.IO) { open().use { to -> temporary.inputStream().use { it.copyTo(to) } } } else fetch(f, open)
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            complete = true
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (e is IOException && runAttemptCount < 5) return Result.retry()
            withContext(Dispatchers.Main) { say(applicationContext, "${f.name} couldn't be saved") }
            return Result.failure()
        } finally {
            temporary.delete()
            if (!complete) uri?.let { resolver.delete(it, null, null) }
        }
        withContext(Dispatchers.Main) { say(applicationContext, "${f.name} is in Downloads") }
        return Result.success()
    }
}

fun saveFile(context: Context, f: FileInfo) {
    val network = if (here(f) == null) NetworkType.CONNECTED else NetworkType.NOT_REQUIRED
    val work = OneTimeWorkRequestBuilder<SaveWorker>().setInputData(workDataOf("file" to json.encodeToString(f)))
        .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build()).build()
    WorkManager.getInstance(context).enqueueUniqueWork("save ${f.id}", ExistingWorkPolicy.KEEP, work)
}

fun formatSize(bytes: Long): String {
    val units = listOf("B", "KB", "MB", "GB", "TB")
    var n = bytes.toDouble()
    var i = 0
    while (n >= 1024 && i < units.lastIndex) {
        n /= 1024
        i++
    }
    return if (n < 10 && i > 0) String.format(Locale.getDefault(), "%.1f %s", n, units[i]) else "${n.roundToInt()} ${units[i]}"
}

/** "1 GB", and not "1.0 GB" like a file that happens to be that big. */
fun formatSpace(bytes: Long) = "${DecimalFormat("0.#").format(bytes / 1024.0 / 1024 / 1024)} GB"

fun formatDuration(seconds: Double): String {
    val s = seconds.roundToInt()
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}
