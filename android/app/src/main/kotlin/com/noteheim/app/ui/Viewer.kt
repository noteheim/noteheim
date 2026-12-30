package com.noteheim.app.ui

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.activity.compose.LocalActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.noteheim.app.FileInfo
import com.noteheim.app.Repo
import com.noteheim.app.copyOf
import com.noteheim.app.fileSource
import com.noteheim.app.movesAlone
import com.noteheim.app.saveFile
import com.noteheim.app.thumbSource
import com.noteheim.app.transparent
import me.saket.telephoto.zoomable.coil3.ZoomableAsyncImage
import me.saket.telephoto.ExperimentalTelephotoApi
import me.saket.telephoto.zoomable.Viewport
import me.saket.telephoto.zoomable.rememberZoomableImageState
import me.saket.telephoto.zoomable.spatial.CoordinateSpace

@Composable
fun Viewer(files: List<FileInfo>, first: FileInfo, close: () -> Unit) {
    val context = LocalContext.current
    val pager = rememberPagerState(files.indexOf(first).coerceAtLeast(0)) { files.size }
    val removed by Repo.removed.collectAsState()
    var bar by remember { mutableStateOf(true) }
    BackHandler(onBack = close)
    LightBars()
    Box(Modifier.fillMaxSize().background(Color(0xFF0B0E0F))) {
        HorizontalPager(pager, key = { files[it].id }, beyondViewportPageCount = 1) { i ->
            val f = files[i]
            if (f.isVideo && f.id !in removed) Video(f, playing = pager.settledPage == i, first = f.id == first.id) { bar = it } else Photo(f, f.id in removed) { bar = !bar }
        }
        val f = files.getOrNull(pager.currentPage)
        AnimatedVisibility(bar && f != null, enter = fadeIn(tween(150)), exit = fadeOut(tween(150))) {
            if (f != null) Row(
                Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color(0xB0000000), Color.Transparent)))
                    .windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(close) { Icon(Icons.back.value, "Close", tint = Color.White) }
                Column(Modifier.weight(1f).padding(horizontal = 6.dp)) {
                    Text(f.name, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (f.id in removed) Text("Removed to make space, this is only its preview", color = Color.White.copy(alpha = .75f), fontSize = 13.sp)
                }
                if (f.id !in removed) IconButton({ save(context, f) }) { Icon(Icons.download.value, "Save file", tint = Color.White) }
            }
        }
    }
}

fun save(context: android.content.Context, f: FileInfo) {
    saveFile(context, f)
    say(context, "Saving to Downloads")
}

@OptIn(ExperimentalTelephotoApi::class)
@Composable
private fun Photo(f: FileInfo, removed: Boolean, tap: () -> Unit) {
    val context = LocalContext.current
    var failed by remember { mutableStateOf(false) }
    // Not every phone can show every format. The thumbnail always works.
    if (failed || removed) return AsyncImage(thumbSource(f), f.name, Modifier.fillMaxSize())
    val state = rememberZoomableImageState()
    ZoomableAsyncImage(
        ImageRequest.Builder(context).data(fileSource(f))
            .placeholderMemoryCacheKey(if (f.has_thumb) Repo.api.thumb(f) else null)
            .listener(onError = { _, _ -> failed = f.has_thumb }).build(),
        f.name,
        // A black or a white logo without a background would be invisible on one color.
        if (transparent(f.thumbhash)) Modifier.fillMaxSize().drawBehind { with(state.zoomableState.coordinateSystem) { contentBounds.rectIn(CoordinateSpace.Viewport) }.let { drawRect(checkers, it.topLeft, it.size) } } else Modifier.fillMaxSize(),
        state = state,
        onClick = { tap() },
    )
}

private val checkers by lazy(LazyThreadSafetyMode.NONE) {
    val tile = android.graphics.Bitmap.createBitmap(32, 32, android.graphics.Bitmap.Config.ARGB_8888)
    for (y in 0 until 32) for (x in 0 until 32) tile.setPixel(x, y, if (x / 16 == y / 16) 0xFF9AA4A8.toInt() else 0xFF8A9498.toInt())
    ShaderBrush(ImageShader(tile.asImageBitmap(), TileMode.Repeated, TileMode.Repeated))
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun Video(f: FileInfo, playing: Boolean, first: Boolean, controls: (Boolean) -> Unit) {
    val context = LocalContext.current
    val player = remember(f.id) {
        val source = DefaultMediaSourceFactory(DefaultDataSource.Factory(context, OkHttpDataSource.Factory(Repo.api.http)))
        ExoPlayer.Builder(context, decoders(context)).setMediaSourceFactory(source).build().apply {
            // One that has moved in the chat is on this phone. Another one would be downloaded again for every round.
            val here = copyOf(context, f).takeIf { f.movesAlone && it.length() == f.size }
            if (here != null && f.silent == true) repeatMode = Player.REPEAT_MODE_ONE
            setMediaItem(MediaItem.fromUri("${here ?: fileSource(f)}"))
            playWhenReady = first
            prepare()
        }
    }
    DisposableEffect(player) { onDispose(player::release) }
    LaunchedEffect(playing) { if (!playing) player.pause() }
    AndroidView(
        {
            PlayerView(it).apply {
                this.player = player
                keepScreenOn = true
                setShowNextButton(false)
                setShowPreviousButton(false)
                setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v -> controls(v == android.view.View.VISIBLE) })
            }
        },
        Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
    )
}

/** A phone has only a few hardware decoders. When they are all taken, the processor does it. */
fun decoders(context: Context) = DefaultRenderersFactory(context).setEnableDecoderFallback(true)

/** White status bar icons on the dark viewer. */
@Composable
fun LightBars() {
    val view = LocalView.current
    val window = LocalActivity.current!!.window
    DisposableEffect(Unit) {
        val bars = WindowCompat.getInsetsController(window, view)
        val status = bars.isAppearanceLightStatusBars
        val navigation = bars.isAppearanceLightNavigationBars
        bars.isAppearanceLightStatusBars = false
        bars.isAppearanceLightNavigationBars = false
        onDispose {
            bars.isAppearanceLightStatusBars = status
            bars.isAppearanceLightNavigationBars = navigation
        }
    }
}
