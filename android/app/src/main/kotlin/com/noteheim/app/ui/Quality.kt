package com.noteheim.app.ui

import android.net.Uri
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import coil3.compose.AsyncImage
import com.noteheim.app.Repo
import com.noteheim.app.Shape
import com.noteheim.app.Staged
import com.noteheim.app.estimate
import com.noteheim.app.formatDuration
import com.noteheim.app.formatSize
import com.noteheim.app.pick
import kotlin.math.roundToInt

private val Off = Color(0xFF3A4448)
private val Faint = Color(0xFF98A5AA)

/** How much a [video] that waits in the text field is compressed. It plays with as many pixels as it will have. */
@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QualityScreen(video: Staged, done: (Int) -> Unit, close: () -> Unit) {
    val f = video.file
    // The last one is the video as it is.
    val stops = remember { video.shapes.reversed() + null }
    var at by remember { mutableIntStateOf(stops.indexOf(video.pick())) }
    val to: Shape? = stops[at]
    val name = to?.let { "${it.short}p" } ?: "Original"
    BackHandler(onBack = close)
    LightBars()
    Column(Modifier.fillMaxSize().background(Color(0xFF0B0E0F)).pointerInput(Unit) {}.windowInsetsPadding(WindowInsets.safeDrawing), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), Arrangement.SpaceBetween) {
            Word("Cancel", Color.White, true, close)
            Word("Done", Marigold, true) { done(to?.short ?: ORIGINAL) }
        }
        Box(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) {
            AsyncImage(Repo.thumbnail(f.id), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            val player = looping(Uri.fromFile(Repo.original(f.id))) {}
            LaunchedEffect(to) { player.setVideoEffects(listOfNotNull(to?.let { Presentation.createForWidthAndHeight(it.width, it.height, Presentation.LAYOUT_STRETCH_TO_FIT) })) }
            AndroidView({ TextureView(it).also(player::setVideoTextureView) }, Modifier.aspectRatio(f.width!!.toFloat() / f.height!!))
        }
        Column(Modifier.widthIn(max = 560.dp).padding(horizontal = 20.dp, vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Low quality", Modifier.weight(1f), Faint, fontSize = 13.sp)
                Text(name, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Text("High quality", Modifier.weight(1f), Faint, fontSize = 13.sp, textAlign = TextAlign.End)
            }
            val slider = remember { SliderState(at.toFloat(), stops.size - 2, 0f..stops.lastIndex.toFloat()) }
            Slider(
                slider,
                {
                    slider.value = it
                    at = it.roundToInt()
                },
                Modifier.semantics {
                    contentDescription = "Quality"
                    stateDescription = name
                },
                thumb = { Box(Modifier.size(24.dp).background(Marigold, CircleShape)) },
                track = {
                    Canvas(Modifier.fillMaxWidth().height(12.dp)) {
                        fun dot(i: Int) = Offset(size.width * i / stops.lastIndex, center.y)
                        drawLine(Off, dot(0), dot(stops.lastIndex), 3.dp.toPx())
                        drawLine(Marigold, dot(0), dot(at), 3.dp.toPx())
                        for (i in stops.indices) drawCircle(if (i <= at) Marigold else Off, 5.5.dp.toPx(), dot(i))
                    }
                },
            )
            val long = formatSize(f.size)
            val short = if (to == null) long else formatSize(minOf(f.size, to.estimate(f.duration!!)))
            val size = if (short == long) long else "about $short instead of $long"
            Text("${to?.width ?: f.width} × ${to?.height ?: f.height}, ${formatDuration(f.duration!!)}, $size", color = Faint, fontSize = 14.sp, textAlign = TextAlign.Center)
        }
    }
}
