package com.noteheim.app

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.Mp4LocationData
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.InAppMp4Muxer
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/* Compressing videos. The same sizes and numbers as in web/src/lib/media.ts. */

/** What a video can be compressed to. [short]: pixels of the shorter side. [bitrate]: of the picture, in bits per second. */
@Serializable
data class Shape(val short: Int, val width: Int, val height: Int, val bitrate: Int)

/** What is enough for a video whose shorter side has so many pixels. */
private val STEPS = listOf(1080 to 5_000_000, 720 to 2_500_000, 480 to 1_200_000, 360 to 700_000, 240 to 400_000, 144 to 200_000)
private const val SOUND = 96_000

/** How many bytes it will have. */
fun Shape.estimate(seconds: Double) = (seconds * (bitrate + SOUND) / 8).toLong()

/** The best one first. */
fun shapes(width: Int, height: Int, size: Long, seconds: Double): List<Shape> {
    val short = min(width, height)
    val rate = size * 8 / seconds
    if (short <= 0 || !(rate > 0 && rate < Double.POSITIVE_INFINITY)) return emptyList()
    fun shape(to: Int): Shape {
        // H.264 needs even sizes.
        fun side(n: Int) = max(2, 2 * (n.toDouble() * to / short / 2).roundToInt())
        val enough = (STEPS.findLast { it.first >= to } ?: STEPS[0]).second
        // Fewer pixels need fewer bits, and never more than there were.
        val had = max(rate - SOUND, rate / 2)
        return Shape(to, side(width), side(height), max(50_000.0, min(enough.toDouble(), had * to / short)).roundToInt())
    }
    val own = shape(short).takeIf { short <= STEPS[0].first && it.bitrate + SOUND < rate * 0.8 }
    return listOfNotNull(own) + STEPS.filter { it.first < short }.map { shape(it.first) }
}

/** What a video becomes when somebody wants it that small. Null: it stays as it is. */
fun Staged.pick(wanted: Int = quality): Shape? {
    val short = min(file.width ?: 0, file.height ?: 0)
    // A small one isn't made bigger, but in its own size the file can still get smaller.
    return shapes.find { if (short <= wanted) it.short == short else it.short <= wanted }
}

/** Only what every file has, so it's sent and shown as one. */
fun FileInfo.plain() = FileInfo(id, name, mime, size, key = key)

/** Throws when this phone can't do it. */
@OptIn(UnstableApi::class)
suspend fun shrink(context: Context, from: File, shape: Shape, to: File, progress: (Float) -> Unit) = withContext(Dispatchers.Main) {
    val done = CompletableDeferred<Unit>()
    val encoders = DefaultEncoderFactory.Builder(context)
        .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(shape.bitrate).build())
        .setRequestedAudioEncoderSettings(AudioEncoderSettings.Builder().setBitrate(SOUND).build())
        .build()
    val transformer = Transformer.Builder(context)
        .setVideoMimeType(MimeTypes.VIDEO_H264)
        .setAudioMimeType(MimeTypes.AUDIO_AAC)
        .setEncoderFactory(encoders)
        .setMuxerFactory(InAppMp4Muxer.Factory { all -> all.removeAll { it is Mp4LocationData } }) // a phone writes where it was
        .addListener(object : Transformer.Listener {
            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                done.complete(Unit)
            }
            override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                done.completeExceptionally(exportException)
            }
        })
        .build()
    val effects = listOf<Effect>(
        FrameDropEffect.createDefaultFrameDropEffect(30f),
        Presentation.createForWidthAndHeight(shape.width, shape.height, Presentation.LAYOUT_STRETCH_TO_FIT),
    )
    val item = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(from))).setEffects(Effects(emptyList(), effects)).build()
    // Not every screen can show HDR, and H.264 doesn't have it.
    transformer.start(Composition.Builder(EditedMediaItemSequence.Builder(item).build()).setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL).build(), to.path)
    try {
        val holder = ProgressHolder()
        while (withTimeoutOrNull(250) { done.await() } == null)
            if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) progress(holder.progress / 100f)
    } finally {
        if (!done.isCompleted) transformer.cancel()
    }
}
