package com.noteheim.app.ui

import android.animation.ValueAnimator
import android.content.Context
import android.net.Uri
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.view.TextureView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import coil3.compose.AsyncImage
import com.noteheim.app.ApiException
import com.noteheim.app.FileInfo
import com.noteheim.app.Message
import com.noteheim.app.Op
import com.noteheim.app.PLAY
import com.noteheim.app.Preview
import com.noteheim.app.Repo
import com.noteheim.app.Speech
import com.noteheim.app.blur
import com.noteheim.app.fetched
import com.noteheim.app.fileSource
import com.noteheim.app.folded
import com.noteheim.app.formatDuration
import com.noteheim.app.formatSize
import com.noteheim.app.free
import com.noteheim.app.movesAlone
import com.noteheim.app.parseList
import com.noteheim.app.parsePlace
import com.noteheim.app.parsePoll
import com.noteheim.app.parseSnippet
import com.noteheim.app.thumbSource
import kotlinx.coroutines.delay
import java.io.File
import java.io.IOException
import java.util.Date
import kotlin.math.ceil
import kotlin.math.max

private const val REMOVED = "Removed to make space"
private val noteShape = RoundedCornerShape(14.dp, 14.dp, 4.dp, 14.dp)

class BubbleActions(
    val tap: () -> Unit,
    val press: (FileInfo?) -> Unit,
    val openFile: (FileInfo) -> Unit,
    val saveFile: (FileInfo) -> Unit,
    val plans: () -> Unit,
    /** Opens the checklist, with a new item if it's true. */
    val list: (Boolean) -> Unit,
    val snippet: () -> Unit,
    /** The options of this poll can be deleted. */
    val pruning: Boolean,
    val pruned: () -> Unit,
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Bubble(m: Message, op: Op?, allProgress: State<Map<String, Float>>, allRemoved: State<Set<String>>, selecting: Boolean, highlighted: Boolean, actions: BubbleActions) {
    val c = LocalPalette.current
    // Only of these files, so that an upload doesn't draw all the other notes again.
    val progress by remember(m.files) { derivedStateOf { allProgress.value.filterKeys { id -> m.files.any { it.id == id } } } }
    val removed by remember(m.files) { derivedStateOf { m.files.mapNotNullTo(HashSet()) { f -> f.id.takeIf { it in allRemoved.value } } } }
    val visuals = remember(m.files) { m.files.filter { it.isVisual } }
    val others = remember(m.files) { m.files.filterNot { it.isVisual } }
    // Transcripts can be very long. Unless the search has found something in it.
    var unfolded by rememberSaveable(m.id) { mutableStateOf(false) }
    val short = if (unfolded || LocalSearch.current.isNotEmpty() || others.none { it.isAudio }) null else folded(m.body)
    val snippet = remember(m.body, m.files) { parseSnippet(m) }
    val parts = remember(m.body, short, c, selecting) {
        val all = if (snippet != null) emptyList() else parse(short ?: m.body, c, links = !selecting)
        if (short == null) all else all + Part.Rich(buildAnnotatedString {
            withLink(LinkAnnotation.Clickable("all", TextLinkStyles(SpanStyle(c.link, fontWeight = FontWeight.SemiBold))) { if (!selecting) unfolded = true }) { append("Show all") }
        })
    }
    val list = remember(m.body, m.files) { parseList(m) }
    val asked = remember(m.body, m.files) { parsePoll(m) }
    val place = remember(m.body, m.files) { m.files.isEmpty() && parsePlace(m.body) != null }
    val big = remember(m.body) { m.files.isEmpty() && isBigEmoji(m.body) }
    val bare = visuals.isNotEmpty() && m.body.isEmpty() && others.isEmpty()

    fun Modifier.press(f: FileInfo?) = combinedClickable(
        onClick = { if (selecting) actions.tap() else if (f != null) actions.openFile(f) },
        onLongClick = { actions.press(f) },
    )

    val shade by animateFloatAsState(if (highlighted) .3f else 0f, tween(if (highlighted) 100 else 300))
    Row(
        Modifier.fillMaxWidth()
            .drawBehind { if (shade > 0) drawRect(Marigold, alpha = shade) }
            .then(if (selecting) Modifier.combinedClickable(onClick = actions.tap) else Modifier)
            .padding(horizontal = 12.dp, vertical = 2.dp),
        Arrangement.End,
    ) {
        BoxWithConstraints(contentAlignment = Alignment.TopEnd) {
            val limit = minOf(480.dp, maxWidth * .86f)
            // The picture decides the width and the caption wraps under it.
            val width = when {
                visuals.size > 1 -> Modifier.width(minOf(limit, 400.dp))
                place -> Modifier.width(minOf(limit, 320.dp))
                snippet != null -> Modifier.width(limit)
                asked != null -> Modifier.width(minOf(limit, 360.dp))
                visuals.size == 1 -> Modifier.width(pictureWidth(visuals[0], limit))
                else -> Modifier.widthIn(max = limit)
            }
            Box(
                Modifier.then(width).clip(noteShape)
                    .background(if (big || bare) Color.Transparent else c.note)
                    .then(if (selecting) Modifier else Modifier.press(null)).smooth(),
            ) {
                Column {
                    if (visuals.isNotEmpty()) Album(visuals, progress, removed) { f -> Modifier.press(f) }
                    if (place) PlaceCard(m, selecting, actions.tap, { actions.press(null) }) { Stamp(m, op, c.quietOnNote, null) }
                    if (!bare) {
                        // As wide as the widest part, so that the time can sit at the right edge.
                        Column((if (visuals.isEmpty() && !place && asked == null && snippet == null) Modifier.widthIn(min = if (list == null) 0.dp else minOf(limit, 260.dp)).width(IntrinsicSize.Max) else Modifier.fillMaxWidth()).padding(start = 11.dp, end = 11.dp, top = if (place) 0.dp else 7.dp, bottom = 7.dp)) {
                            val stamp = @Composable { Stamp(m, op, if (big) Color.White else c.quietOnNote, if (big) Scrim else null) }
                            val working = Speech.working[m.id]
                            // A sound with nothing under it has the time of the note on its own last line.
                            val ending = others.lastOrNull()?.takeIf { it.isAudio && it.id !in removed && m.body.isEmpty() && m.remind_at == null && m.pinned_at == null && m.edited_at == null && working == null }
                            for (f in others) {
                                val gone = f.id in removed
                                if (!f.isAudio || gone) {
                                    FileCard(f, op == null, progress[f.id], gone, Modifier.press(f)) { actions.saveFile(f) }
                                    continue
                                }
                                val note = progress[f.id]?.takeIf { it < 1 }?.let { "${(it * 100).toInt()}%" } ?: if (f.isMemo) "" else formatSize(f.size)
                                Box(Modifier.combinedClickable(onClick = { if (selecting) actions.tap() }, onLongClick = { actions.press(f) })) {
                                    Audio(f, !selecting, note, { if (!f.isMemo) FileName(f) }) { if (f === ending) stamp() }
                                }
                            }
                            val link = remember(m) { if (m.preview?.title.isNullOrEmpty()) null else onlyLink(m.body) }
                            if (asked != null) PollCard(asked, m, op == null, selecting, actions, stamp)
                            else if (list != null) Checks(list, m, selecting, actions.tap, { actions.press(null) }, actions.list, stamp)
                            else if (snippet != null) SnippetCard(snippet, m, selecting, actions.tap, { actions.press(null) }, actions.snippet, stamp)
                            else if (place) Unit // it is next to the title
                            else if (big) {
                                Text(m.body.trim(), Modifier.align(Alignment.End), fontSize = 46.sp, lineHeight = 54.sp)
                                Box(Modifier.align(Alignment.End)) { stamp() }
                            } else if (link != null) {
                                val uri = LocalUriHandler.current
                                val press = Modifier.combinedClickable(
                                    onClick = { if (selecting) actions.tap() else uri.openUri(link) },
                                    onLongClick = { actions.press(null) },
                                )
                                LinkCard(m.preview!!, link, press, stamp)
                            } else {
                                val last = parts.lastOrNull()
                                val long = { actions.press(null) }.takeUnless { selecting }
                                for (p in parts) when {
                                    p is Part.Block -> CodeBlock(p.text)
                                    p === last -> WithStamp((p as Part.Rich).text, long, stamp)
                                    else -> Body((p as Part.Rich).text, long)
                                }
                                if (working != null && m.body.isEmpty()) WithStamp(AnnotatedString("Transcribing…${if (working > 0) " ${(working * 100).toInt()}%" else ""}", SpanStyle(c.quietOnNote)), null, stamp)
                                else if (last !is Part.Rich && ending == null) Box(Modifier.align(Alignment.End).padding(top = 2.dp)) { stamp() }
                            }
                            if (op?.error != null) {
                                Text(op.error, color = c.danger, fontSize = 14.sp)
                                Row { Again(op, c.danger, actions) }
                            }
                        }
                    }
                }
                if (bare) {
                    Column(Modifier.align(Alignment.BottomEnd).padding(8.dp)) {
                        Stamp(m, op, Color.White, Scrim)
                        if (op?.error != null) Row { Again(op, Color.White, actions) }
                    }
                }
            }
        }
    }
}

/** What can be done about a note that was refused. */
@Composable
private fun Again(op: Op, color: Color, actions: BubbleActions) {
    @Composable
    fun Do(label: String, click: () -> Unit) = TextButton(click) { Text(label, color = color, fontWeight = FontWeight.SemiBold) }
    if (op.need > 0) return Do("Make space") { Repo.full.value = true }
    Do("Try again") { Repo.retry(op.id) }
    if (op.big && !PLAY) Do("See plans", actions.plans)
}

@Composable
private fun Body(text: AnnotatedString, long: (() -> Unit)?, onLayout: (TextLayoutResult) -> Unit = {}) {
    val haptic = LocalHapticFeedback.current
    // Links take every touch for themselves and would open after a long press too. This gets there first.
    val first = if (long == null || !text.hasLinkAnnotations(0, text.length)) Modifier else Modifier.pointerInput(long) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, PointerEventPass.Initial)
            try {
                withTimeout(viewConfiguration.longPressTimeoutMillis) { waitForUpOrCancellation(PointerEventPass.Initial) }
            } catch (_: PointerEventTimeoutCancellationException) {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                long()
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    event.changes.forEach { it.consume() }
                } while (event.changes.any { it.pressed })
            }
        }
    }
    Text(marked(text), first, LocalPalette.current.ink, fontSize = 16.sp, lineHeight = 22.sp, onTextLayout = onLayout)
}

/** Puts the time after the last word if it fits there, and under the text if it doesn't. */
@Composable
private fun WithStamp(text: AnnotatedString, long: (() -> Unit)?, stamp: @Composable () -> Unit) {
    val lines = remember { arrayOfNulls<TextLayoutResult>(1) }
    Layout({ Body(text, long) { lines[0] = it }; stamp() }, Modifier.fillMaxWidth(), object : MeasurePolicy {
        override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int) =
            measurables.sumOf { it.maxIntrinsicWidth(height) } + 12.dp.roundToPx()

        override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
            val b = measurables[0].measure(constraints.copy(minWidth = 0))
            val t = measurables[1].measure(constraints.copy(minWidth = 0, minHeight = 0))
            val end = lines[0]?.let { ceil(it.getLineRight(it.lineCount - 1)).toInt() } ?: b.width
            val inline = end + 12.dp.roundToPx() + t.width
            val fits = inline <= constraints.maxWidth
            val width = if (constraints.hasBoundedWidth) constraints.maxWidth else inline
            val height = if (fits) b.height else b.height + t.height
            return layout(width, height) {
                b.place(0, 0)
                t.place(width - t.width, height - t.height)
            }
        }
    })
}

@Composable
private fun LinkCard(p: Preview, url: String, press: Modifier, stamp: @Composable () -> Unit) {
    val c = LocalPalette.current
    Column(press) {
        Text(marked(p.title), color = c.link, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 22.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (p.description.isNotEmpty()) {
            Text(marked(p.description), Modifier.padding(top = 2.dp), c.ink, fontSize = 15.sp, lineHeight = 21.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.Bottom) {
            val site = remember(url) { Uri.parse(url).host.orEmpty().removePrefix("www.") }
            Text(site, Modifier.weight(1f), c.quietOnNote, fontSize = 13.sp, lineHeight = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            stamp()
        }
    }
}

@Composable
private fun CodeBlock(text: String) {
    val c = LocalPalette.current
    Text(
        marked(text),
        Modifier.padding(vertical = 4.dp).clip(RoundedCornerShape(5.dp)).background(c.noteCode).padding(horizontal = 10.dp, vertical = 8.dp),
        color = c.ink, fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 20.sp,
    )
}

@Composable
private fun Stamp(m: Message, op: Op?, color: Color, background: Color?) {
    val context = LocalContext.current
    val time = remember(m.created_at) { DateFormat.getTimeFormat(context).format(Date(m.created_at)) }
    val (icon, meaning) = when {
        op?.error != null -> Icons.alert to "Not saved"
        op != null -> Icons.clock to "Waiting to be saved"
        else -> Icons.check to "Saved"
    }
    Row(
        if (background == null) Modifier else Modifier.clip(CircleShape).background(background).padding(horizontal = 7.dp, vertical = 1.dp),
        Arrangement.spacedBy(4.dp),
        Alignment.CenterVertically,
    ) {
        if (m.pinned_at != null) Icon(Icons.tack.value, "Pinned", Modifier.size(14.dp), color)
        m.remind_at?.let { at ->
            Icon(Icons.bell.value, "Reminder", Modifier.size(14.dp), color)
            Text(remember(at, LocalToday.current) { reminderLabel(context, at) }, Modifier.padding(end = 4.dp), color, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1)
        }
        Text(if (m.edited_at != null) "edited $time" else time, color = color, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1)
        // Only a change is worth a look, not the ones that scroll by.
        val first = remember { icon }
        key(icon) { Icon(icon.value, meaning, arriving(still = icon === first).size(14.dp), if (op?.error != null) LocalPalette.current.danger else color) }
    }
}

private fun reminderLabel(context: Context, at: Long) =
    if (DateUtils.isToday(at)) DateFormat.getTimeFormat(context).format(Date(at))
    else DateUtils.formatDateTime(context, at, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH)

private fun ratio(f: FileInfo) = (f.width!!.toFloat() / f.height!!).coerceIn(.6f, 2.4f)
private fun pictureWidth(f: FileInfo, limit: Dp) = minOf(limit, 420.dp, 460.dp * ratio(f)).coerceAtMost(max(220, f.width!!).dp)

@Composable
private fun Album(files: List<FileInfo>, progress: Map<String, Float>, removed: Set<String>, press: @Composable (FileInfo) -> Modifier) {
    if (files.size == 1) return Picture(files[0], progress[files[0].id], files[0].id in removed, press(files[0]).fillMaxWidth().aspectRatio(ratio(files[0])), alone = true)
    val odd = files.size % 2
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (odd == 1) Picture(files[0], progress[files[0].id], files[0].id in removed, press(files[0]).fillMaxWidth().aspectRatio(2f))
        for (pair in files.drop(odd).chunked(2)) {
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                for (f in pair) Picture(f, progress[f.id], f.id in removed, press(f).weight(1f).aspectRatio(1f))
            }
        }
    }
}

@Composable
private fun Picture(f: FileInfo, part: Float?, removed: Boolean, modifier: Modifier, alone: Boolean = false) {
    // Until it was sent, the picture comes from this phone. It stays the source afterwards, so nothing flickers.
    val model = remember(f.id) { if (f.has_thumb || f.isVideo) thumbSource(f) else fileSource(f) }
    // The name is on the box, because a screen reader doesn't see the preview under a moving video.
    Box(modifier.semantics { contentDescription = f.name }, Alignment.Center) {
        blur(f.thumbhash)?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        AsyncImage(model, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        // The preview stays under it until it starts, or if it can't.
        var moving by remember { mutableStateOf(false) }
        val context = LocalContext.current
        val moves = f.movesAlone && (f.silent == true || alone && remember(f.id) { free(context, f) })
        val compressing by Repo.compressing.collectAsState()
        // Not while it's compressed, that needs the decoder and ends with another file.
        if (moves && !removed && compressing != f.id && !LocalCovered.current && ValueAnimator.areAnimatorsEnabled()) Moving(f) { moving = it }
        val ring = remember { mutableFloatStateOf(-1f) }
        if (part != null) ring.floatValue = part
        if (ring.floatValue >= 0) AnimatedVisibility(part != null, enter = fadeIn(), exit = fadeOut()) {
            val now by animateFloatAsState(ring.floatValue)
            Box(Modifier.size(50.dp).clip(CircleShape).background(Scrim), Alignment.Center) { Ring(now) }
        }
        if (part != null) Unit else if (removed) {
            Text(REMOVED, Modifier.padding(8.dp).clip(RoundedCornerShape(10.dp)).background(Scrim).padding(horizontal = 10.dp, vertical = 4.dp), Color.White, fontSize = 13.sp)
        } else if (f.isVideo && !moving) {
            Box(Modifier.size(50.dp).clip(CircleShape).background(Scrim), Alignment.Center) { Icon(Icons.play.value, "Video", tint = Color.White) }
        }
        f.duration?.takeIf { !(moving && f.silent == true) }?.let {
            Row(
                Modifier.align(Alignment.TopStart).padding(8.dp).clip(CircleShape).background(Scrim).padding(horizontal = 7.dp),
                Arrangement.spacedBy(4.dp),
                Alignment.CenterVertically,
            ) {
                Text(if (compressing == f.id) "Compressing" else formatDuration(it), color = Color.White, fontSize = 12.sp)
                if (moving) Icon(Icons.muted.value, "Muted", Modifier.size(14.dp), Color.White)
            }
        }
    }
}

/** The viewer or the editor is over the chat. Videos stop then, because a phone can only decode a few at once. */
val LocalCovered = compositionLocalOf { false }

/** Plays without a sound for as long as it's on the screen. */
@Composable
private fun Moving(f: FileInfo, started: (Boolean) -> Unit) {
    val context = LocalContext.current
    var file by remember { mutableStateOf<File?>(null) }
    LaunchedEffect(f.id, f.size) {
        delay(250) // not for those that only pass by
        file = try {
            fetched(context, f)
        } catch (e: IOException) {
            null
        } catch (e: ApiException) {
            null
        }
    }
    val uri = file?.let(Uri::fromFile) ?: return
    val player = looping(uri, started)
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds(), Alignment.Center) {
        // A video fills its view, so to be cut like a picture, the view is larger than what is seen of it.
        val scale = max(maxWidth / f.width!!.dp, maxHeight / f.height!!.dp)
        AndroidView({ TextureView(it).also(player::setVideoTextureView) }, Modifier.requiredSize((f.width * scale).dp, (f.height * scale).dp))
    }
}

/** Plays again and again without a sound, for as long as the app is open. */
@Composable
fun looping(uri: Uri, started: (Boolean) -> Unit): ExoPlayer {
    val context = LocalContext.current
    val player = remember {
        ExoPlayer.Builder(context, decoders(context)).build().apply {
            setMediaItem(MediaItem.fromUri(uri))
            repeatMode = Player.REPEAT_MODE_ONE
            volume = 0f
            addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() = started(true)
                override fun onPlayerError(error: PlaybackException) = started(false)
            })
            prepare()
        }
    }
    LifecycleResumeEffect(player) {
        player.play()
        onPauseOrDispose { player.pause() }
    }
    DisposableEffect(player) {
        onDispose {
            player.release()
            started(false)
        }
    }
    return player
}

@Composable
private fun Ring(part: Float) = Canvas(Modifier.size(34.dp).graphicsLayer()) {
    drawArc(Color.White.copy(alpha = .25f), 0f, 360f, false, style = Stroke(3.dp.toPx()))
    drawArc(Color.White, -90f, 360f * part, false, style = Stroke(3.dp.toPx()))
}

@Composable
private fun FileName(f: FileInfo) =
    Text(marked(f.name), color = LocalPalette.current.ink, fontWeight = FontWeight.Medium, fontSize = 16.sp, lineHeight = 20.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)

@Composable
private fun FileCard(f: FileInfo, sent: Boolean, part: Float?, removed: Boolean, press: Modifier, save: () -> Unit) {
    val c = LocalPalette.current
    Row(Modifier.fillMaxWidth().widthIn(min = 300.dp).then(press).padding(vertical = 4.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        Box(Modifier.size(46.dp).clip(RoundedCornerShape(10.dp)).background(Marigold), Alignment.Center) {
            val label = if (part != null && part < 1) "${(part * 100).toInt()}%" else f.name.substringAfterLast('.').take(4).lowercase()
            Text(label, color = OnMarigold, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
        Column(Modifier.weight(1f)) {
            FileName(f)
            Text(if (removed) REMOVED else formatSize(f.size), color = c.quietOnNote, fontSize = 13.sp)
        }
        if (sent && !removed) IconButton(save) { Icon(Icons.download.value, "Save ${f.name}", Modifier.size(20.dp), c.quietOnNote) }
    }
}
