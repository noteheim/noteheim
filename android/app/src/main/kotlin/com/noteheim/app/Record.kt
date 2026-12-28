package com.noteheim.app

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.io.IOException
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.log10

/** Half the size of AAC for the same speech. Not every phone has to be able to write it. */
private val opus by lazy { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { it.isEncoder && MediaFormat.MIMETYPE_AUDIO_OPUS in it.supportedTypes } }

/** Writes mono sound of 16 bits into [file]. */
private class Encoder(file: File, private val rate: Int) {
    private val codec = MediaCodec.createEncoderByType(if (opus) MediaFormat.MIMETYPE_AUDIO_OPUS else MediaFormat.MIMETYPE_AUDIO_AAC)
    private val muxer = MediaMuxer(file.path, if (opus) MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG else MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val info = MediaCodec.BufferInfo()
    private var track = 0
    private var written = 0L

    init {
        val format = MediaFormat.createAudioFormat(if (opus) MediaFormat.MIMETYPE_AUDIO_OPUS else MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1)
        format.setInteger(MediaFormat.KEY_BIT_RATE, if (opus) 32_000 else 64_000)
        if (!opus) format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) {
            release()
            throw e
        }
    }

    fun write(sound: ShortArray) {
        var at = 0
        while (at < sound.size) {
            val i = codec.dequeueInputBuffer(10_000)
            if (i >= 0) {
                val buffer = codec.getInputBuffer(i)!!.order(ByteOrder.nativeOrder()).asShortBuffer()
                val n = minOf(buffer.remaining(), sound.size - at)
                buffer.put(sound, at, n)
                codec.queueInputBuffer(i, 0, n * 2, written * 1_000_000 / rate, 0)
                at += n
                written += n
            }
            drain(0)
        }
    }

    /** True after the last piece. */
    private fun drain(patience: Long): Boolean {
        while (true) {
            val o = codec.dequeueOutputBuffer(info, patience)
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = muxer.addTrack(codec.outputFormat)
                muxer.start()
            } else if (o >= 0) {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) muxer.writeSampleData(track, codec.getOutputBuffer(o)!!, info)
                codec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
            } else return false
        }
    }

    /** Fails if there is nothing in it. */
    fun finish() {
        val patience = SystemClock.elapsedRealtime() + 3000
        fun check() = if (SystemClock.elapsedRealtime() > patience) throw IOException("It takes too long") else Unit
        var i = -1
        while (i < 0) {
            check()
            i = codec.dequeueInputBuffer(10_000)
            if (i < 0) drain(0)
        }
        codec.queueInputBuffer(i, 0, 0, written * 1_000_000 / rate, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        while (!drain(10_000)) check()
        muxer.stop()
    }

    fun release() {
        codec.release()
        runCatching { muxer.release() } // it complains when nothing was written
    }
}

@SuppressLint("MissingPermission") // whoever starts it has asked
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
    @Volatile private var listening = true

    private val id = UUID.randomUUID().toString()
    private val file = Repo.original(id)
    @Volatile private var open = true
    /** The loudest since the last look at it, as it will be in the file. */
    @Volatile private var amplitude = 0.0
    private var complete = false
    private var last = SystemClock.elapsedRealtime()
    private val audio = context.getSystemService(AudioManager::class.java)
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setOnAudioFocusChangeListener { if (it < 0) interrupted() }.build()

    private val rate = if (opus) 48_000 else 44_100
    private var microphone: AudioRecord? = null
    private var noise: NoiseSuppressor? = null
    private var encoder: Encoder? = null
    private var writing: Thread? = null

    init {
        try {
            val out = Encoder(file, rate).also { encoder = it }
            val mono = AudioFormat.CHANNEL_IN_MONO
            val bits = AudioFormat.ENCODING_PCM_16BIT
            // A second fits in, for when the phone is busy.
            val mic = AudioRecord(MediaRecorder.AudioSource.MIC, rate, mono, bits, maxOf(rate * 2, AudioRecord.getMinBufferSize(rate, mono, bits))).also { microphone = it }
            // Not every phone has it.
            noise = runCatching { NoiseSuppressor.create(mic.audioSessionId)?.apply { enabled = true } }.getOrNull()
            audio.requestAudioFocus(focus) // also silences whatever is playing
            mic.startRecording()
            if (mic.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IOException("The microphone is taken")
            writing = thread(name = "recording") { write(mic, out) }
        } catch (e: Exception) {
            cancel()
            throw e
        }
    }

    private fun write(mic: AudioRecord, out: Encoder) {
        try {
            val louder = Louder(rate)
            try {
                val block = ShortArray(louder.block)
                while (open) {
                    var n = 0
                    while (n < block.size) n += mic.read(block, n, block.size - n).also { if (it <= 0) throw IOException("The microphone says $it") }
                    if (!listening) continue
                    louder.next(block)?.let(out::write)
                    amplitude = maxOf(amplitude, louder.loud(block.maxOf { abs(it.toInt()) } / 32768.0))
                }
            } catch (e: IOException) {
                Log.w("Record", "It can't go on", e)
                Handler(Looper.getMainLooper()).post { if (open) interrupted() }
            }
            louder.end().forEach(out::write)
            out.finish()
            complete = true
        } catch (e: Exception) {
            Log.w("Record", "Not written", e)
            Handler(Looper.getMainLooper()).post { if (open) interrupted() }
        }
    }

    /** Twenty times a second. */
    fun tick() {
        if (!open) return // the screen notices a bit later that it's over
        val now = SystemClock.elapsedRealtime()
        if (!paused) {
            seconds += (now - last) / 1000.0
            val power = amplitude * amplitude
            amplitude = 0.0
            top = maxOf(top, power)
            levels += power
        }
        last = now
    }

    fun pause(on: Boolean) {
        if (on == paused) return
        listening = !on
        paused = on
    }

    private fun close() {
        open = false
        writing?.join() // the last word is still on its way
        noise?.release()
        microphone?.release()
        encoder?.release()
        audio.abandonAudioFocusRequest(focus)
    }

    fun cancel() {
        close()
        file.delete()
    }

    /** The finished memo, ready for sending. Null if there is nothing in it. */
    fun stop(): FileInfo? {
        close()
        if (!complete) return null.also { file.delete() }
        val time = SimpleDateFormat("yyyy-MM-dd HH.mm", Locale.ROOT).format(Date())
        return FileInfo(id, "Voice memo $time.${if (opus) "ogg" else "m4a"}", if (opus) "audio/ogg" else "audio/mp4", file.length(), duration = seconds, waveform = pack(levels), key = newKey())
    }
}
