package com.noteheim.app

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

const val BARS = 48

/** So many bars that they fit into the note, each as loud as the loudest moment in it. The same as in web/src/lib/wave.ts. */
fun shrink(powers: List<Double>) = List(BARS) { i ->
    val from = i * powers.size / BARS
    powers.subList(from, minOf(powers.size, maxOf(from + 1, (i + 1) * powers.size / BARS))).maxOrNull() ?: 0.0
}

private fun encode(bars: List<Float>) = Base64.encodeToString(ByteArray(BARS) { (bars[it] * 255).roundToInt().toByte() }, Base64.NO_WRAP)
/** From the power of every moment. */
fun pack(powers: List<Double>): String = encode(heights(shrink(powers)))

/** Music is about as loud all the time and would look like a brick. This makes its differences bigger, until the usual bar has 70% of the height. */
fun vary(levels: List<Float>): List<Float> {
    val usual = levels.sorted()[levels.size / 2]
    val bend = (ln(.7f) / ln(minOf(usual, .999f))).coerceIn(1f, 12f)
    return levels.map { it.pow(bend) }
}

/** A sound that nobody could measure has a flat line. */
fun unpack(waveform: String?): List<Float> =
    runCatching { Base64.decode(waveform.orEmpty(), Base64.DEFAULT).take(BARS).map { (it.toInt() and 255) / 255f } }.getOrNull()?.ifEmpty { null }?.let(::vary) ?: List(BARS) { 0f }

/** The loudest has the whole height, also when all of it is quiet. The height is 30 decibels, because music is never much quieter than its loudest part. */
fun heights(powers: List<Double>, top: Double = powers.maxOrNull() ?: 0.0): List<Float> {
    if (top < 1e-9) return powers.map { 0f } // less than one step of 16 bits, there is nothing to hear
    return powers.map { (1 + 10 * log10(maxOf(it / top, 1e-9)) / 30).coerceAtLeast(0.0).toFloat() }
}

private const val SECOND = 1_000_000L

/** How loud [file] is from start to end, and how long. In a long one only a second of every bar is heard, so it doesn't take longer. */
fun measured(f: FileInfo, file: File): FileInfo {
    val extractor = MediaExtractor()
    var codec: MediaCodec? = null
    try {
        extractor.setDataSource(file.path)
        val track = (0 until extractor.trackCount).first { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") }
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val length = format.getLong(MediaFormat.KEY_DURATION)
        val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!).also { codec = it }
        decoder.configure(format, null, null, 0)
        decoder.start()

        val sums = DoubleArray(BARS)
        val counts = LongArray(BARS)
        fun add(data: ByteBuffer, from: Long) {
            val out = decoder.outputFormat
            val channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val rate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val encoding = if (out.containsKey(MediaFormat.KEY_PCM_ENCODING)) out.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
            val (n, sample) = when (encoding) {
                AudioFormat.ENCODING_PCM_16BIT -> data.asShortBuffer().let { b -> b.remaining() to { i: Int -> b[i] / 32768.0 } }
                AudioFormat.ENCODING_PCM_FLOAT -> data.asFloatBuffer().let { b -> b.remaining() to { i: Int -> b[i].toDouble() } }
                else -> throw IOException("samples of type $encoding")
            }
            for (i in 0 until n) {
                val x = sample(i)
                val bar = ((from + i / channels * SECOND / rate) * BARS / length).toInt().coerceIn(0, BARS - 1)
                sums[bar] += x * x
                counts[bar]++
            }
        }

        val patience = SystemClock.elapsedRealtime() + 10_000
        val info = MediaCodec.BufferInfo()
        fun listen(until: Long) {
            var over = false
            while (true) {
                if (SystemClock.elapsedRealtime() > patience) throw IOException("It takes too long")
                val i = if (over) -1 else decoder.dequeueInputBuffer(2000)
                if (i >= 0) {
                    val n = extractor.readSampleData(decoder.getInputBuffer(i)!!, 0)
                    over = n < 0
                    if (over) decoder.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    else decoder.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                    extractor.advance()
                }
                val o = decoder.dequeueOutputBuffer(info, 2000)
                if (o < 0) continue
                if (info.size > 0) add(decoder.getOutputBuffer(o)!!, info.presentationTimeUs)
                decoder.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 || info.presentationTimeUs >= until) return
            }
        }
        if (length <= BARS * SECOND) listen(Long.MAX_VALUE)
        else for (bar in 0 until BARS) {
            val from = bar * length / BARS
            extractor.seekTo(from, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            decoder.flush()
            listen(from + SECOND)
        }
        return f.copy(waveform = encode(heights(List(BARS) { sums[it] / maxOf(1, counts[it]) })), duration = length / SECOND.toDouble())
    } catch (e: Exception) {
        Log.i("Wave", "Not measured", e) // this phone can't play it
        return f
    } finally {
        codec?.release()
        extractor.release()
    }
}
