package com.noteheim.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withRotation
import androidx.core.graphics.withSave
import kotlinx.serialization.Serializable
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin

/*
 * Changes to a photo before it's sent. The web app has the same in web/src/lib/edit.ts.
 *
 * What is drawn on it is in pixels of the original picture, from its top left corner, so it turns with the picture. The
 * crop is in the same pixels, but as the turned picture is seen, from the middle of the picture.
 */

@Serializable
data class Area(val x: Float, val y: Float, val w: Float, val h: Float)

/** A line through [points], or a [text] around the only one. */
@Serializable
data class Drawn(
    val color: Int,
    /** The thickness, or the height of a line of text. */
    val size: Float,
    /** Each x is followed by its y. */
    val points: List<Float>,
    val text: String? = null,
    /** Of a text, in radians. It is upright for whoever writes it, also on a turned picture. */
    val angle: Float = 0f,
)

@Serializable
data class Edits(
    /** Quarter turns to the right. */
    val turns: Int = 0,
    /** In degrees, up to 45 to either side. */
    val tilt: Float = 0f,
    /** Null: all of it. */
    val crop: Area? = null,
    val items: List<Drawn> = emptyList(),
) {
    val angle get() = ((turns * 90 + tilt) * PI / 180).toFloat()

    /** A quarter to the right, and the crop stays on the same part of the picture. */
    fun turned() = copy(turns = (turns + 1) % 4, crop = crop?.let { Area(-(it.y + it.h), it.x, it.h, it.w) })
}

/** iPhones can't show anything larger than 4096 × 4096. */
private const val LARGEST = 4096f

private fun turn(x: Float, y: Float, a: Float) = Pair(x * cos(a) - y * sin(a), x * sin(a) + y * cos(a))

/** The size of a picture, and where things are in it. */
data class Sheet(val width: Float, val height: Float) {
    /** From the turned picture to the pixels of the original. */
    fun toPicture(e: Edits, x: Float, y: Float) = turn(x, y, -e.angle).let { (a, b) -> Pair(a + width / 2, b + height / 2) }
    fun fromPicture(e: Edits, x: Float, y: Float) = turn(x - width / 2, y - height / 2, e.angle)

    /** The part to keep. A tilted picture has empty corners, so it shrinks to the middle until there are none in it. */
    fun cropped(e: Edits): Area {
        val (w, h) = if (e.turns % 2 == 1) Pair(height, width) else Pair(width, height)
        val box = e.crop ?: Area(-w / 2, -h / 2, w, h)
        val s = corners(box).fold(1f) { s, (x, y) ->
            val (a, b) = turn(x, y, -e.angle)
            minOf(s, width / 2 / abs(a), height / 2 / abs(b))
        }
        return Area(box.x * s, box.y * s, box.w * s, box.h * s)
    }

    private fun corners(a: Area) = listOf(Pair(a.x, a.y), Pair(a.x + a.w, a.y), Pair(a.x, a.y + a.h), Pair(a.x + a.w, a.y + a.h))

    /** As far from one crop to another as the picture reaches. */
    private fun towards(e: Edits, from: Area, to: Area): Area {
        var t = 1f
        fun limit(a: Float, b: Float, half: Float) {
            if (abs(b) > half && b != a) t = min(t, max(0f, (sign(b) * half - a) / (b - a)))
        }
        for ((start, end) in corners(from).zip(corners(to))) {
            val a = turn(start.first, start.second, -e.angle)
            val b = turn(end.first, end.second, -e.angle)
            limit(a.first, b.first, width / 2)
            limit(a.second, b.second, height / 2)
        }
        fun at(a: Float, b: Float) = a + (b - a) * t
        return Area(at(from.x, to.x), at(from.y, to.y), at(from.w, to.w), at(from.h, to.h))
    }

    /** Moves the edges of the crop: -1 is the left or the top one, 1 the other, and 0 with 0 all of it. It never gets smaller than [least]. */
    fun dragged(e: Edits, from: Area, left: Int, top: Int, dx: Float, dy: Float, least: Float): Area {
        val all = left == 0 && top == 0
        fun one(at: Float, size: Float, edge: Int, by: Float): Pair<Float, Float> {
            val room = max(0f, size - least)
            return when {
                all -> Pair(at + by, size)
                edge < 0 -> Pair(at + min(by, room), size - min(by, room))
                edge > 0 -> Pair(at, size + max(by, -room))
                else -> Pair(at, size)
            }
        }
        // One direction after the other, so it can slide along an edge of the picture.
        val (x, w) = one(from.x, from.w, left, dx)
        val sideways = towards(e, from, from.copy(x = x, w = w))
        val (y, h) = one(from.y, from.h, top, dy)
        return towards(e, sideways, sideways.copy(y = y, h = h))
    }

    /** Draws the turned picture around the point 0, 0. */
    fun paint(c: Canvas, picture: Bitmap, e: Edits) = c.withRotation(Math.toDegrees(e.angle.toDouble()).toFloat()) {
        val whole = RectF(0f, 0f, this@Sheet.width, this@Sheet.height)
        translate(-whole.centerX(), -whole.centerY())
        drawBitmap(picture, null, whole, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        for (i in e.items) if (i.text == null) drawPath(line(i.points), Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = i.color
            style = Paint.Style.STROKE
            strokeWidth = i.size
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }) else withSave {
            translate(i.points[0], i.points[1])
            rotate(Math.toDegrees(i.angle.toDouble()).toFloat())
            val p = letters(i)
            val lines = i.text.split("\n")
            lines.forEachIndexed { n, t -> drawText(t, 0f, (n - (lines.size - 1) / 2f) * i.size - (p.ascent() + p.descent()) / 2, p) }
        }
    }

    /** Whoever calls this handles pictures that are too big for the memory. */
    fun render(file: File, e: Edits, clear: Boolean, to: File) {
        val box = cropped(e)
        val scale = min(1f, LARGEST / max(box.w, box.h))
        val picture = decode(file, (max(width, height) * scale).roundToInt()).bitmap
        val result = createBitmap(max(1, (box.w * scale).roundToInt()), max(1, (box.h * scale).roundToInt()))
        val c = Canvas(result)
        c.scale(result.width / box.w, result.height / box.h)
        c.translate(-box.x, -box.y)
        paint(c, picture, e)
        to.outputStream().use { result.compress(if (clear) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 95, it) }
    }
}

private fun letters(i: Drawn) = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
    color = i.color
    textSize = i.size / 1.2f
    typeface = Typeface.create(Typeface.DEFAULT, 600, false)
    textAlign = Paint.Align.CENTER
}

/** Through the middle between two points, with the points pulling, so it has no corners. */
private fun line(points: List<Float>) = Path().apply {
    moveTo(points[0], points[1])
    if (points.size == 2) lineTo(points[0] + .01f, points[1]) // a dot
    for (n in 2 until points.size step 2) {
        val (a, b) = Pair(points[n], points[n + 1])
        quadTo(a, b, (a + (points.getOrNull(n + 2) ?: a)) / 2, (b + (points.getOrNull(n + 3) ?: b)) / 2)
    }
}

/** Half of the width and height of a text. */
fun reach(i: Drawn): Pair<Float, Float> {
    val p = letters(i)
    val lines = i.text!!.split("\n")
    return Pair(max(i.size, lines.maxOf(p::measureText)) / 2, lines.size * i.size / 2)
}

/** The text under a point, the topmost one. [extra]: a finger isn't exact. */
fun textAt(items: List<Drawn>, x: Float, y: Float, extra: Float) = items.indexOfLast { i ->
    if (i.text == null) return@indexOfLast false
    val (a, b) = turn(x - i.points[0], y - i.points[1], -i.angle)
    val (w, h) = reach(i)
    abs(a) <= w + extra && abs(b) <= h + extra
}
