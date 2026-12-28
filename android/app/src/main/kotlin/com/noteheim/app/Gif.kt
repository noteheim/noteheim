package com.noteheim.app

import android.graphics.Canvas
import android.graphics.Movie
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.core.graphics.createBitmap
import java.io.File
import java.io.IOException

/** Where the time of each frame of a GIF is, in hundredths of a second in two bytes, or -1 if it has none. */
fun gifFrames(gif: ByteArray): List<Int> {
    fun byte(at: Int) = gif[at].toInt() and 0xff
    fun colors(flags: Int) = if (flags and 0x80 != 0) 3 shl (flags and 7) + 1 else 0
    val frames = mutableListOf<Int>()
    var time = -1
    var at = 13 + colors(byte(10))
    try {
        while (true) {
            when (byte(at)) {
                0x21 -> {
                    if (byte(at + 1) == 0xf9) time = at + 4
                    at += 2
                }
                0x2c -> {
                    frames += time
                    time = -1
                    at += 11 + colors(byte(at + 9))
                }
                else -> return frames
            }
            while (byte(at) != 0) at += byte(at) + 1
            at++
        }
    } catch (_: IndexOutOfBoundsException) {
        return frames // cut off, and still shown up to there
    }
}

/**
 * The same as an MP4, which is several times smaller. False when it has to stay a GIF: it's transparent, or this phone can't
 * write H.264 of that size.
 */
@Suppress("DEPRECATION") // Movie is the only one in Android that can be asked for a frame. AnimatedImageDrawable only plays.
fun toVideo(gif: ByteArray, frames: List<Int>, to: File): Boolean {
    val times = frames.map { at ->
        val hundredths = if (at < 0) 0 else (gif[at].toInt() and 0xff) or (gif[at + 1].toInt() and 0xff shl 8)
        // Browsers show frames without a time, or with an impossibly short one, for a tenth of a second.
        if (hundredths < 2) 10 else hundredths
    }
    // Movie would skip those.
    for ((at, time) in frames.zip(times)) if (at >= 0) {
        gif[at] = time.toByte()
        gif[at + 1] = (time shr 8).toByte()
    }
    val movie = Movie.decodeByteArray(gif, 0, gif.size) ?: return false
    // H.264 needs even sizes, so an odd one loses a line of pixels.
    val width = movie.width() and 1.inv()
    val height = movie.height() and 1.inv()
    if (width == 0 || height == 0) return false
    val rate = (100f * times.size / times.sum()).coerceIn(1f, 50f)
    val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, COLOR_FormatYUV420Flexible)
        setInteger(MediaFormat.KEY_BIT_RATE, (width * height * rate / 4).toInt().coerceIn(300_000, 8_000_000))
        setFloat(MediaFormat.KEY_FRAME_RATE, rate)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
        setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
    }
    val encoder = MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format) ?: return false

    val picture = createBitmap(movie.width(), movie.height())
    val canvas = Canvas(picture)
    val pixels = IntArray(width * height)
    val codec = MediaCodec.createByCodecName(encoder)
    val muxer = MediaMuxer(to.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    try {
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val out = MediaCodec.BufferInfo()
        var next = 0
        var hundredths = 0
        var track = -1
        var moved = System.nanoTime()
        while (true) {
            if (System.nanoTime() - moved > 10_000_000_000) throw IOException("the encoder is stuck")
            val free = if (next <= times.size) codec.dequeueInputBuffer(5_000) else -1
            if (free >= 0) {
                val at = hundredths * 10_000L
                if (next == times.size) codec.queueInputBuffer(free, 0, 0, at, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                else {
                    hundredths += times[next]
                    movie.setTime(hundredths * 10) // still this frame, the next one starts right after it
                    picture.eraseColor(0)
                    movie.draw(canvas, 0f, 0f)
                    picture.getPixels(pixels, 0, width, 0, 0, width, height)
                    if (pixels.any { it ushr 24 != 255 }) return false
                    val size = codec.getInputBuffer(free)!!.capacity()
                    codec.getInputImage(free)!!.fill(pixels, width, height)
                    codec.queueInputBuffer(free, 0, size, at, 0)
                }
                next++
                moved = System.nanoTime()
            }
            val ready = codec.dequeueOutputBuffer(out, 5_000)
            if (ready == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = muxer.addTrack(codec.outputFormat)
                muxer.start()
            }
            if (ready < 0) continue
            moved = System.nanoTime()
            val end = out.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            if (out.size > 0 && out.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) muxer.writeSampleData(track, codec.getOutputBuffer(ready)!!, out)
            codec.releaseOutputBuffer(ready, false)
            if (end) break
        }
        // An empty one says how long the last frame stays.
        out.set(0, 0, hundredths * 10_000L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        muxer.writeSampleData(track, java.nio.ByteBuffer.allocate(0), out)
        muxer.stop()
        return true
    } finally {
        codec.release()
        muxer.release()
    }
}

/** From RGB to what a video is made of, as the BT.709 standard says. */
private fun Image.fill(pixels: IntArray, width: Int, height: Int) {
    val (luma, blue, red) = planes.map { it.buffer }
    fun red(p: Int) = p shr 16 and 0xff
    fun green(p: Int) = p shr 8 and 0xff
    fun blue(p: Int) = p and 0xff
    for (y in 0 until height) {
        val row = y * planes[0].rowStride
        for (x in 0 until width) {
            val p = pixels[y * width + x]
            luma.put(row + x * planes[0].pixelStride, (16 + (47 * red(p) + 157 * green(p) + 16 * blue(p) + 128 shr 8)).toByte())
        }
    }
    for (y in 0 until height step 2) for (x in 0 until width step 2) {
        // One color for four pixels.
        val four = intArrayOf(pixels[y * width + x], pixels[y * width + x + 1], pixels[(y + 1) * width + x], pixels[(y + 1) * width + x + 1])
        val (r, g, b) = Triple(four.sumOf(::red), four.sumOf(::green), four.sumOf(::blue))
        blue.put(y / 2 * planes[1].rowStride + x / 2 * planes[1].pixelStride, (128 + (-26 * r - 86 * g + 112 * b + 512 shr 10)).toByte())
        red.put(y / 2 * planes[2].rowStride + x / 2 * planes[2].pixelStride, (128 + (112 * r - 102 * g - 10 * b + 512 shr 10)).toByte())
    }
}
