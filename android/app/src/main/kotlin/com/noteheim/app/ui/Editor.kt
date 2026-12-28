package com.noteheim.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noteheim.app.Area
import com.noteheim.app.Decoded
import com.noteheim.app.Drawn
import com.noteheim.app.Edits
import com.noteheim.app.Repo
import com.noteheim.app.Sheet
import com.noteheim.app.Staged
import com.noteheim.app.decode
import com.noteheim.app.reach
import com.noteheim.app.textAt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

enum class Change(val label: String) { Crop("Crop"), Brush("Brush"), Letters("Text") }

private val COLORS = listOf(
    "Red" to 0xFFE5352D, "Yellow" to 0xFFF6B21B, "Green" to 0xFF2FA84F, "Blue" to 0xFF2A7DE1,
    "Purple" to 0xFF8E44AD, "Pink" to 0xFFFF6FA5, "White" to 0xFFFFFFFF, "Black" to 0xFF111517,
).map { (name, c) -> name to c.toInt() }

/** Crop, turn, paint and write on a photo that waits in the text field. The web app has the same in web/src/ui/Editor.svelte. */
class PhotoEditor(val staged: Staged) {
    var edits by mutableStateOf(staged.edits ?: Edits())
        private set
    private val past = mutableStateListOf<Edits>()
    val changed get() = past.isNotEmpty() || before != null
    var tool by mutableStateOf(Change.Crop)
        private set
    var color by mutableIntStateOf(COLORS[0].second)
        private set
    var brush by mutableFloatStateOf(.25f)
    var letters by mutableFloatStateOf(.3f)
        private set

    /** The text that is being written or moved. */
    var picked by mutableIntStateOf(-1)
        private set

    /** Small enough to be drawn again for every move of a finger. */
    var picture by mutableStateOf<Decoded?>(null)
    val sheet get() = picture?.let { Sheet(it.width.toFloat(), it.height.toFloat()) }

    private var before by mutableStateOf<Edits?>(null)

    /** Until [settle], all changes are one step of the undo. */
    fun change(next: Edits) {
        if (before == null) before = edits
        edits = next
    }

    fun settle() {
        before?.let { if (it != edits) past += it }
        before = null
    }

    fun undo() {
        settle()
        edits = past.removeLastOrNull() ?: return
        picked = -1
    }

    fun open(t: Change) {
        drop()
        tool = t
    }

    private fun relabel(now: Drawn) = change(edits.copy(items = edits.items.toMutableList().also { it[picked] = now }))

    /** An empty text can't be seen, so it isn't kept. */
    fun drop() {
        settle()
        if (picked >= 0 && edits.items.getOrNull(picked)?.text?.isBlank() == true) edits = edits.copy(items = edits.items.filterIndexed { i, _ -> i != picked })
        picked = -1
    }

    private fun largest() = sheet!!.cropped(edits).let { max(it.w, it.h) }

    private fun write(x: Float, y: Float, text: String) {
        change(edits.copy(items = edits.items + Drawn(color, largest() * (.02f + letters / 6), listOf(x, y), text, -edits.angle)))
        picked = edits.items.lastIndex
    }

    fun typed(text: String) {
        val s = sheet ?: return
        if (picked >= 0) return relabel(edits.items[picked].copy(text = text))
        val (x, y) = s.cropped(edits).let { s.toPicture(edits, it.x + it.w / 2, it.y + it.h / 2) }
        write(x, y, text)
    }

    fun paintWith(c: Int) {
        color = c
        if (picked >= 0) relabel(edits.items[picked].copy(color = c)).also { settle() }
    }

    fun resize(part: Float) {
        letters = part
        if (picked >= 0) relabel(edits.items[picked].copy(size = largest() * (.02f + part / 6)))
    }

    /* ---------- Fingers. All places are in the picture. ---------- */

    fun begin(x: Float, y: Float) = change(edits.copy(items = edits.items + Drawn(color, largest() * (.002f + brush / 18), listOf(x, y))))
    fun draw(x: Float, y: Float) = edits.items.last().let { change(edits.copy(items = edits.items.dropLast(1) + it.copy(points = it.points + x + y))) }

    /** True if there is a text under the finger, which can be moved then. */
    fun pick(x: Float, y: Float, extra: Float): Boolean {
        val under = textAt(edits.items, x, y, extra)
        if (under < 0) return false
        if (under != picked) {
            val removed = picked in 0..<under && edits.items[picked].text!!.isBlank()
            drop()
            picked = if (removed) under - 1 else under
        }
        color = edits.items[picked].color
        return true
    }

    fun move(x: Float, y: Float) = edits.items[picked].let { relabel(it.copy(points = listOf(it.points[0] + x, it.points[1] + y))) }

    /** A tap next to all texts ends the writing, or starts a new one. True if there is something to write now. */
    fun tap(x: Float, y: Float): Boolean {
        if (picked >= 0) return false.also { drop() }
        write(x, y, "")
        return true
    }
}

/** How the picture is on the screen: its middle is at [left], [top]. */
private class View(val scale: Float, val left: Float, val top: Float, val crop: Area) {
    val frame = Rect(Offset(left + crop.x * scale, top + crop.y * scale), Size(crop.w * scale, crop.h * scale))
}

private fun PhotoEditor.view(size: Size, margin: Float): View? {
    val s = sheet ?: return null
    val crop = s.cropped(edits)
    // All of the picture for the crop, and only what will be left of it for the rest.
    val shown = if (tool != Change.Crop) crop else {
        val (sin, cos) = Pair(abs(sin(edits.angle)), abs(cos(edits.angle)))
        val (w, h) = Pair(s.width * cos + s.height * sin, s.width * sin + s.height * cos)
        Area(-w / 2, -h / 2, w, h)
    }
    val scale = min((size.width - 2 * margin) / shown.w, (size.height - 2 * margin) / shown.h).coerceAtLeast(.001f)
    return View(scale, size.width / 2 - (shown.x + shown.w / 2) * scale, size.height / 2 - (shown.y + shown.h / 2) * scale, crop)
}

@Composable
fun EditorScreen(editor: PhotoEditor, done: () -> Unit, close: () -> Unit) {
    var ask by remember { mutableStateOf<Question?>(null) }
    var failed by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalFocusManager.current
    fun cancel() {
        editor.drop()
        if (editor.changed) ask = Question("Discard the changes to this photo?", "Discard", run = close) else close()
    }
    LaunchedEffect(editor) {
        if (editor.picture == null) try {
            editor.picture = withContext(Dispatchers.IO) { decode(Repo.original((editor.staged.original ?: editor.staged.source!!).id), 2048) }
        } catch (_: java.io.IOException) {
            failed = true
        }
    }
    BackHandler { if (editor.picked >= 0) editor.drop() else cancel() }
    LightBars()
    Column(Modifier.fillMaxSize().background(Color(0xFF14191B)).pointerInput(Unit) {}) {
        Column(Modifier.weight(1f).background(Color(0xFF0B0E0F))) {
            Row(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)).padding(horizontal = 4.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Word("Cancel", Color.White, true, ::cancel)
                IconButton(editor::undo, enabled = editor.changed) { Icon(Icons.undo.value, "Undo", tint = Color.White.copy(alpha = if (editor.changed) 1f else .35f)) }
                Word("Done", Marigold, editor.picture != null) {
                    editor.drop()
                    done()
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) {
                if (failed) Text("This photo can't be edited here.", color = Color.White)
                else Stage(editor) { if (it) focus.requestFocus() else keyboard.clearFocus() }
            }
        }
        Column(
            Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)).smooth().padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            key(editor.tool) { Box(arriving(), Alignment.Center) { if (editor.tool == Change.Crop) Turning(editor) else Drawing(editor, focus) } }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (t in Change.entries) {
                    val color = if (editor.tool == t) Marigold else Color(0xFF98A5AA)
                    Column(
                        Modifier.selectable(editor.tool == t, role = Role.Tab) { editor.open(t) }.widthIn(min = 84.dp).padding(vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Icon(when (t) { Change.Crop -> Icons.crop; Change.Brush -> Icons.brush; Change.Letters -> Icons.letters }.value, null, Modifier.size(22.dp), color)
                        Text(t.label, color = color, fontSize = 13.sp)
                    }
                }
            }
        }
    }
    ask?.let { Ask(it) { ask = null } }
}

@Composable
private fun Word(text: String, color: Color, enabled: Boolean, click: () -> Unit) =
    TextButton(click, enabled = enabled) { Text(text, color = color.copy(alpha = if (enabled) 1f else .35f), fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }

@Composable
private fun Range(value: Float, range: ClosedFloatingPointRange<Float>, label: String, shown: String, modifier: Modifier, change: (Float) -> Unit, settle: () -> Unit = {}) {
    val slider = remember { SliderState(value, 0, range) }
    SideEffect { slider.value = value }
    Slider(
        slider, change,
        modifier.semantics {
            contentDescription = label
            stateDescription = shown
        },
        onValueChangeFinished = settle,
        colors = SliderDefaults.colors(thumbColor = Marigold, activeTrackColor = Marigold, inactiveTrackColor = Color(0xFF3A4448)),
    )
}

@Composable
private fun Turning(editor: PhotoEditor) = Row(Modifier.widthIn(max = 620.dp).heightIn(min = 52.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
    val e = editor.edits
    fun once(next: Edits) {
        editor.change(next)
        editor.settle()
    }
    IconButton({ once(e.turned()) }) { Icon(Icons.rotate.value, "Rotate", tint = Color.White) }
    val degrees = if (e.tilt % 1 == 0f) "${e.tilt.toInt()}°" else "${e.tilt}°"
    // In half degrees, like on the web.
    Range(e.tilt, -45f..45f, "Straighten", degrees, Modifier.weight(1f), { editor.change(editor.edits.copy(tilt = (it * 2).roundToInt() / 2f)) }, editor::settle)
    Text(degrees, Modifier.width(48.dp), Color.White, fontSize = 15.sp, textAlign = TextAlign.End)
    Word("Reset", Color.White, e.turns != 0 || e.tilt != 0f || e.crop != null) { once(Edits(items = e.items)) }
}

@Composable
private fun Drawing(editor: PhotoEditor, focus: FocusRequester) = Column(Modifier.widthIn(max = 620.dp), Arrangement.spacedBy(4.dp), Alignment.CenterHorizontally) {
    if (editor.tool == Change.Letters) {
        val text = editor.edits.items.getOrNull(editor.picked)?.text.orEmpty()
        val field = remember { TextFieldState(text) }
        LaunchedEffect(text) { if (field.text.toString() != text) field.setTextAndPlaceCursorAtEnd(text) }
        BasicTextField(
            field,
            Modifier.fillMaxWidth().background(Color(0xFF252D30), RoundedCornerShape(10.dp)).heightIn(max = 96.dp).padding(horizontal = 12.dp, vertical = 10.dp)
                .focusRequester(focus).semantics { contentDescription = "Text" },
            // Only for what somebody types, and not for the line above.
            inputTransformation = { asCharSequence().toString().let { if (it != originalText.toString()) editor.typed(it) } },
            textStyle = LocalTextStyle.current.merge(color = Color.White, fontSize = 16.sp),
            keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences),
            cursorBrush = SolidColor(Marigold),
            decorator = {
                if (field.text.isEmpty()) Text(if (editor.picked >= 0) "Write the text" else "Tap the photo to add text", color = Color(0xFF98A5AA), fontSize = 16.sp)
                it()
            },
        )
    }
    Row {
        for ((name, c) in COLORS) Box(
            Modifier.size(38.dp, 42.dp).selectable(editor.color == c, role = Role.RadioButton) { editor.paintWith(c) }.semantics { contentDescription = name },
            Alignment.Center,
        ) {
            if (editor.color == c) Box(Modifier.size(30.dp).border(2.dp, Color.White, CircleShape))
            Box(Modifier.size(22.dp).background(Color(c), CircleShape).border(1.dp, Color.White.copy(alpha = .35f), CircleShape))
        }
    }
    val slider = Modifier.widthIn(max = 320.dp)
    if (editor.tool == Change.Brush) Range(editor.brush, 0f..1f, "Thickness", "${(editor.brush * 100).toInt()}%", slider, { editor.brush = it })
    else Range(editor.letters, 0f..1f, "Size", "${(editor.letters * 100).toInt()}%", slider, editor::resize, editor::settle)
}

/** A swipe from the edge of the screen is the way back in Android, so the crop starts further in. */
private val MARGIN = 32.dp

/** [write]: whether the keyboard is needed now. */
@Composable
private fun Stage(editor: PhotoEditor, write: (Boolean) -> Unit) = Canvas(
    Modifier.fillMaxSize().clipToBounds().semantics { contentDescription = "The photo" }.pointerInput(editor) {
        val margin = MARGIN.toPx()
        val near = 24.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            val space = Size(size.width.toFloat(), size.height.toFloat())
            val view = editor.view(space, margin) ?: return@awaitEachGesture
            val sheet = editor.sheet!!
            fun place(o: Offset) = sheet.toPicture(editor.edits, (o.x - view.left) / view.scale, (o.y - view.top) / view.scale)
            /** What a move does, from where the finger was to where it is. */
            var move: (Offset, Offset) -> Unit = { _, _ -> }
            var end: () -> Unit = editor::settle
            val (x, y) = place(down.position)
            when (editor.tool) {
                Change.Crop -> {
                    val f = view.frame
                    val at = down.position
                    if (!f.inflate(near).contains(at)) return@awaitEachGesture
                    fun edge(a: Float, from: Float, to: Float) = if (min(abs(a - from), abs(a - to)) > near) 0 else if (abs(a - from) < abs(a - to)) -1 else 1
                    val left = edge(at.x, f.left, f.right)
                    val top = edge(at.y, f.top, f.bottom)
                    val least = minOf(40.dp.toPx() / view.scale, view.crop.w, view.crop.h)
                    move = { _, now ->
                        val by = (now - at) / view.scale
                        editor.change(editor.edits.copy(crop = sheet.dragged(editor.edits, view.crop, left, top, by.x, by.y, least)))
                    }
                }
                Change.Brush -> {
                    editor.begin(x, y)
                    move = { _, now -> place(now).let { (a, b) -> editor.draw(a, b) } }
                }
                Change.Letters -> if (editor.pick(x, y, 10.dp.toPx() / view.scale)) {
                    write(true)
                    move = { was, now ->
                        val (a, b) = place(was)
                        val (c, d) = place(now)
                        editor.move(c - a, d - b)
                    }
                } else end = { write(editor.tap(x, y)) } // a new text and its first words are one step
            }
            while (true) {
                val change = awaitPointerEvent().changes.find { it.id == down.id } ?: break
                change.consume()
                if (!change.pressed) break
                if (change.position != change.previousPosition) move(change.previousPosition, change.position)
            }
            end()
        }
    },
) {
    val view = editor.view(size, MARGIN.toPx()) ?: return@Canvas
    val picture = editor.picture!!.bitmap
    val sheet = editor.sheet!!
    fun paint() = withTransform({
        translate(view.left, view.top)
        scale(view.scale, view.scale, Offset.Zero)
    }) { sheet.paint(drawContext.canvas.nativeCanvas, picture, editor.edits) }
    if (editor.tool == Change.Crop) {
        paint()
        frame(view.frame)
    } else view.frame.run { clipRect(left, top, right, bottom) { paint() } }
    val label = editor.edits.items.getOrNull(editor.picked)?.takeIf { it.text != null } ?: return@Canvas
    val (w, h) = reach(label)
    val (x, y) = sheet.fromPicture(editor.edits, label.points[0], label.points[1])
    val half = Offset(w * view.scale + 8.dp.toPx(), h * view.scale + 4.dp.toPx())
    withTransform({
        translate(view.left + x * view.scale, view.top + y * view.scale)
        rotate(Math.toDegrees((label.angle + editor.edits.angle).toDouble()).toFloat(), Offset.Zero)
    }) {
        val dashes = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx()))
        for ((color, line) in listOf(Color.Black.copy(alpha = .55f) to 3.dp, Color.White to 1.5.dp)) drawRect(color, -half, Size(half.x * 2, half.y * 2), style = Stroke(line.toPx(), pathEffect = dashes))
    }
}

/** What is cut off is dark. */
private fun DrawScope.frame(f: Rect) {
    clipRect(f.left, f.top, f.right, f.bottom, ClipOp.Difference) { drawRect(Color(0x9E0B0E0F)) }
    for (i in 1..2) {
        val (x, y) = Pair(f.left + f.width * i / 3, f.top + f.height * i / 3)
        drawLine(Color(0x55FFFFFF), Offset(x, f.top), Offset(x, f.bottom), 1.dp.toPx())
        drawLine(Color(0x55FFFFFF), Offset(f.left, y), Offset(f.right, y), 1.dp.toPx())
    }
    drawRect(Color.White, f.topLeft, f.size, style = Stroke(1.5.dp.toPx()))
    val (long, thick) = Pair(20.dp.toPx(), 4.dp.toPx())
    for ((x, inward) in listOf(f.left to 1, f.right to -1)) for ((y, down) in listOf(f.top to 1, f.bottom to -1)) {
        drawLine(Color.White, Offset(x - inward * thick / 2, y), Offset(x + inward * long, y), thick)
        drawLine(Color.White, Offset(x, y - down * thick / 2), Offset(x, y + down * long), thick)
    }
}
