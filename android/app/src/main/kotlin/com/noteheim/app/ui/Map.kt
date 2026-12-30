package com.noteheim.app.ui

import android.content.Context
import android.content.Intent
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.noteheim.app.LOOK
import com.noteheim.app.Live
import com.noteheim.app.Message
import com.noteheim.app.Place
import com.noteheim.app.Repo
import com.noteheim.app.Tiles
import com.noteheim.app.geoLink
import com.noteheim.app.isLive
import com.noteheim.app.mapsLink
import com.noteheim.app.metres
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asinh
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sinh
import kotlin.math.tan

/** Whether maps are loaded without a tap on this phone. */
object Maps {
    var always by mutableStateOf(true)
        private set

    private fun prefs(context: Context) = context.getSharedPreferences("maps", Context.MODE_PRIVATE)
    fun load(context: Context) {
        always = prefs(context).getBoolean("always", true)
    }

    fun set(context: Context, on: Boolean) {
        always = on
        prefs(context).edit().putBoolean("always", on).apply()
    }
}

/** Metres in one dp at the equator, when the whole world is one tile. */
private const val GROUND = 40_075_017.0 / Tiles.SIZE

/** A part of the map, and where it is from the place itself. */
data class Tile(val z: Int, val x: Int, val y: Int, val left: Float, val top: Float)

/** Close enough to see the streets, and far enough to see all of where it can be. */
fun zoom(p: Place) = floor(log2(GROUND * cos(p.lat * PI / 180) * 70 / maxOf(1.0, p.acc ?: 0.0))).toInt().coerceIn(0, 13)

/** The closest there are tiles for. */
const val CLOSEST = 14

/** Where a place is on the map of the whole world (Web Mercator), from 0 to 1. It ends at 85 degrees. */
private fun project(p: Place) = (p.lon + 180) / 360 to (1 - asinh(tan(p.lat.coerceIn(-85.0, 85.0) * PI / 180)) / PI) / 2

/** The place that many dp to the right and down. */
fun shift(p: Place, right: Float, down: Float, z: Int): Place {
    val (x, y) = project(p)
    val size = Tiles.SIZE.toDouble() * (1 shl z)
    return Place((atan(sinh(PI * (1 - 2 * (y + down / size)))) * 180 / PI).coerceIn(-85.0, 85.0), (x + right / size).mod(1.0) * 360 - 180)
}

fun tiles(p: Place, width: Float, height: Float, z: Int = zoom(p)): List<Tile> {
    val n = 1 shl z
    val (x, y) = project(p).let { (x, y) -> x * n to y * n }
    val (w, h) = width / 2.0 / Tiles.SIZE to height / 2.0 / Tiles.SIZE
    return (floor(x - w).toInt()..floor(x + w).toInt()).flatMap { i ->
        (maxOf(0, floor(y - h).toInt())..minOf(n - 1, floor(y + h).toInt())).map { j -> Tile(z, i.mod(n), j, ((i - x) * Tiles.SIZE).toFloat(), ((j - y) * Tiles.SIZE).toFloat()) }
    }
}

/** For the drawn town: the colors turned around but not the hues, like the filter in web/src/ui/Map.svelte. */
private val night = ColorFilter.colorMatrix(
    ColorMatrix(
        floatArrayOf(
            .454f, -1.131f, -.114f, 0f, 219.6f,
            -.337f, -.340f, -.114f, 0f, 219.6f,
            -.337f, -1.131f, .677f, 0f, 219.6f,
            0f, 0f, 0f, 1f, 0f,
        ),
    ),
)
private val CREDITS = listOf("OpenMapTiles" to "https://www.openmaptiles.org/", "OpenStreetMap" to "https://www.openstreetmap.org/copyright")
private val pin by lazy { PathParser().parsePathString("M17 40C8 29 2 23 2 16a15 15 0 0 1 30 0c0 7-6 13-15 24z").toPath() }

/** A part of the drawn town that stands in for a map. Only this part is read, and only while it's on the screen. */
@Suppress("DEPRECATION") // the one without the second parameter needs Android 12
private fun town(context: Context, p: Place, width: Int, height: Int) = context.assets.open("map.webp").use { file ->
    val all = BitmapRegionDecoder.newInstance(file, false)!!
    // Other places have other parts.
    fun from(n: Double, room: Int) = (abs(n) * 10_000).toInt() % 101 * maxOf(0, room) / 100
    val (x, y) = from(p.lon, all.width - width) to from(p.lat, all.height - height)
    all.decodeRegion(Rect(x, y, x + width, y + height), null).asImageBitmap().also { all.recycle() }
}

private class Picture(val image: ImageBitmap, val of: Place, val zoom: Int)

/** [move] by dp to the right and down, and closer by whole levels. A tap puts what is there in the middle. */
private suspend fun PointerInputScope.moves(move: (Float, Float, Int) -> Unit) = awaitEachGesture {
    val start = awaitFirstDown().position
    var dragged = false
    var far = Offset.Zero
    /** How much closer the fingers want it than the zoom is, in levels. */
    var rest = 0f
    while (true) {
        val e = awaitPointerEvent()
        if (e.changes.any { it.isConsumed }) return@awaitEachGesture
        if (e.changes.none { it.pressed }) break
        val by = e.calculatePan()
        far += by
        if (!dragged && e.changes.size < 2 && far.getDistance() < viewConfiguration.touchSlop) continue
        // What it took to notice the drag is not lost.
        val all = if (dragged) by else far
        dragged = true
        if (e.calculateCentroidSize(false) > 0) rest += log2(e.calculateZoom())
        // A bit more than a half, so that it doesn't jump there and back.
        val closer = if (abs(rest) >= .6f) sign(rest) else 0f
        rest -= closer
        move(-all.x / density, -all.y / density, closer.toInt())
        e.changes.forEach { if (it.positionChanged()) it.consume() }
    }
    if (!dragged) move((start.x - size.width / 2) / density, (start.y - size.height / 2) / density, 0)
}

/**
 * A map of what is around a place. [press] is what a touch does, once the map is there.
 * With [move] the pin can be put elsewhere: it stays in the middle, and the map moves under it. It gets how many dp to the right
 * and down, and how many levels closer. It has to read its own state, because it can be called more than once in a frame.
 */
@Composable
fun PlaceMap(p: Place, press: Modifier, zoom: Int = zoom(p), move: ((Float, Float, Int) -> Unit)? = null) {
    val c = LocalPalette.current
    val context = LocalContext.current
    val uri = LocalUriHandler.current
    val dark = c.bar.luminance() < .5f
    var wanted by rememberSaveable { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxWidth().height(if (move == null) 180.dp else 240.dp).clipToBounds().background(if (dark) Color(0xFF23292C) else Color(0xFFEFEBE2))) {
        if (!Maps.always && !wanted) {
            // Two of its pixels for every dp. It stays the same while a live location moves.
            val (width, height) = (maxWidth.value * 2).toInt() to (maxHeight.value * 2).toInt()
            val part by produceState<ImageBitmap?>(null, width) { value = withContext(Dispatchers.IO) { town(context, p, width, height) } }
            Box(Modifier.fillMaxSize().clickable { wanted = true }, Alignment.Center) {
                part?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, colorFilter = night.takeIf { dark }) }
                Row(Modifier.shadow(2.dp, CircleShape).background(c.bar, CircleShape).padding(start = 12.dp, top = 8.dp, end = 16.dp, bottom = 8.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                    Icon(Icons.pin.value, null, Modifier.size(20.dp), c.ink)
                    Text("Show map", color = c.ink, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                }
            }
            return@BoxWithConstraints
        }
        val (width, height) = maxWidth to maxHeight
        val at by rememberUpdatedState(p to zoom)
        val touch = if (move == null) press else Modifier.pointerInput(Unit) { moves(move) }
        Box(
            Modifier.fillMaxSize().then(touch).semantics {
                contentDescription = "Map"
                if (move != null) customActions = listOf("up" to (0f to -20f), "down" to (0f to 20f), "left" to (-20f to 0f), "right" to (20f to 0f)).map { (name, by) ->
                    CustomAccessibilityAction("Move the pin $name") { move(by.first, by.second, 0); true }
                }
            },
        ) {
            val loaded = remember { mutableMapOf<Triple<Int, Int, Int>, Map<String, List<Tiles.Shape>>>() }
            val density = LocalDensity.current.density
            // The last picture is moved and scaled to its place until there is a new one.
            var picture by remember { mutableStateOf<Picture?>(null) }
            // Larger than what is seen, so that there is something at the edges while a finger moves it.
            val (wide, high) = if (move == null) width to height else width * 1.5f to height * 1.5f
            LaunchedEffect(wide, dark) {
                // Not started again for every move, otherwise there would be no picture until the finger stops.
                snapshotFlow { at }.collect { (p, zoom) ->
                    withContext(Dispatchers.IO) {
                        val found = tiles(p, wide.value, high.value, zoom).mapNotNull { t ->
                            val key = Triple(t.z, t.x, t.y)
                            val layers = loaded[key] ?: Tiles.load(context, t.z, t.x, t.y)?.also { loaded[key] = it }
                            layers?.let { Tiles.Placed(it, t.left + wide.value / 2, t.top + high.value / 2) }
                        }
                        if (found.isEmpty()) null else Picture(Tiles.draw(found, wide.value, high.value, density, 2f.pow((zoom - 13) * .6f), dark).asImageBitmap(), p, zoom)
                    }?.let { picture = it }
                }
            }
            picture?.let {
                val (x, y) = project(p)
                val (left, top) = project(it.of)
                val size = Tiles.SIZE.toDouble() * (1 shl zoom)
                Image(
                    it.image, null,
                    Modifier.align(Alignment.Center).requiredSize(wide, high).graphicsLayer {
                        translationX = ((left - x) * size).toFloat() * density
                        translationY = ((top - y) * size).toFloat() * density
                        scaleX = 2f.pow(zoom - it.zoom)
                        scaleY = scaleX
                    },
                )
            }
            Canvas(Modifier.fillMaxSize()) {
                val dp = 1.dp.toPx()
                val radius = ((p.acc ?: 0.0) * (1 shl zoom) / (GROUND * cos(p.lat * PI / 180))).toFloat().dp.toPx()
                if (radius > 12.dp.toPx()) {
                    drawCircle(Marigold.copy(alpha = .2f), radius)
                    drawCircle(Color(0x8C7D5000), radius, style = Stroke(1.5.dp.toPx()))
                }
                withTransform({
                    translate(center.x, center.y)
                    scale(dp, dp, Offset.Zero)
                    translate(-17f, -40f)
                }) {
                    drawPath(pin, Marigold)
                    drawPath(pin, OnMarigold, style = Stroke(2.5f))
                    drawCircle(OnMarigold, 5.5f, Offset(17f, 16f))
                }
            }
        }
        if (move != null) Column(Modifier.align(Alignment.TopEnd).padding(8.dp).shadow(2.dp, RoundedCornerShape(10.dp)).background(c.bar, RoundedCornerShape(10.dp))) {
            @Composable
            fun Step(name: String, icon: ImageVector, by: Int) = IconButton({ move(0f, 0f, by) }, Modifier.size(44.dp), zoom + by in 0..CLOSEST) {
                Icon(icon, name, Modifier.size(20.dp), c.ink.copy(alpha = if (zoom + by in 0..CLOSEST) 1f else .4f))
            }
            Step("Zoom in", Icons.plus.value, 1)
            Step("Zoom out", Icons.minus.value, -1)
        }
        Text(
            buildAnnotatedString {
                CREDITS.forEach { (name, url) -> append(if (length == 0) "© " else " © "); withLink(LinkAnnotation.Url(url, TextLinkStyles(SpanStyle(c.ink)))) { append(name) } }
            },
            Modifier.align(Alignment.BottomEnd).background(if (dark) Color(0xCC1C2326) else Color(0xCCFFFFFF), RoundedCornerShape(topStart = 6.dp)).padding(horizontal = 6.dp, vertical = 1.dp),
            c.ink, fontSize = 11.sp, lineHeight = 16.sp,
        )
    }
}

/** What a note that is a location shows instead of its text. */
@Composable
fun PlaceCard(m: Message, selecting: Boolean, tap: () -> Unit, long: () -> Unit, stamp: @Composable () -> Unit) {
    val c = LocalPalette.current
    val context = LocalContext.current
    val uri = LocalUriHandler.current
    val here by Live.here.collectAsState()
    val newest by Live.newest.collectAsState()
    val online by Repo.online.collectAsState()
    val p = remember(m.body, here, newest) { Live.current(m, here, newest) } ?: return
    var now by remember(p.live) { mutableLongStateOf(System.currentTimeMillis()) }
    val live = isLive(p, now)
    LaunchedEffect(p.live, live) {
        while (live) {
            delay(5000)
            now = System.currentTimeMillis()
        }
    }

    // The phone or computer that is there only sends its position while somebody says that they look.
    val looking = live && online && !Repo.local && here?.id != m.id
    var seen by remember { mutableStateOf(false) }
    val screen = LocalLifecycleOwner.current
    LaunchedEffect(looking && seen) {
        if (looking && seen) screen.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                Live.look(m.id)
                delay(LOOK)
            }
        }
    }

    fun open() {
        if (selecting) return tap()
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(geoLink(p)))) }.onFailure { uri.openUri(mapsLink(p)) }
    }
    Column(Modifier.onVisibilityChanged { seen = it }) {
        PlaceMap(p, Modifier.combinedClickable(onClickLabel = "Open in maps", onLongClick = long, onClick = ::open))
        // Everything starts at the left edge or ends at the right one, also the buttons.
        Column(Modifier.fillMaxWidth().padding(start = 11.dp, top = 9.dp, end = 11.dp, bottom = 4.dp)) {
            @Composable
            fun Detail(text: String) = Text(text, color = c.quietOnNote, fontSize = 13.sp, lineHeight = 18.sp)
            FlowRow(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.padding(end = 12.dp), Arrangement.spacedBy(7.dp), Alignment.CenterVertically) {
                    Text(if (p.live != null) "Live location" else "Location", color = c.ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    if (live) Box(Modifier.size(9.dp).background(Color(0xFF2F9E44), CircleShape))
                }
                stamp()
            }
            if (live) Detail("${left(p.live!! - now)} left · ${if (looking && now - p.at > 45_000) "waiting for the device…" else "updated ${seen(p.at)}"}")
            else if (p.live != null) Detail("Ended ${clock(p.live)}")
            else if (p.acc != null) Detail("Accurate to about ${metres(p.acc)}")
            Even(Modifier.padding(top = 9.dp)) {
                @Composable
                fun Do(label: String, color: Color, click: () -> Unit) = Button(
                    click, Modifier.heightIn(min = 40.dp), shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(c.noteCode, color), contentPadding = PaddingValues(horizontal = 8.dp),
                ) { Text(label, fontSize = 15.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center) }
                if (live) Do("Stop", c.danger) { if (selecting) tap() else Live.stop(m.id) }
                Do("Open in maps", c.link, ::open)
            }
        }
    }
}

/** Equally wide next to each other, in as many lines as it takes for no text to be broken. */
@Composable
fun Even(modifier: Modifier = Modifier, content: @Composable () -> Unit) = Layout(content, modifier) { all, room ->
    val gap = 8.dp.roundToPx()
    val widest = all.maxOf { it.maxIntrinsicWidth(Constraints.Infinity) }
    val lines = all.chunked(((room.maxWidth + gap) / (widest + gap)).coerceIn(1, all.size)).map { line ->
        val width = (room.maxWidth - gap * (line.size - 1)) / line.size
        line.map { it.measure(Constraints.fixedWidth(width)) }
    }
    layout(room.maxWidth, lines.sumOf { line -> line.maxOf { it.height } } + gap * (lines.size - 1)) {
        var y = 0
        for (line in lines) {
            line.forEachIndexed { i, it -> it.placeRelative(i * (it.width + gap), y) }
            y += line.maxOf { it.height } + gap
        }
    }
}

private fun left(ms: Long): String {
    val minutes = (ms + 59_999) / 60_000
    return if (minutes < 60) "$minutes min" else "${minutes / 60} h${if (minutes % 60 > 0) " ${minutes % 60} min" else ""}"
}

@Composable
private fun clock(at: Long) = remember(at) {
    if (android.text.format.DateUtils.isToday(at)) DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(at)) else DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(at))
}
