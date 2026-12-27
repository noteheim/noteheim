package com.noteheim.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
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

/** Half the size of AAC for the same speech. Not every phone has to be able to write it. */
private val opus by lazy { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { it.isEncoder && MediaFormat.MIMETYPE_AUDIO_OPUS in it.supportedTypes } }

/** A memo that is being recorded. [interrupted] is called when something else needs the sound, like a phone call. */
class Recording(context: Context, private val interrupted: () -> Unit) {
    var seconds by mutableDoubleStateOf(0.0)
        private set
    /** The power of every moment, and of the loudest one. */
    val levels = mutableStateListOf<Double>()
    var top = 0.0
        private set
    /** Now, from 0 to 1. In decibels, because that is how ears work. */
    val loud get() = (1 + log10(maxOf(levels.lastOrNull() ?: 0.0, 1e-9)) / 5).coerceIn(0.0, 1.0).toFloat()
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
            recorder.setOutputFormat(if (opus) MediaRecorder.OutputFormat.OGG else MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(if (opus) MediaRecorder.AudioEncoder.OPUS else MediaRecorder.AudioEncoder.AAC)
            recorder.setAudioChannels(1)
            recorder.setAudioSamplingRate(if (opus) 48_000 else 44_100)
            recorder.setAudioEncodingBitRate(if (opus) 32_000 else 64_000)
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
            val power = (recorder.maxAmplitude / 32768.0).let { it * it }
            top = maxOf(top, power)
            levels += power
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
        return FileInfo(id, "Voice memo $time.${if (opus) "ogg" else "m4a"}", if (opus) "audio/ogg" else "audio/mp4", file.length(), duration = seconds, waveform = pack(levels), key = newKey())
    }
}
