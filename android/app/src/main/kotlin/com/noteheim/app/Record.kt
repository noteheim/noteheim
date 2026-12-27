package com.noteheim.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.log10
import kotlin.math.roundToInt

const val BARS = 48

/** So many bars that they fit into the note, each as loud as the loudest moment in it. The same as in web/src/lib/record.svelte.ts. */
fun shrink(levels: List<Float>): List<Float> {
    val top = maxOf(levels.maxOrNull() ?: 0f, .1f)
    return List(BARS) { i ->
        val from = i * levels.size / BARS
        (levels.subList(from, minOf(levels.size, maxOf(from + 1, (i + 1) * levels.size / BARS))).maxOrNull() ?: 0f) / top
    }
}

fun pack(levels: List<Float>): String =
    Base64.encodeToString(ByteArray(BARS).also { b -> shrink(levels).forEachIndexed { i, l -> b[i] = (l * 255).roundToInt().toByte() } }, Base64.NO_WRAP)

/** Files that aren't memos, and memos edited in an app from before them, have a flat line. */
fun unpack(waveform: String?): List<Float> =
    runCatching { Base64.decode(waveform.orEmpty(), Base64.DEFAULT).take(BARS).map { (it.toInt() and 255) / 255f } }.getOrNull()?.ifEmpty { null } ?: List(BARS) { 0f }

/** A memo that is being recorded. [interrupted] is called when something else needs the sound, like a phone call. */
class Recording(context: Context, private val interrupted: () -> Unit) {
    var seconds by mutableDoubleStateOf(0.0)
        private set
    val levels = mutableStateListOf<Float>()
    var paused by mutableStateOf(false)
        private set

    private val id = UUID.randomUUID().toString()
    private val file = Repo.original(id)
    private var open = true
    private var last = SystemClock.elapsedRealtime()
    private val audio = context.getSystemService(AudioManager::class.java)
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setOnAudioFocusChangeListener { if (it < 0) interrupted() }.build()

    @Suppress("DEPRECATION")
    private val recorder = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()

    init {
        try {
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setAudioChannels(1)
            recorder.setAudioSamplingRate(44_100)
            recorder.setAudioEncodingBitRate(64_000)
            recorder.setOutputFile(file)
            recorder.setOnErrorListener { _, _, _ -> interrupted() }
            recorder.prepare()
            audio.requestAudioFocus(focus) // also silences whatever is playing
            recorder.start()
        } catch (e: Exception) {
            cancel()
            throw e
        }
    }

    /** Twenty times a second. */
    fun tick() {
        if (!open) return // the screen notices a bit later that it's over
        val now = SystemClock.elapsedRealtime()
        if (!paused) {
            seconds += (now - last) / 1000.0
            // In decibels, because that is how ears work. Under -50 it's silence.
            val loud = recorder.maxAmplitude / 32768f
            levels += (1 + 20 * log10(maxOf(loud, 1e-9f)) / 50).coerceIn(0f, 1f)
        }
        last = now
    }

    fun pause(on: Boolean) {
        if (on == paused) return
        if (on) recorder.pause() else recorder.resume()
        paused = on
    }

    private fun close() {
        open = false
        recorder.release()
        audio.abandonAudioFocusRequest(focus)
    }

    fun cancel() {
        close()
        file.delete()
    }

    /** The finished memo, ready for sending. Null if there is nothing in it. */
    fun stop(): FileInfo? {
        val complete = runCatching { recorder.stop() }.isSuccess
        close()
        if (!complete) return null.also { file.delete() }
        val time = SimpleDateFormat("yyyy-MM-dd HH.mm", Locale.ROOT).format(Date())
        return FileInfo(id, "Voice memo $time.m4a", "audio/mp4", file.length(), duration = seconds, waveform = pack(levels), key = newKey())
    }
}
