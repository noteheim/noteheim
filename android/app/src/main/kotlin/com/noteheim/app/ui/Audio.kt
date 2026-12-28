package com.noteheim.app.ui

import android.annotation.SuppressLint
import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.noteheim.app.FileInfo
import com.noteheim.app.Repo
import com.noteheim.app.fileSource
import com.noteheim.app.formatDuration
import com.noteheim.app.unpack
import kotlinx.coroutines.delay
import kotlin.math.floor

/** What is being listened to. One player for the whole app, so only one thing plays at a time. */
@SuppressLint("StaticFieldLeak") // the application context lives as long as the process
object Sound {
    var id by mutableStateOf<String?>(null)
        private set
    /** Also while it's still being downloaded. */
    var playing by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    var at by mutableDoubleStateOf(0.0)
        private set
    var length by mutableDoubleStateOf(0.0)
        private set
    var rate by mutableFloatStateOf(0f)
        private set
    private var player: ExoPlayer? = null

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun load(context: Context, f: FileInfo): ExoPlayer {
        player?.let { if (id == f.id && !failed) return it }
        val p = player ?: ExoPlayer.Builder(context.applicationContext)
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(context.applicationContext, OkHttpDataSource.Factory(Repo.api.http))))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), true)
            .setHandleAudioBecomingNoisy(true).build().also {
                player = it
                it.addListener(object : Player.Listener {
                    override fun onPlayWhenReadyChanged(on: Boolean, reason: Int) { playing = on }
                    override fun onPlayerError(error: PlaybackException) {
                        failed = true
                        it.pause()
                    }
                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_READY) length = it.duration.coerceAtLeast(0) / 1000.0
                        if (state != Player.STATE_ENDED) return
                        it.pause()
                        it.seekTo(0)
                        at = 0.0
                    }
                })
            }
        id = f.id
        failed = false
        at = 0.0
        length = 0.0
        p.setMediaItem(MediaItem.fromUri("${fileSource(f)}"))
        p.setPlaybackSpeed(rate(context))
        p.prepare()
        return p
    }

    private fun prefs(context: Context) = context.getSharedPreferences("sound", Context.MODE_PRIVATE)
    fun rate(context: Context): Float {
        if (rate == 0f) rate = prefs(context).getFloat("rate", 1f)
        return rate
    }

    fun toggle(context: Context, f: FileInfo) = load(context, f).run { playWhenReady = !playWhenReady }
    fun seek(context: Context, f: FileInfo, to: Double) {
        load(context, f).seekTo((to * 1000).toLong())
        at = to
    }
    fun faster(context: Context) {
        rate = when (rate) { 1f -> 1.5f; 1.5f -> 2f; else -> 1f }
        prefs(context).edit().putFloat("rate", rate).apply()
        player?.setPlaybackSpeed(rate)
    }
    fun follow() { player?.let { at = it.currentPosition / 1000.0 } }

    /** ponytail: it ends with the app on the screen. Listening with the screen off needs a media service. */
    fun stop() {
        player?.release()
        player = null
        id = null
        playing = false
    }
}

/** One stroke for each level, over the whole width. */
fun DrawScope.bars(levels: List<Float>, color: Color) {
    val step = size.width / levels.size
    levels.forEachIndexed { i, l ->
        val half = maxOf(1.dp.toPx(), l * size.height * .43f)
        drawLine(color, Offset(step * (i + .5f), center.y - half), Offset(step * (i + .5f), center.y + half), 2.5.dp.toPx(), StrokeCap.Round)
    }
}

/** [title] is above the wave, and [end] is at the end of the line under it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Audio(f: FileInfo, enabled: Boolean, note: String = "", title: @Composable () -> Unit = {}, end: @Composable () -> Unit = {}) {
    val c = LocalPalette.current
    val context = LocalContext.current
    val mine = Sound.id == f.id
    val playing = mine && Sound.playing
    // Changes all the time, so only what has to be drawn again reads the exact position.
    val at = { if (Sound.id == f.id) Sound.at else 0.0 }
    val second by remember(f.id) { derivedStateOf { floor(at()) } }
    val total = f.duration ?: if (mine) Sound.length else 0.0
    val levels = remember(f.waveform) { unpack(f.waveform) }
    val slider = remember(total) { SliderState(0f, 0, 0f..maxOf(total.toFloat(), .1f)) }
    LaunchedEffect(slider) { snapshotFlow(at).collect { slider.value = it.toFloat() } }
    if (playing) LaunchedEffect(f.id) {
        while (true) {
            Sound.follow()
            delay(40)
        }
    }
    Row(Modifier.fillMaxWidth().widthIn(min = 300.dp).padding(vertical = 4.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        Box(Modifier.size(46.dp).clip(CircleShape).background(Marigold).clickable(enabled) { Sound.toggle(context, f) }, Alignment.Center) {
            Icon((if (playing) Icons.pause else Icons.play).value, if (playing) "Pause" else "Play ${f.name}", tint = OnMarigold)
        }
        Column(Modifier.weight(1f)) {
            title()
            Slider(
                slider, { Sound.seek(context, f, it.toDouble()) },
                Modifier.fillMaxWidth().height(32.dp).semantics {
                    contentDescription = "Position"
                    stateDescription = "${formatDuration(second)} of ${formatDuration(total)}"
                },
                enabled = enabled && total > 0,
                thumb = { Box(Modifier.size(0.dp)) },
                track = {
                    Canvas(Modifier.fillMaxWidth().height(28.dp)) {
                        val part = if (total > 0) (at() / total).toFloat() else 0f
                        bars(levels, c.quietOnNote.copy(alpha = .45f))
                        drawContext.canvas.save()
                        drawContext.canvas.clipRect(0f, 0f, size.width * part, size.height)
                        bars(levels, c.link)
                        drawContext.canvas.restore()
                    }
                },
            )
            Row(Modifier.fillMaxWidth().heightIn(min = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                val time = when {
                    mine && Sound.failed -> "It can't be played here"
                    playing || second > 0 -> "${formatDuration(second)} / ${formatDuration(total)}"
                    else -> listOf(if (total > 0) formatDuration(total) else "", note).filter { it.isNotEmpty() }.joinToString(" · ")
                }
                Text(time, color = c.quietOnNote, fontSize = 13.sp, maxLines = 1)
                if (mine) {
                    val rate = Sound.rate(context).let { if (it % 1 == 0f) "${it.toInt()}×" else "$it×" }
                    Text(rate, Modifier.clickable(enabled) { Sound.faster(context) }.semantics { contentDescription = "Speed $rate" }.padding(horizontal = 10.dp, vertical = 2.dp), c.quietOnNote, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.weight(1f))
                end()
            }
        }
    }
}
