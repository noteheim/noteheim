package com.noteheim.app

import com.noteheim.app.ui.address
import com.noteheim.app.ui.trimLink
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.node.BlockQuote
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Heading
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.ListBlock
import org.commonmark.node.Node
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.ThematicBreak
import org.commonmark.node.Text as Words

/* What is drawn in a snippet while somebody writes it, like in web/src/lib/editor.ts. The field for it is in ui/Field.kt. */

enum class Draw {
    /** Parts of a line. */
    Bold, Italic, Struck, Code, Link, Quoted, Quiet,

    /** Marks. One of them takes no space, and the other one leaves its place empty. */
    Hidden, Empty,

    /** Whole lines: [Mark.info] of an item is its sign, and [Under] are its other lines. */
    Heading, Item, Under, Quote, Listing, Rule,

    /** An empty line. Above a heading its level is 1, and 2 is the name of a language, which gets some space above. */
    Gap,

    /** All lines of it. */
    Table,
}

/** The text between [from] and [to]. While the cursor is between [a] and [b], marks are shown. [level] is how deep it is, or how large. */
data class Mark(val kind: Draw, val from: Int, val to: Int, val a: Int = -1, val b: Int = -1, val info: String = "", val level: Int = 0) {
    operator fun plus(n: Int) = if (n == 0) this else copy(from = from + n, to = to + n, a = if (a < 0) a else a + n, b = if (a < 0) b else b + n)
}

private val SIGN = Regex("""([-*+]|[0-9]{1,9}[.)])(?:([ \t]+)(\[[ xX]][ \t])?|$)""", RegexOption.MULTILINE)
private val HEADING = Regex("""^ {0,3}#{1,6}(?:[ \t]|$)""")
private const val ESCAPED = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~"

private class Walk(val text: String) {
    val all = ArrayList<Mark>()

    /** The lines that start with the sign of an item. */
    private val signed = HashSet<Int>()

    fun start(at: Int) = lineStart(text, at)
    private fun end(at: Int) = lineEnd(text, at)

    /** The parser counts up to three spaces before it. */
    private fun sign(at: Int): Int {
        var i = at
        while (i < text.length && text[i] in " \t") i++
        return i
    }
    private val Node.end get() = sourceSpans.last().let { it.inputIndex + it.length }
    private fun add(kind: Draw, from: Int, to: Int, a: Int = -1, b: Int = -1, info: String = "", level: Int = 0) {
        if (from < to) all += Mark(kind, from, to, a, b, info, level)
    }

    /** With its end, so that an empty one can have it too. */
    private fun line(kind: Draw, at: Int, a: Int = -1, b: Int = -1, info: String = "", level: Int = 0) =
        add(kind, start(at), minOf(end(at) + 1, text.length), a, b, info, level)

    fun block(n: Node, depth: Int = 0, quoted: Boolean = false) {
        if (n.sourceSpans.isEmpty()) return
        when (n) {
            is ListBlock -> for (item in n.children()) item(item, depth + 1, quoted)
            is BlockQuote -> {
                for (s in n.sourceSpans) {
                    val at = sign(s.inputIndex)
                    if (!quoted) line(Draw.Quote, at)
                    if (text.getOrNull(at) == '>') add(Draw.Hidden, at, if (text.getOrNull(at + 1) == ' ') at + 2 else at + 1, start(at), end(at))
                }
                if (!quoted) add(Draw.Quoted, n.at, n.end)
                for (c in n.children()) block(c, depth, true)
            }
            else -> {
                if (depth > 0) for (s in n.sourceSpans) if (start(s.inputIndex) !in signed) {
                    var from = s.inputIndex
                    while (from > 0 && text[from - 1] in " \t") from--
                    line(Draw.Under, s.inputIndex, level = depth)
                    add(Draw.Hidden, from, s.inputIndex, from, s.inputIndex - 1)
                }
                leaf(n, depth, quoted)
            }
        }
    }

    private fun leaf(n: Node, depth: Int, quoted: Boolean) {
        val at = sign(n.at)
        val end = end(at)
        when (n) {
            // A line under some text and the start of a list look the same until the first letter is there, and the text would jump.
            is Heading -> if (text.getOrNull(at) == '#') {
                line(Draw.Heading, at, level = n.level)
                add(Draw.Hidden, at, n.firstChild?.sourceSpans?.firstOrNull()?.inputIndex ?: end, start(at), end)
                n.lastChild?.takeIf { it.sourceSpans.isNotEmpty() }?.let { add(Draw.Hidden, it.end, end, start(at), end) }
            }
            is ThematicBreak -> {
                line(Draw.Rule, at, start(at), end)
                add(Draw.Empty, at, end, start(at), end)
            }
            is FencedCodeBlock -> {
                val spans = n.sourceSpans
                val last = n.end
                spans.forEachIndexed { i, s -> line(Draw.Listing, s.inputIndex, info = edges(i, spans.size), level = depth) }
                var name = at
                while (text.getOrNull(name) == text[at]) name++
                add(if (name == end) Draw.Empty else Draw.Hidden, at, name, at, last)
                add(Draw.Quiet, name, end)
                val close = spans.last().inputIndex
                // The lines of the marks are only the space around the code.
                if (name == end) line(Draw.Gap, at, at, last) else line(Draw.Gap, at, level = 2)
                if (spans.size > 1 && n.closingFenceLength != null) {
                    add(Draw.Empty, close, last, at, last)
                    line(Draw.Gap, close, at, last)
                }
            }
            is IndentedCodeBlock -> n.sourceSpans.forEachIndexed { i, s -> line(Draw.Listing, s.inputIndex, info = edges(i, n.sourceSpans.size), level = depth) }
            is LinkReferenceDefinition -> add(Draw.Quiet, at, n.end)
            is TableBlock -> {
                if (depth == 0 && !quoted) {
                    add(Draw.Table, start(at), n.end)
                    add(Draw.Bold, start(at), end)
                    n.sourceSpans.getOrNull(1)?.let { add(Draw.Hidden, start(it.inputIndex), end(it.inputIndex)) }
                }
                fun cells(p: Node): Unit = p.children().forEach { if (it is TableCell) inline(it) else cells(it) }
                cells(n)
            }
        }
        inline(n)
    }

    /** Empty lines, except for those in code. [next] is the line after this text. */
    fun gaps(next: String) {
        val code = all.filter { it.kind == Draw.Listing }.mapTo(HashSet()) { it.from }
        var at = 0
        while (at < text.length) {
            val end = end(at)
            if (sign(at) >= end && at !in code) {
                val under = if (end + 1 < text.length) text.substring(end + 1, end(end + 1)) else next
                line(Draw.Gap, at, at, end, level = if (HEADING.containsMatchIn(under)) 1 else 0)
            }
            at = end + 1
        }
    }

    private fun edges(i: Int, lines: Int) = (if (i == 0) "first" else "") + if (i == lines - 1) "last" else ""

    private fun item(n: Node, depth: Int, quoted: Boolean) {
        if (n.sourceSpans.isEmpty()) return
        val at = sign(n.at)
        val sign = SIGN.matchAt(text, at)
        if (sign != null) {
            val to = at + sign.value.length
            var from = at
            while (from > 0 && text[from - 1] in " \t") from--
            // One step back from the text, and it's there again.
            if (signed.add(start(at)) && sign.groups[2] != null) {
                val box = sign.groupValues[3].trim()
                line(Draw.Item, at, from, to - 1, box.ifEmpty { sign.groupValues[1].let { if (it in "-*+") "•" else it } }, depth)
                add(Draw.Hidden, from, to, from, to - 1)
            }
        }
        for (c in n.children()) block(c, depth, quoted)
    }

    private fun inline(parent: Node, linked: Boolean = false) {
        for (n in parent.children()) {
            if (n.sourceSpans.isEmpty()) continue
            val at = n.at
            val end = n.end
            when (n) {
                is StrongEmphasis -> marked(n, Draw.Bold)
                is Emphasis -> marked(n, Draw.Italic)
                is Strikethrough -> marked(n, Draw.Struck)
                is Code -> {
                    var ticks = 0
                    while (text[at + ticks] == '`') ticks++
                    add(Draw.Code, at, end, level = if (generateSequence(n.parent) { it.parent }.any { it is TableCell }) 1 else 0)
                    add(Draw.Hidden, at, at + ticks, at, end)
                    add(Draw.Hidden, end - ticks, end, at, end)
                }
                is Link, is Image -> {
                    val url = if (n is Link) n.destination else (n as Image).destination
                    val last = n.lastChild?.takeIf { it.sourceSpans.isNotEmpty() }?.end
                    // Only with its address: where another one is defined may be far away.
                    if (last != null && (text.startsWith("](", last) || text[at] == '<')) marked(n, Draw.Link, url)
                    else if (last == null) add(Draw.Link, at, end, info = url)
                }
                is Words -> if (n.sourceSpans.size == 1) {
                    val raw = text.substring(at, end)
                    if (!linked) for (m in address.each(raw)) {
                        val url = trimLink(raw.substring(m))
                        add(Draw.Link, at + m.first, at + m.first + url.length, info = if (url.startsWith("www.")) "https://$url" else url)
                    }
                    if (n.literal.length < raw.length) {
                        var i = raw.indexOf('\\')
                        while (i in 0 until raw.lastIndex) {
                            if (raw[i + 1] in ESCAPED) add(Draw.Hidden, at + i, at + i + 1, at + i, at + i + 2)
                            i = raw.indexOf('\\', i + 2)
                        }
                    }
                }
            }
            if (n !is Words && n !is Code) inline(n, linked || n is Link || n is Image)
        }
    }

    /** What is before and after its content are its marks. */
    private fun marked(n: Node, kind: Draw, info: String = "") {
        val first = n.firstChild?.sourceSpans?.firstOrNull()?.inputIndex ?: return
        val last = n.lastChild.sourceSpans.lastOrNull()?.let { it.inputIndex + it.length } ?: return
        add(kind, first, last, n.at, n.end, info)
        add(Draw.Hidden, n.at, first, n.at, n.end)
        add(Draw.Hidden, last, n.end, n.at, n.end)
    }
}

/** What there is to draw between [from] and [to]. */
class Drawing(val from: Int, val to: Int, val marks: List<Mark>)

/** Knows where the blocks of a text are, so that after a change only those around it are looked at. Otherwise every letter in a long text would take a while. */
class Written {
    /** Where the lines are that the blocks start with. */
    private var starts = IntArray(0)

    private fun parse(text: String, next: String = ""): Pair<IntArray, List<Mark>> {
        val walk = Walk(text)
        val at = LinkedHashSet<Int>()
        for (n in parseWritten(text)) {
            if (n.at >= 0) at += walk.start(n.at)
            walk.block(n)
        }
        walk.gaps(next)
        return at.toIntArray() to walk.all
    }

    fun all(text: String): Drawing {
        val (at, marks) = parse(text)
        starts = at
        return Drawing(0, text.length, marks)
    }

    /** At [at], [removed] letters were replaced by [added], and [text] is what it is now. */
    fun edit(text: CharSequence, at: Int, removed: Int, added: Int): Drawing {
        val old = starts
        val moved = added - removed
        // The block before it too, because it may go on now.
        var first = old.indexOfLast { it <= at } - 1
        val from = if (first <= 0) 0 else old[first]
        first = maxOf(first, 0)
        // The first one that hasn't changed, and the one after it. If they are still the same, then so is everything behind them.
        var next = old.indexOfFirst { it > at + removed }.let { if (it < 0) old.size else it }
        var step = 1
        while (true) {
            val to = if (next + 1 < old.size) old[next + 1] + moved else text.length
            val (found, marks) = parse(text.subSequence(from, to).toString(), text.substring(to, lineEnd(text, to)))
            if (to == text.length || found.lastOrNull() == old[next] + moved - from) {
                val rest = if (to == text.length) IntArray(0) else IntArray(old.size - next - 1) { old[next + 1 + it] + moved }
                starts = old.copyOf(first) + IntArray(found.size) { found[it] + from } + rest
                return Drawing(from, to, marks.map { it + from })
            }
            next += step
            step *= 4
        }
    }

    /** From the start of the block with [from] to the end of the one with [to]. */
    fun around(from: Int, to: Int, length: Int): IntRange {
        val a = starts.lastOrNull { it <= from } ?: 0
        return a..(starts.firstOrNull { it > to } ?: length)
    }
}
