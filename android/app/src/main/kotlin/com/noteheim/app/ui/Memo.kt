package com.noteheim.app.ui

import android.Manifest.permission.RECORD_AUDIO
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.noteheim.app.FileInfo
import com.noteheim.app.Recording
import com.noteheim.app.Repo
import com.noteheim.app.Speech
import com.noteheim.app.formatDuration
import com.noteheim.app.heights
import kotlinx.coroutines.delay
import kotlin.math.floor

private const val TAP = 300
private const val HINT = "Hold to record, or tap to record hands-free"

/** Recording in the text field: held until the finger is lifted, or hands-free. [keep] gets a memo that was interrupted. */
class Memo(private val context: Context, private val haptic: HapticFeedback, private val sent: () -> Unit, private val keep: (FileInfo) -> Unit) {
    var recording by mutableStateOf<Recording?>(null)
        private set
    var held by mutableStateOf(false)
        private set
    /** How far the finger is from where it started. */
    var slid by mutableStateOf(Offset.Zero)
    var deleting by mutableStateOf(false)
        private set
    private var wasPaused = false

    fun start(hold: Boolean): Boolean {
        Sound.stop()
        recording = try {
            Recording(context, ::interrupt)
        } catch (_: Exception) {
            say(context, "The microphone couldn't be used. Another app may be using it.")
            return false
        }
        held = hold
        slid = Offset.Zero
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        return true
    }

    fun lock() {
        held = false
        slid = Offset.Zero
        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
    }

    private fun over() = recording.also {
        recording = null
        held = false
        deleting = false
    }

    fun cancel() {
        over()?.cancel() ?: return
        haptic.performHapticFeedback(HapticFeedbackType.Reject)
    }

    fun finish() {
        val r = over() ?: return
        if (r.seconds < .5) {
            r.cancel()
            return say(context, HINT)
        }
        val f = r.stop() ?: return say(context, "Nothing was recorded")
        Speech.wrote(Repo.send("", listOf(f)), listOf(f))
        sent()
    }

    /** A call, or leaving the app. What was recorded waits in the text field. */
    fun interrupt() {
        over()?.stop()?.let(keep) ?: return
        say(context, "The recording has stopped. You can still send it.")
    }

    fun discard() {
        val r = recording ?: return
        if (r.seconds < 10) return cancel()
        wasPaused = r.paused
        r.pause(true)
        deleting = true
    }
    fun keepOn() {
        deleting = false
        recording?.pause(wasPaused)
    }
}

@Composable
fun rememberMemo(sent: () -> Unit, keep: (FileInfo) -> Unit): Memo {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val memo = remember { Memo(context, haptic, sent, keep) }
    val view = LocalView.current
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        memo.interrupt()
        Sound.stop()
    }
    memo.recording?.let { r ->
        LaunchedEffect(r) {
            while (true) {
                delay(50)
                r.tick()
            }
        }
        DisposableEffect(r) {
            view.keepScreenOn = true
            onDispose { view.keepScreenOn = false }
        }
        if (memo.deleting) Ask(Question("Delete this recording?", "Delete", run = memo::cancel), memo::keepOn)
    }
    DisposableEffect(memo) { onDispose(memo::interrupt) }
    return memo
}

/** Takes the place of the text field. */
@Composable
fun MemoBar(memo: Memo, r: Recording, modifier: Modifier) {
    val c = LocalPalette.current
    Row(modifier.background(c.bar).pointerInput(Unit) {}.height(48.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        if (memo.held) Box(Modifier.size(2.dp)) else IconButton(memo::discard) { Icon(Icons.trash.value, "Delete recording", tint = c.quiet) }
        val blink by rememberInfiniteTransition(label = "recording").animateFloat(1f, .3f, infiniteRepeatable(tween(1200), RepeatMode.Reverse), "dot")
        Box(Modifier.size(10.dp).graphicsLayer { alpha = if (r.paused) .4f else blink }.background(c.danger, CircleShape))
        Text(formatDuration(floor(r.seconds)), color = c.ink, fontSize = 16.sp)
        // Said once by a screen reader, not with every second.
        Box(Modifier.semantics { liveRegion = LiveRegionMode.Polite; contentDescription = if (r.paused) "Paused" else "Recording" })
        if (memo.held) {
            Row(Modifier.weight(1f).graphicsLayer {
                translationX = memo.slid.x / 2
                alpha = (1 + memo.slid.x / 110.dp.toPx()).coerceIn(0f, 1f)
            }, Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
                Icon(Icons.back.value, null, Modifier.size(16.dp), c.quiet)
                Text("Slide to cancel", color = c.quiet, fontSize = 16.sp, maxLines = 1)
            }
        } else {
            Canvas(Modifier.weight(1f).height(28.dp)) {
                val shown = heights(r.levels.takeLast(60), r.top)
                bars(List(60 - shown.size) { 0f } + shown, c.quiet)
            }
            IconButton({ r.pause(!r.paused) }) { Icon((if (r.paused) Icons.mic else Icons.pause).value, if (r.paused) "Continue recording" else "Pause recording", tint = c.quiet) }
        }
    }
}

@Composable
fun MemoButton(memo: Memo) {
    val c = LocalPalette.current
    val context = LocalContext.current
    val ask = rememberLauncherForActivityResult(RequestPermission()) { say(context, if (it) HINT else "Allow the microphone for Noteheim in the phone's settings") }
    val allowed = { context.checkSelfPermission(RECORD_AUDIO) == PERMISSION_GRANTED }
    val on = memo.recording != null
    Box(contentAlignment = Alignment.Center) {
        if (memo.held) Column(
            // Above the button, without making the row any higher.
            Modifier.align(Alignment.TopCenter).layout { m, _ ->
                val p = m.measure(Constraints())
                layout(0, 0) { p.place(-p.width / 2, -p.height - 20.dp.roundToPx() + (memo.slid.y / 4).toInt()) }
            }.alpha(if (memo.slid.x < 0) 0f else 1f).shadow(4.dp, CircleShape).background(c.bar, CircleShape).padding(12.dp, 14.dp),
            Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally,
        ) {
            Icon(Icons.lock.value, null, Modifier.size(20.dp), c.quiet)
            Icon(Icons.older.value, null, Modifier.size(16.dp), c.quiet)
        }
        Box(
            Modifier.size(48.dp)
                // Sliding left from here would go back otherwise.
                .systemGestureExclusion()
                // Fingers are handled here. What is left for clickable are keyboards and screen readers.
                .pointerInput(memo) {
                    awaitEachGesture {
                        val down = awaitFirstDown(false, PointerEventPass.Initial)
                        down.consume()
                        val begun = memo.recording != null
                        if (!begun) {
                            if (!allowed()) return@awaitEachGesture ask.launch(RECORD_AUDIO)
                            if (!memo.start(hold = true)) return@awaitEachGesture
                        }
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val finger = event.changes.firstOrNull { it.id == down.id } ?: break
                            val taken = finger.isConsumed // by the system, which also looks like lifting it
                            finger.consume()
                            if (taken) break
                            if (!finger.pressed) {
                                if (begun) memo.finish()
                                else if (memo.held) if (finger.uptimeMillis - down.uptimeMillis < TAP) memo.lock() else memo.finish()
                                break
                            }
                            if (!memo.held) continue
                            // Only one direction counts, the one it moved more to.
                            val x = minOf(0f, finger.position.x - down.position.x)
                            val y = minOf(0f, finger.position.y - down.position.y)
                            memo.slid = if (x < y) Offset(x, 0f) else Offset(0f, y)
                            if (memo.slid.x < -110.dp.toPx()) memo.cancel() else if (memo.slid.y < -80.dp.toPx()) memo.lock()
                        }
                        if (memo.held) memo.lock() // the system took the finger away
                    }
                }
                .drawBehind { memo.recording?.takeIf { memo.held }?.loud?.let { drawCircle(Marigold.copy(alpha = .35f), 32.dp.toPx() + 14.dp.toPx() * it, center + memo.slid) } }
                .graphicsLayer {
                    translationX = memo.slid.x
                    translationY = memo.slid.y
                    scaleX = if (memo.held) 1.4f else 1f
                    scaleY = scaleX
                }
                .clip(CircleShape)
                .background(if (on) Marigold else Color.Transparent)
                .clickable(role = Role.Button) { if (on) memo.finish() else if (allowed()) memo.start(hold = false) else ask.launch(RECORD_AUDIO) },
            Alignment.Center,
        ) {
            val send = on && !memo.held
            Icon((if (send) Icons.send else Icons.mic).value, if (send) "Send recording" else "Record a voice memo", tint = if (on) OnMarigold else c.quiet)
        }
    }
}
