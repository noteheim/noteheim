package com.noteheim.app.ui

import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.Layout
import android.text.Selection
import android.text.SpanWatcher
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.TextWatcher
import android.text.style.LeadingMarginSpan
import android.text.style.LineBackgroundSpan
import android.text.style.LineHeightSpan
import android.text.style.MetricAffectingSpan
import android.text.style.ReplacementSpan
import android.text.style.UpdateLayout
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.compose.ui.graphics.toArgb
import com.noteheim.app.Change
import com.noteheim.app.Draw
import com.noteheim.app.Drawing
import com.noteheim.app.Mark
import com.noteheim.app.Written
import com.noteheim.app.cells
import com.noteheim.app.changes
import com.noteheim.app.eraseCell
import com.noteheim.app.inText
import com.noteheim.app.indent
import com.noteheim.app.isAddress
import com.noteheim.app.lineEnd
import com.noteheim.app.lineStart
import com.noteheim.app.link
import com.noteheim.app.newline
import com.noteheim.app.safeLink
import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** Everything that this field draws, so that it can be found again. [shown] marks are where the cursor is. */
private interface Drawn {
    val mark: Mark
    val shown: Boolean
}

/** Colors and sizes. */
internal class Pen(c: Palette, val density: Float, val size: Float) {
    val ink = c.ink.toArgb()
    val quiet = c.quiet.toArgb()
    val link = c.link.toArgb()
    val code = c.field.toArgb()
    val line = c.quiet.copy(alpha = .35f).toArgb()
    val box = c.quietOnNote.toArgb()
    val head = c.ink.copy(alpha = .05f).toArgb()
    val marigold = Marigold.toArgb()
    val onMarigold = OnMarigold.toArgb()
    val step = (26 * density).roundToInt()
    val pad = (9 * density).roundToInt()
}

private const val SPACING = 1.3f
private val SIZES = floatArrayOf(1.4f, 1.22f, 1.08f, 1f, 1f, 1f)

/** Letters that pen different. */
private class Letters(override val mark: Mark, override val shown: Boolean, val pen: Pen) : MetricAffectingSpan(), Drawn {
    override fun updateMeasureState(p: TextPaint) {
        when (mark.kind) {
            Draw.Bold -> weight(p, 600)
            Draw.Heading -> {
                p.textSize = pen.size * SIZES[mark.level - 1]
                weight(p, 600)
            }
            Draw.Italic -> p.typeface = Typeface.create(p.typeface ?: Typeface.DEFAULT, p.typeface?.weight ?: 400, true)
            Draw.Code, Draw.Listing -> {
                p.typeface = Typeface.MONOSPACE
                p.textSize *= .86f
            }
            // Without a width, but it's still there for the cursor and the keyboard.
            Draw.Hidden -> if (!shown) p.textSize = .1f
            else -> {}
        }
    }

    private fun weight(p: TextPaint, w: Int) {
        p.typeface = Typeface.create(p.typeface ?: Typeface.DEFAULT, w, p.typeface?.isItalic == true)
    }

    override fun updateDrawState(p: TextPaint) {
        updateMeasureState(p)
        when (mark.kind) {
            Draw.Struck -> p.isStrikeThruText = true
            // It's as high as the line, and in a table that would cover the lines around the cell.
            Draw.Code -> if (mark.level == 0) p.bgColor = pen.code
            Draw.Quoted, Draw.Quiet -> p.color = pen.quiet
            Draw.Link -> {
                p.color = pen.link
                p.isUnderlineText = true
            }
            Draw.Hidden, Draw.Empty -> {
                p.color = if (shown) pen.quiet else Color.TRANSPARENT
                p.isUnderlineText = false
            }
            else -> {}
        }
    }
}

/** What is next to a line. */
private open class Lines(override val mark: Mark, override val shown: Boolean, val pen: Pen) : LeadingMarginSpan, UpdateLayout, Drawn {
    private val before get() = (mark.level - 1) * pen.step

    override fun getLeadingMargin(first: Boolean) = when (mark.kind) {
        Draw.Item -> if (first && shown) before else mark.level * pen.step
        Draw.Under -> mark.level * pen.step
        Draw.Quote -> (17 * pen.density).roundToInt()
        Draw.Listing -> (14 * pen.density).roundToInt()
        else -> 0
    }

    override fun drawLeadingMargin(c: Canvas, p: Paint, x: Int, dir: Int, top: Int, baseline: Int, bottom: Int, text: CharSequence, start: Int, end: Int, first: Boolean, layout: Layout) {
        val (color, style, width) = Triple(p.color, p.style, p.strokeWidth)
        val d = pen.density
        if (mark.kind == Draw.Quote) {
            p.style = Paint.Style.FILL
            p.color = pen.marigold
            c.drawRect(x.toFloat(), top.toFloat(), x + 3 * d, bottom.toFloat(), p)
        } else if (mark.kind == Draw.Item && first && !shown) {
            val left = (x + before).toFloat()
            if (mark.info.startsWith('[')) {
                val middle = baseline - pen.size * .36f
                val r = RectF(left + d, middle - 9 * d, left + 19 * d, middle + 9 * d)
                val done = mark.info[1] != ' '
                p.style = if (done) Paint.Style.FILL else Paint.Style.STROKE
                p.strokeWidth = 2 * d
                p.color = if (done) pen.marigold else pen.box
                c.drawRoundRect(r, 5 * d, 5 * d, p)
                if (done) {
                    p.style = Paint.Style.STROKE
                    p.color = pen.onMarigold
                    c.drawPath(Path().apply {
                        moveTo(r.left + 4 * d, middle)
                        lineTo(r.left + 7.7f * d, middle + 3.700f * d)
                        lineTo(r.left + 14.500f * d, middle - 4 * d)
                    }, p)
                }
            } else {
                p.style = Paint.Style.FILL
                p.color = pen.quiet
                c.drawText(mark.info, left + if (mark.info == "•") 5 * d else 0f, baseline.toFloat(), p)
            }
        }
        p.color = color
        p.style = style
        p.strokeWidth = width
    }
}

/** What is behind a line. All of these are looked at for every line that is drawn, so nothing else is one of them. */
private class Back(mark: Mark, shown: Boolean, pen: Pen) : Lines(mark, shown, pen), LineBackgroundSpan {
    override fun drawBackground(c: Canvas, p: Paint, left: Int, right: Int, top: Int, baseline: Int, bottom: Int, text: CharSequence, start: Int, end: Int, number: Int) {
        val color = p.color
        val d = pen.density
        if (mark.kind == Draw.Listing) {
            p.color = pen.code
            // Lines that are too long go on in the next one, which has no corners.
            val at = (text as Spanned).getSpanStart(this)
            val r = 10 * d
            val above = if (mark.info.startsWith("first") && start == at) 0f else r
            val under = if (mark.info.endsWith("last") && end >= lineEnd(text, at)) 0f else r
            c.save()
            c.clipRect(left, top, right, bottom)
            c.drawRoundRect(left.toFloat() + mark.level * pen.step, top - above, right.toFloat(), bottom + under, r, r, p)
            c.restore()
        } else if (mark.kind == Draw.Rule && !shown) {
            p.color = pen.line
            val middle = (top + bottom) / 2f
            c.drawRect(left.toFloat(), middle, right.toFloat(), middle + d, p)
        }
        p.color = color
    }
}

/** An empty line between two blocks. It's lower than others, unless the cursor is in it. */
private class Gap(override val mark: Mark, override val shown: Boolean) : LineHeightSpan, UpdateLayout, Drawn {
    override fun chooseHeight(text: CharSequence, start: Int, end: Int, top: Int, height: Int, fm: Paint.FontMetricsInt) {
        if (shown) return
        if (mark.level == 2) {
            fm.ascent += ((fm.ascent - fm.descent) * .3f).roundToInt()
            fm.top = fm.ascent
            return
        }
        fm.ascent = ((fm.ascent - fm.descent) * if (mark.level == 1) .7f else .45f).roundToInt()
        fm.top = fm.ascent
        fm.descent = 0
        fm.bottom = 0
    }
}

/** A row of a table with lines around its cells. [edges] are where they are, and the first row [head]s it. Without any it's the hidden line under that one. */
private data class Row(override val mark: Mark, val edges: List<Int>, val head: Boolean, val pen: Pen) : LineBackgroundSpan, LineHeightSpan, UpdateLayout, Drawn {
    override val shown get() = false
    override fun chooseHeight(text: CharSequence, start: Int, end: Int, top: Int, height: Int, fm: Paint.FontMetricsInt) {
        if (edges.isEmpty()) {
            fm.top = 0
            fm.ascent = 0
            fm.descent = 0
            fm.bottom = 0
            return
        }
        // The space between lines is under each of them, except for the last one. The same has to be above.
        val more = ((fm.descent - fm.ascent) * (SPACING - 1) / (2 - SPACING)).roundToInt()
        fm.ascent -= more
        fm.top = fm.ascent
        if (end == text.length) fm.descent += more
        fm.bottom = fm.descent
    }

    override fun drawBackground(c: Canvas, p: Paint, left: Int, right: Int, top: Int, baseline: Int, bottom: Int, text: CharSequence, start: Int, end: Int, number: Int) {
        if (edges.isEmpty()) return
        val color = p.color
        val d = pen.density
        val (a, b) = left + edges.first().toFloat() to left + edges.last().toFloat()
        if (head) {
            p.color = pen.head
            c.drawRect(a, top.toFloat(), b, bottom.toFloat(), p)
        }
        p.color = pen.line
        if (head) c.drawRect(a, top.toFloat(), b, top + d, p)
        c.drawRect(a, bottom - d, b, bottom.toFloat(), p)
        for (x in edges) c.drawRect(left + x.toFloat(), top.toFloat(), left + x + d, bottom.toFloat(), p)
        p.color = color
    }
}

/** A pipe between two cells, which is as wide as it has to be for the next one to start where its column does. Without a table around it, because that would be too wide, it's a line. */
private data class Pipe(override val mark: Mark, val width: Int, val visible: Boolean, val pen: Pen) : ReplacementSpan(), Drawn {
    override val shown get() = false
    override fun getSize(p: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        if (fm != null) p.getFontMetricsInt(fm)
        return width
    }

    override fun draw(c: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, p: Paint) {
        if (!visible) return
        val color = p.color
        p.color = pen.line
        c.drawRect(x + width / 2f, top.toFloat(), x + width / 2f + pen.density, bottom.toFloat(), p)
        p.color = color
    }
}

/** Only says where a table is. */
private class Table(override val mark: Mark) : Drawn {
    override val shown get() = false
}

private class Placed(val what: Any, val from: Int, val to: Int, val flags: Int)

/** Only for copying: a text that gets its spans one by one sorts all of them again every time. */
private class Ready(text: String, val all: List<Placed>) : Spanned, CharSequence by text {
    private val by = all.associateByTo(IdentityHashMap()) { it.what }
    override fun getSpanStart(what: Any?) = by[what]?.from ?: -1
    override fun getSpanEnd(what: Any?) = by[what]?.to ?: -1
    override fun getSpanFlags(what: Any?) = by[what]?.flags ?: 0
    override fun nextSpanTransition(from: Int, to: Int, type: Class<*>?) = to

    @Suppress("UNCHECKED_CAST")
    override fun <T> getSpans(from: Int, to: Int, type: Class<T>?) = Array(all.size) { all[it].what } as Array<T>
}

private val PARTS = setOf(Draw.Heading, Draw.Bold, Draw.Italic, Draw.Struck, Draw.Code, Draw.Link, Draw.Quoted, Draw.Quiet, Draw.Hidden, Draw.Empty)

private fun span(m: Mark, shown: Boolean, pen: Pen): Drawn = when (m.kind) {
    in PARTS -> Letters(m, shown, pen)
    Draw.Table -> Table(m)
    Draw.Gap -> Gap(m, shown)
    Draw.Listing, Draw.Rule -> Back(m, shown, pen)
    else -> Lines(m, shown, pen)
}

private fun place(m: Mark, shown: Boolean, pen: Pen): List<Placed> {
    val d = span(m, shown, pen)
    // The order matters: the line of a quote is outside, its color is under all others, and marks are above everything.
    val rank = when (m.kind) {
        Draw.Quote, Draw.Quoted, Draw.Heading, Draw.Listing -> 3
        Draw.Hidden, Draw.Empty -> 1
        else -> 2
    }
    val flags = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE or (rank shl Spanned.SPAN_PRIORITY_SHIFT)
    return listOfNotNull(Placed(d, m.from, m.to, flags), if (m.kind == Draw.Listing) Placed(Letters(m, false, pen), m.from, m.to, flags) else null)
}

/**
 * After every letter, a normal one says about each span behind it that it moved, and the layout answers by laying out its line again, up to the end of the text.
 * Lines that only moved are still right, so this one is quiet about them. The cursor is a span too, and others have to know where it is.
 */
internal class Moving(all: Spanned) : SpannableStringBuilder(all) {
    /** From when the change is done until everybody would be told what moved. */
    private var quiet = false
    private var changing = 0

    /** Everybody knows about the new text now. */
    fun done() {
        quiet = changing > 0
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T> getSpans(from: Int, to: Int, type: Class<T>?): Array<T> =
        if (quiet && type == SpanWatcher::class.java) NOBODY as Array<T> else super.getSpans(from, to, type)

    override fun replace(start: Int, end: Int, new: CharSequence?, from: Int, to: Int): SpannableStringBuilder {
        val cursor = arrayOf(Selection.SELECTION_START, Selection.SELECTION_END).map { it to getSpanStart(it) }
        changing++
        try {
            super.replace(start, end, new, from, to)
        } finally {
            changing--
        }
        if (!quiet) return this
        quiet = false
        for ((what, old) in cursor) {
            val now = getSpanStart(what)
            if (old >= 0 && now >= 0 && now != old) for (w in getSpans(0, length, SpanWatcher::class.java)) w.onSpanChanged(this, what, old, old, now, now)
        }
        return this
    }

    private companion object { val NOBODY = emptyArray<SpanWatcher>() }
}

/** A text with everything that is drawn in it, which takes a while when it's long. It can be made on any thread. */
class Prepared(val text: String, val palette: Palette, screen: DisplayMetrics) {
    internal val pen = Pen(palette, screen.density, TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 17f, screen))
    internal val written = Written()
    internal val spans = Moving(Ready(text, written.all(text).marks.flatMap { place(it, false, pen) }.sortedBy { it.from }))
}

/** So long that nobody looks at its marks. */
private const val SELECTED = 2000

/**
 * The text of a snippet, which is drawn while somebody writes it. Marks are only shown where the cursor is, like in web/src/lib/editor.ts.
 * It isn't a field of Compose, because those lay out the whole text again after every letter, and this one only its line.
 */
@SuppressLint("ViewConstructor")
class Field(context: Context, first: Prepared, private val changed: (String) -> Unit, private val moved: (Int, Int) -> Unit, private val visit: (String) -> Unit) : EditText(context) {
    val palette = first.palette
    private val pen = first.pen
    private var written = first.written

    /** The marks that are shown. */
    private val open = HashSet<Drawn>()
    private var ready = false
    private var filling = false
    private var room = 0

    /** While a finger is down nothing moves. */
    private var held = false

    /** What the last change was, and whether it came from the keyboard. */
    private var at = 0
    private var removed = 0
    private var added = 0
    private var last = ' '
    private var own = false

    init {
        background = null
        (18 * pen.density).roundToInt().let { setPadding(it, it / 2, it, 2 * it) }
        gravity = android.view.Gravity.TOP
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
        imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        setTextSize(TypedValue.COMPLEX_UNIT_PX, pen.size)
        setTextColor(pen.ink)
        setHintTextColor(pen.quiet)
        hint = "Write something longer. Markdown works here."
        highlightColor = palette.link.copy(alpha = .3f).toArgb()
        textCursorDrawable = GradientDrawable().apply {
            setColor(pen.link)
            setSize((2 * pen.density).roundToInt(), 0)
        }
        includeFontPadding = false
        setLineSpacing(0f, SPACING)
        // The text is kept by the snippet. The state of a screen has only space for a short one.
        isSaveEnabled = false
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
        setEditableFactory(object : Editable.Factory() {
            override fun newEditable(source: CharSequence) = source as? Editable ?: super.newEditable(source)
        })
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {
                last = if (count == 1) s[start] else ' '
            }

            override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {
                at = start
                removed = before
                added = count
            }

            override fun afterTextChanged(s: Editable) {
                after(s)
                (s as? Moving)?.done()
            }
        })
        // Backspace, no matter which keyboard it comes from.
        filters = arrayOf(InputFilter { _, a, b, all, from, to ->
            val erased = if (own || filling || a != b || selectionStart != selectionEnd || to != selectionEnd) null else eraseCell(all.toString(), to)
            if (erased == null) return@InputFilter null
            if (erased.from < erased.to) post { change { _, _, _ -> erased } }
            all.subSequence(from, to).toString()
        })
        ready = true
        fill(first)
    }

    private fun fill(all: Prepared) {
        open.clear()
        written = all.written
        tables(all.spans, 0, all.spans.length)
        filling = true
        setText(all.spans, BufferType.EDITABLE)
        filling = false
    }

    private fun touched(m: Mark): Boolean {
        val s = selectionStart
        val e = selectionEnd
        // Selecting the text around a gap doesn't change it.
        return m.a >= 0 && isFocused && s >= 0 && (m.kind != Draw.Gap || s == e) && abs(e - s) < SELECTED && minOf(s, e) <= m.b && max(s, e) >= m.a
    }

    private fun put(s: Spannable, m: Mark, shown: Boolean) {
        for (p in place(m, shown, pen)) {
            s.setSpan(p.what, p.from, p.to, p.flags)
            if (shown && p.what is Drawn) open += p.what
        }
    }

    /** What is already right stays, because every change lays out its line again. */
    private fun draw(s: Spannable, d: Drawing) {
        val wanted = d.marks.associateWithTo(LinkedHashMap()) { touched(it) }
        for (old in s.getSpans(d.from, d.to, Drawn::class.java)) {
            if (old is Pipe || old is Row) continue
            val from = s.getSpanStart(old)
            val now = old.mark + (from - old.mark.from)
            if (from < d.from || s.getSpanEnd(old) > d.to) continue
            if (s.getSpanEnd(old) == now.to && wanted[now] == old.shown) continue
            s.removeSpan(old)
            open -= old
        }
        val left = HashSet<Mark>()
        for (old in s.getSpans(d.from, d.to, Drawn::class.java)) if (old !is Pipe && old !is Row) left += old.mark + (s.getSpanStart(old) - old.mark.from)
        for ((m, shown) in wanted) if (m !in left) put(s, m, shown)
        tables(s, d.from, d.to)
    }

    /** The widths of the columns come from what is in them. */
    private fun tables(s: Spannable, from: Int, to: Int) {
        val wanted = LinkedHashSet<Drawn>()
        for (t in s.getSpans(from, to, Table::class.java)) {
            val start = s.getSpanStart(t)
            val lines = s.subSequence(start, s.getSpanEnd(t)).toString().split("\n")
            var next = start
            val places = lines.map { l -> next.also { next += l.length + 1 } }
            val grid = lines.map(::cells)
            val aligned = grid[1].map { r -> lines[1].substring(r).trim().let { if (!it.endsWith(':')) 0f else if (it.startsWith(':')) .5f else 1f } }
            val widths = grid.mapIndexed { y, row ->
                if (y == 1) emptyList() else row.map { r -> if (r.isEmpty()) 0 else Layout.getDesiredWidth(s, places[y] + r.first, places[y] + r.last + 1, paint).roundToInt() + 1 }
            }
            val columns = List(grid[0].size) { x -> widths.maxOf { it.getOrNull(x) ?: 0 } }
            val edges = columns.runningFold(0) { sum, w -> sum + w + 2 * pen.pad }
            val fits = room == 0 || edges.last() < room
            for (y in lines.indices) {
                val m = Mark(Draw.Table, places[y], minOf(places[y] + lines[y].length + 1, s.length))
                if (y == 1) {
                    wanted += Row(m, emptyList(), false, pen)
                    continue
                }
                if (fits) wanted += Row(m, edges, y == 0, pen)
                var end = 0
                var rest = 0
                for ((x, r) in grid[y].withIndex()) {
                    val free = (columns.getOrNull(x) ?: break) - widths[y][x]
                    val before = (free * (aligned.getOrNull(x) ?: 0f)).roundToInt()
                    val width = if (fits) rest + before + if (x == 0) pen.pad else 2 * pen.pad else pen.pad
                    if (r.first > end) wanted += Pipe(Mark(Draw.Table, places[y] + end, places[y] + r.first), width, !fits, pen)
                    rest = free - before
                    end = r.last + 1
                }
                if (end < lines[y].length) wanted += Pipe(Mark(Draw.Table, places[y] + end, places[y] + lines[y].length), if (fits) rest + pen.pad else pen.pad, !fits, pen)
            }
        }
        for (old in s.getSpans(from, to, Drawn::class.java)) {
            if (old !is Pipe && old !is Row) continue
            val start = s.getSpanStart(old)
            val now = old.mark + (start - old.mark.from)
            val same: Drawn = if (old is Pipe) old.copy(mark = now) else (old as Row).copy(mark = now)
            if (s.getSpanEnd(old) == now.to && wanted.remove(same)) continue
            if (start >= from && s.getSpanEnd(old) <= to) s.removeSpan(old)
        }
        for (d in wanted) s.setSpan(d, d.mark.from, d.mark.to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun after(s: Editable) {
        if (filling || !ready) return
        val typed = !own
        val (start, old, new) = Triple(at, removed, added)
        draw(s, written.edit(s, start, old, new))
        if (typed) {
            // Enter goes on with a list.
            if (old == 0 && new == 1 && s[start] == '\n') newline(s.toString().removeRange(start, start + 1), start)?.let {
                own = true
                if (it.from == start) s.insert(start + 1, it.text.drop(1)) else {
                    s.delete(start, start + 1)
                    s.replace(it.from, it.to, it.text)
                }
                Selection.setSelection(s, it.start)
                own = false
            }
            // Backspace takes a sign away at once, because it looks like one letter.
            if (old == 1 && new == 0 && last in " \t") lineStart(s, start).let { line ->
                val sign = ITEM.matchEntire(s.subSequence(line, start)) ?: return@let
                own = true
                s.delete(line + sign.groupValues[1].length, start)
                own = false
            }
        }
        if (typed) changed(s.toString())
    }

    override fun onSelectionChanged(start: Int, end: Int) {
        super.onSelectionChanged(start, end)
        if (ready) {
            if (start == end && hop(start)) return
            before = start
            moved(start, end)
            reveal()
        }
    }

    /** Where the cursor was. */
    private var before = 0

    /** The line under the head of a table can't be seen, so the cursor doesn't stay in it. */
    private fun hop(at: Int): Boolean {
        val s = text ?: return false
        val row = s.getSpans(at, at, Row::class.java).find { it.edges.isEmpty() && lineStart(s, at) == s.getSpanStart(it) } ?: return false
        val start = s.getSpanStart(row)
        val end = lineEnd(s, at)
        if (before > end || end == s.length) setSelection(lineStart(s, start - 1).let { it + inText(s.substring(it, start - 1), start) })
        else setSelection(end + 1 + inText(s.substring(end + 1, lineEnd(s, end + 1)), 0))
        return true
    }

    override fun onFocusChanged(focused: Boolean, direction: Int, previous: Rect?) {
        super.onFocusChanged(focused, direction, previous)
        reveal()
    }

    /** Shows the marks where the cursor is now. */
    private fun reveal() {
        if (!ready || held) return
        val s = text ?: return
        val swap = ArrayList<Drawn>()
        fun now(d: Drawn) = d.mark + (s.getSpanStart(d) - d.mark.from)
        open.removeIf { s.getSpanStart(it) < 0 }
        for (d in open) if (!touched(now(d))) swap += d
        val from = minOf(selectionStart, selectionEnd)
        val to = max(selectionStart, selectionEnd)
        if (isFocused && from >= 0 && to - from < SELECTED) {
            val r = written.around(from, to, s.length)
            for (d in s.getSpans(r.first, r.last, Drawn::class.java)) if (!d.shown && d.mark.a >= 0 && touched(now(d))) swap += d
        }
        val places = swap.map { now(it) }
        swap.forEachIndexed { i, d ->
            s.removeSpan(d)
            open -= d
            put(s, places[i], !d.shown)
        }
        // A column may be wider or narrower now.
        val tables = places.flatMapTo(HashSet()) { s.getSpans(it.from, it.from, Table::class.java).asList() }
        for (t in tables) tables(s, s.getSpanStart(t), minOf(s.getSpanEnd(t) + 1, s.length))
    }

    /** Before it knows how wide it is, it would lay out the whole text for nothing. */
    override fun onPreDraw() = width == 0 || super.onPreDraw()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val inside = w - totalPaddingLeft - totalPaddingRight
        if (inside == room) return
        room = inside
        post { text?.let { tables(it, 0, it.length) } }
    }

    /** What was drawn last. */
    private val near = Rect()
    private val seen = Rect()
    private val scrolled = ViewTreeObserver.OnScrollChangedListener { if (getLocalVisibleRect(seen) && !near.contains(seen)) invalidate() }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnScrollChangedListener(scrolled)
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnScrollChangedListener(scrolled)
        super.onDetachedFromWindow()
    }

    /** The field is as high as its text, and Android would draw all of it. This is only what can be seen, and a screen around it for the fingers. */
    override fun onDraw(c: Canvas) {
        if (getLocalVisibleRect(near)) {
            near.inset(0, -resources.displayMetrics.heightPixels)
            near.union(0, near.top, width, near.bottom)
        } else near.set(0, 0, width, 0)
        c.save()
        c.clipRect(near)
        super.onDraw(c)
        c.restore()
    }

    /* ---------- Fingers and keys ---------- */

    /** What a finger is on: the sign of a task, or a link that is drawn as one. */
    private fun under(e: MotionEvent): Drawn? {
        val s = text ?: return null
        val l = layout ?: return null
        val x = e.x - totalPaddingLeft
        val y = (e.y - totalPaddingTop).toInt()
        if (y < 0 || y > l.height) return null
        val line = l.getLineForVertical(y)
        val start = l.getLineStart(line)
        val spans = { a: Int, b: Int -> s.getSpans(a, b, Drawn::class.java).filter { !it.shown } }
        spans(start, start + 1).find { it is Lines && it.mark.info.startsWith('[') && s.getSpanStart(it) == start && x in (it.mark.level - 1) * pen.step - pen.pad.toFloat()..(it.mark.level * pen.step).toFloat() }?.let { return it }
        if (x < l.getLineLeft(line) || x > l.getLineRight(line)) return null
        val at = l.getOffsetForHorizontal(line, x)
        return spans(at, at).find { it.mark.kind == Draw.Link && !touched(it.mark + (s.getSpanStart(it) - it.mark.from)) }
    }

    private var pressed: Drawn? = null
    private var x = 0f
    private var y = 0f

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val s = text ?: return super.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            pressed = under(e)
            x = e.x
            y = e.y
            held = true
        }
        val up = e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL
        val d = pressed
        if (d != null) {
            if (!up) return true
            pressed = null
            held = false
            val slop = ViewConfiguration.get(context).scaledTouchSlop
            if (e.actionMasked == MotionEvent.ACTION_UP && abs(e.x - x) < slop && abs(e.y - y) < slop) performClick(d, s)
            return true
        }
        return super.onTouchEvent(e).also {
            if (up) {
                held = false
                val cursor = selectionStart
                if (cursor == selectionEnd && cursor >= 0 && s.getSpans(cursor, cursor, Row::class.java).any()) lineStart(s, cursor).let { setSelection(it + inText(s.substring(it, lineEnd(s, cursor)), cursor - it)) }
                reveal()
            }
        }
    }

    private fun performClick(d: Drawn, s: Editable) {
        if (d.mark.kind == Draw.Link) {
            safeLink(d.mark.info)?.let(visit)
            return
        }
        val at = s.indexOf('[', s.getSpanStart(d)) + 1
        if (at > 0) check(at)
    }

    /** Ticks a task, whose letter between the brackets is at [at]. */
    fun check(at: Int) {
        val s = text ?: return
        if (s.getOrNull(at - 1) == '[' && s.getOrNull(at + 1) == ']') s.replace(at, at + 1, if (s[at] == ' ') "x" else " ")
    }

    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        if (code == KeyEvent.KEYCODE_TAB && !e.isCtrlPressed && !e.isAltPressed && change { a, f, t -> indent(a, f, t, e.isShiftPressed) }) return true
        return super.onKeyDown(code, e)
    }

    /** A link pasted over some words belongs to them, and of everything else only the text is pasted. */
    override fun onTextContextMenuItem(id: Int): Boolean {
        if (id != android.R.id.paste) return super.onTextContextMenuItem(id)
        val url = context.getSystemService(ClipboardManager::class.java).primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.trim()?.toString().orEmpty()
        val chosen = text!!.substring(minOf(selectionStart, selectionEnd).coerceAtLeast(0), max(selectionStart, selectionEnd).coerceAtLeast(0))
        if (isAddress(url) && chosen.isNotBlank() && '\n' !in chosen && !isAddress(chosen)) return change { a, f, t -> link(a, f, t, url) }
        return super.onTextContextMenuItem(android.R.id.pasteAsPlainText)
    }

    /** What the buttons do. */
    fun change(f: (all: String, from: Int, to: Int) -> Change?): Boolean {
        val s = text ?: return false
        val c = f(s.toString(), minOf(selectionStart, selectionEnd).coerceAtLeast(0), max(selectionStart, selectionEnd).coerceAtLeast(0)) ?: return false
        own = true
        if (c.from != c.to || c.text.isNotEmpty()) s.replace(c.from, c.to, c.text)
        own = false
        setSelection(c.start, c.end)
        changed(s.toString())
        return true
    }

    /** Changes from somewhere else. The cursor stays in its line. */
    fun absorb(next: String) {
        val s = text ?: return
        val all = changes(s.toString(), next)
        own = true
        if (all.size > 100) {
            val cursor = minOf(selectionStart.coerceAtLeast(0), next.length)
            fill(Prepared(next, palette, resources.displayMetrics))
            setSelection(cursor)
        } else for (c in all.asReversed()) s.replace(c.from, c.to, c.text)
        own = false
    }

    /** Before the field goes away, because then the keyboard would stay. */
    fun hide() {
        context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(windowToken, 0)
        // Otherwise the next field gets the cursor.
        clearFocus()
    }

    fun show(cursor: IntRange) {
        setSelection(cursor.first.coerceIn(0, length()), cursor.last.coerceIn(0, length()))
        post {
            requestFocus()
            context.getSystemService(InputMethodManager::class.java).showSoftInput(this, 0)
        }
    }
}

private val ITEM = Regex("""([ \t>]*)(?:[-*+]|[0-9]{1,9}[.)])(?: \[[ xX]])?""")
