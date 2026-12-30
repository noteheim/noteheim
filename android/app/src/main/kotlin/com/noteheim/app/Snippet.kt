package com.noteheim.app

import kotlin.math.max
import kotlin.math.min

/* Snippets, which are longer texts in Markdown with a title. The same as web/src/lib/snippet.ts, which explains how a note says one. */

data class Snippet(val title: String, val text: String)

private val HEAD = Regex("""#(?: ([^\r\n\u2028\u2029]*?))?\r?\n\r?\n""")

fun parseSnippet(body: String): Snippet? {
    if (!body.startsWith('#')) return null // most notes
    val head = HEAD.matchAt(body, 0) ?: return null
    return Snippet(head.groupValues[1].trim(), body.substring(head.value.length))
}

fun parseSnippet(m: Message) = if (m.files.isEmpty()) parseSnippet(m.body) else null

private val SPACE = Regex("""\s+""")
fun formatSnippet(s: Snippet) = "#${s.title.trim().replace(SPACE, " ").let { if (it.isEmpty()) it else " $it" }}\n\n${s.text}"

private val LINKS = Regex("""!?\[([^\[\]\n]*)]\([^()\s]*\)""")
private val MARKS = Regex("""\*\*|~~|`+|^[ \t]*(?:#{1,6} |> |[-*+] (?:\[[ xX]] )?)|(?<!\w)[*_](?=\S)|(?<=\S)[*_](?!\w)""", RegexOption.MULTILINE)

/** Without the most common marks, for places with a single line. */
fun unmarked(text: String) = text.replace(LINKS, "$1").replace(MARKS, "")

/** Long enough that a page of its own is nicer than a few lines in the chat. */
fun isLong(body: CharSequence) = body.length > 280 || body.count { it == '\n' } > 2

private val FIRST = Regex("""\s*(#{1,6} )?(\S[^\r\n]{0,79})(?:\r?\n(?:[ \t]*\r?\n)*|\z)""")
private val ALONE = Regex("""\s*\S[^\r\n]*\r?\n[ \t]*\r?\n""")
private val NO_TITLE = Regex("""[-*+>|]|[0-9]+[.)]|```""")

/** A title from a text without one, if its first line looks like that. */
fun toSnippet(body: String): Snippet {
    parseSnippet(body)?.let { return it }
    val m = FIRST.matchAt(body, 0) ?: return Snippet("", body)
    val (mark, line) = m.destructured
    // A heading, or a line with an empty one under it.
    val title = mark.isNotEmpty() || ALONE.matchesAt(body, 0) && !NO_TITLE.matchesAt(line, 0)
    return if (title) Snippet(line.trim(), body.substring(m.value.length)) else Snippet("", body)
}

private val NOT_IN_NAMES = Regex("""[\\/:*?"<>|\p{Cc}]+""")

/** The name of the file it's saved to. */
fun fileName(title: String) = "${title.replace(NOT_IN_NAMES, " ").replace(SPACE, " ").trim().take(80).ifEmpty { "Snippet" }}.md"

/** What is as long as this fits into a copy behind a public link, encrypted and in JSON. See COPY in the cloud's limits.ts. */
fun fitsLink(body: String) = body.length < 100_000 || json.encodeToString(body).toByteArray().size < 390_000

/** The text after a tick, whose letter between the brackets is at [at]. The same text if there is none. */
fun toggle(text: String, at: Int) =
    if (text.getOrNull(at - 1) != '[' || text.getOrNull(at + 1) != ']') text else text.replaceRange(at, at + 1, if (text[at] == ' ') "x" else " ")

/* ---------- Several devices at once ---------- */

/** After so many changed lines at once, everything between them counts as changed. The memory grows with its square. */
private const val CHANGES = 1500

/** Where each line of [a] is in [b], -1 when it isn't there anymore. The fewest changes that make one of the other (Myers). */
fun follow(a: List<String>, b: List<String>): IntArray {
    val to = IntArray(a.size) { -1 }
    val short = min(a.size, b.size)
    var start = 0
    var end = 0
    while (start < short && a[start] == b[start]) to[start] = start++
    while (end < short - start && a[a.lastIndex - end] == b[b.lastIndex - end]) {
        end++
        to[a.size - end] = b.size - end
    }
    val n = a.size - start - end
    val m = b.size - start - end
    if (n == 0 || m == 0) return to
    val max = min(n + m, CHANGES)
    /** How far in [a] it gets on each diagonal. Each step is kept, so that the way can be followed back. */
    val steps = ArrayList<IntArray>()
    val far = IntArray(2 * max + 3)
    for (d in 0..max) {
        steps += far.copyOfRange(max - d, max + d + 3)
        for (k in -d..d step 2) {
            var x = if (k == -d || k != d && far[max + k] < far[max + k + 2]) far[max + k + 2] else far[max + k] + 1
            while (x < n && x - k < m && a[start + x] == b[start + x - k]) x++
            far[max + 1 + k] = x
            if (x < n || x - k < m) continue
            x = n
            var y = m
            for (step in d downTo 0) {
                val was = steps[step] // the diagonal i is at i + step + 1 in it
                val i = x - y
                val from = if (i == -step || i != step && was[i + step] < was[i + step + 2]) i + 1 else i - 1
                val px = if (step > 0) was[from + step + 1] else 0
                val py = if (step > 0) px - from else 0
                while (x > px && y > py) to[start + --x] = start + --y
                x = px
                y = py
            }
            return to
        }
    }
    return to
}

/** All lines of both in their order, and what they share only once. */
private fun both(mine: List<String>, theirs: List<String>): List<String> {
    val result = ArrayList<String>()
    val to = follow(mine, theirs)
    var m = 0
    var t = 0
    for (i in 0..mine.size) {
        val end = if (i < mine.size) to[i] else theirs.size
        if (end < 0) continue
        result += theirs.subList(t, end)
        result += mine.subList(m, min(i + 1, mine.size))
        m = i + 1
        t = end + 1
    }
    return result
}

/** One place that at least one side has changed. */
private fun settle(base: List<String>, mine: List<String>, theirs: List<String>): List<String> {
    if (mine == base || mine == theirs) return theirs
    if (theirs == base) return mine
    // Two ticks right under each other.
    if (mine.size == base.size && theirs.size == base.size && base.indices.all { mine[it] == base[it] || theirs[it] == base[it] || mine[it] == theirs[it] })
        return base.indices.map { if (mine[it] == base[it]) theirs[it] else mine[it] }
    return both(mine, theirs)
}

/** Brings together what two sides have made of the same text, by lines. Where both have changed the same place, both stay. */
fun mergeText(base: String, mine: String, theirs: String): String {
    if (theirs == base || mine == theirs) return mine
    if (mine == base) return theirs
    val (b, m, t) = listOf(base, mine, theirs).map { it.split("\n") }
    val toMine = follow(b, m)
    val toTheirs = follow(b, t)
    val result = ArrayList<String>()
    var atBase = 0
    var atMine = 0
    var atTheirs = 0
    for (i in 0..b.size) {
        val endMine = if (i < b.size) toMine[i] else m.size
        val endTheirs = if (i < b.size) toTheirs[i] else t.size
        if (endMine < 0 || endTheirs < 0) continue
        result += settle(b.subList(atBase, i), m.subList(atMine, endMine), t.subList(atTheirs, endTheirs))
        if (i < b.size) result += b[i]
        atBase = i + 1
        atMine = endMine + 1
        atTheirs = endTheirs + 1
    }
    return result.joinToString("\n")
}

/** What makes [next] of a text, line by line, so that a cursor in it stays where it is. */
fun changes(text: String, next: String): List<Change> {
    val from = text.split("\n")
    val to = next.split("\n")
    val lines = follow(from, to)
    val all = ArrayList<Change>()
    // The first lines that aren't done yet, and where the one in the old text starts.
    var a = 0
    var b = 0
    var start = 0
    var at = 0
    for (i in 0..from.size) {
        val end = i == from.size
        val length = if (end) 0 else from[i].length + 1
        if (!end && lines[i] < 0) {
            at += length
            continue
        }
        val other = if (end) to.size else lines[i]
        if (i > a || other > b) {
            var was = from.subList(a, i).joinToString("") { "$it\n" }
            var now = to.subList(b, other).joinToString("") { "$it\n" }
            var place = start
            // The last line has no end, so the one before it gives its own.
            if (end) {
                if (was.isNotEmpty() && now.isNotEmpty()) {
                    was = was.dropLast(1)
                    now = now.dropLast(1)
                } else {
                    was = if (was.isEmpty()) was else "\n${was.dropLast(1)}"
                    now = if (now.isEmpty()) now else "\n${now.dropLast(1)}"
                    place--
                }
            }
            val head = was.commonPrefixWith(now).length
            val tail = was.substring(head).commonSuffixWith(now.substring(head)).length
            all += Change(place + head, place + was.length - tail, now.substring(head, now.length - tail), place + head)
        }
        a = i + 1
        b = other + 1
        at += length
        start = at
    }
    return all
}

/** The same for whole notes, of which at least one is a snippet. Of two new titles [mine] wins. */
fun mergeSnippets(base: String, mine: String, theirs: String): String {
    val (b, m, t) = listOf(base, mine, theirs).map { parseSnippet(it) ?: Snippet("", it) }
    return formatSnippet(Snippet(if (m.title == b.title) t.title else m.title, mergeText(b.text, m.text, t.text)))
}

/* ---------- Typing ---------- */

/** Instead of [from] to [to] there will be [text], and then [start] to [end] is selected. */
class Change(val from: Int, val to: Int, val text: String, val start: Int, val end: Int = start)

/** What a line starts with before its text: quotes, items, tasks and headings. */
private val START = Regex("""(?:[ \t]|> ?|[-*+] (?:\[[ xX]] )?|[0-9]{1,9}[.)] |#{1,6} )*""")

/** The parts of a selection that marks can go around: the text of each line, without what the line starts with. */
private fun texts(all: String, from: Int, to: Int) = buildList {
    var at = from
    while (at < to) {
        val line = lineStart(all, at)
        val last = lineEnd(all, at)
        val a = maxOf(at, line + START.matchAt(all.substring(line, last), 0)!!.value.length)
        var b = minOf(to, last)
        while (b > a && all[b - 1].isWhitespace()) b--
        if (a < b) add(a to b)
        at = last + 1
    }
}

/** Bold, italic and code, or back without them. Without a selection it's the word at the cursor. */
fun mark(all: String, first: Int, last: Int, sign: String): Change {
    var from = first
    var to = last
    if (from == to) {
        while (from > 0 && word.matches("${all[from - 1]}")) from--
        while (to < all.length && word.matches("${all[to]}")) to++
    }
    while (from < to && all[from].isWhitespace()) from++
    while (to > from && all[to - 1].isWhitespace()) to--
    val n = sign.length
    val parts = texts(all, from, to)
    parts.singleOrNull()?.let { (a, b) ->
        from = a
        to = b
    }
    val text = all.substring(from, to)
    fun has(s: String) = s.length >= 2 * n && s.startsWith(sign) && s.endsWith(sign)
    if (parts.size > 1 && (!has(text) || sign in text.substring(n, text.length - n))) {
        val off = parts.all { (a, b) -> has(all.substring(a, b)) }
        var at = from
        val made = buildString {
            for ((a, b) in parts) {
                val part = all.substring(a, b)
                append(all, at, a).append(if (off) part.substring(n, part.length - n) else if (has(part)) part else sign + part + sign)
                at = b
            }
            append(all, at, to)
        }
        return Change(from, to, made, from, from + made.length)
    }
    if (from >= n && all.startsWith(sign, from - n) && all.startsWith(sign, to)) return Change(from - n, to + n, text, from - n, to - n)
    if (has(text)) return Change(from, to, text.substring(n, text.length - n), from, to - 2 * n)
    return Change(from, to, sign + text + sign, from + n, to + n)
}

fun lineStart(all: CharSequence, at: Int) = if (at == 0) 0 else all.lastIndexOf('\n', at - 1) + 1
fun lineEnd(all: CharSequence, at: Int) = all.indexOf('\n', at).let { if (it < 0) all.length else it }

/** What a line can start with. [wrong] is what it replaces, and with [has] it's there already. */
enum class Prefix(val sign: String, wrong: String, has: String) {
    Heading("## ", "#{1,6} ", """\s*## """),
    Bullet("- ", ITEM_SIGN, """\s*[-*+] (?!\[[ xX]] )"""),
    Task("- [ ] ", ITEM_SIGN, """\s*[-*+] \[[ xX]] """),
    Quote("> ", "> ", """\s*> """),
    ;

    val wrong = Regex(wrong)
    val has = Regex(has)
}

private const val ITEM_SIGN = """(?:[-*+]|[0-9]{1,9}[.)])(?: \[[ xX]])? """

/** The start of all selected lines, or back without it. */
fun prefix(all: String, from: Int, to: Int, kind: Prefix): Change {
    val start = lineStart(all, from)
    val last = lineEnd(all, to)
    val lines = all.substring(start, last).split("\n")
    val filled = lines.filter { it.isNotBlank() }
    val off = filled.isNotEmpty() && filled.all { kind.has.matchesAt(it, 0) }
    val text = lines.joinToString("\n") { l ->
        if (l.isBlank() && lines.size > 1) return@joinToString l
        val indent = l.takeWhile { it.isWhitespace() }
        val rest = l.substring(indent.length)
        indent + (if (off) "" else kind.sign) + rest.substring(kind.wrong.matchAt(rest, 0)?.value?.length ?: 0)
    }
    val at = max(start, start + text.length - (last - to))
    return if (from == to) Change(start, last, text, at) else Change(start, last, text, start, start + text.length)
}

/** The cells of a line in a table, from pipe to pipe. */
fun cells(line: String): List<IntRange> {
    val all = ArrayList<IntRange>()
    var from = 0
    for (at in 0..line.length) {
        val pipe = at < line.length && line[at] == '|' && line.getOrNull(at - 1) != '\\'
        if (!pipe && at < line.length) continue
        // Outside of the first and the last pipe there is nothing.
        if (from > 0 && pipe || line.substring(from, at).isNotBlank()) all += from until at
        from = at + 1
    }
    return all
}

private val RULE = Regex(""" {0,3}\|?[ \t]*:?-+:?[ \t]*(?:\|[ \t]*:?-+:?[ \t]*)*\|?[ \t]*""")

/** The table around a place: where its [lines] start, and which of them it is. */
class TableAt(private val all: String, val lines: List<Int>, val row: Int) {
    fun line(i: Int) = all.substring(lines[i], lineEnd(all, lines[i]))
}

fun tableAt(all: String, at: Int): TableAt? {
    fun has(start: Int) = all.indexOf('|', start).let { it >= 0 && it < lineEnd(all, start) }
    val here = lineStart(all, at)
    if (!has(here)) return null
    val lines = ArrayDeque(listOf(here))
    while (lines.first() > 0) lines.addFirst(lineStart(all, lines.first() - 1).takeIf(::has) ?: break)
    val row = lines.lastIndex
    while (lineEnd(all, lines.last()) < all.length) lines += (lineEnd(all, lines.last()) + 1).takeIf(::has) ?: break
    val table = TableAt(all, lines, row)
    return table.takeIf { lines.size > 1 && '|' in it.line(1) && RULE.matches(it.line(1)) }
}

private fun emptyRow(columns: Int) = "|" + "  |".repeat(columns)
private fun newRow(all: String, table: TableAt, after: Int = table.lines.lastIndex) =
    lineEnd(all, table.lines[after]).let { Change(it, it, "\n" + emptyRow(cells(table.line(0)).size), it + 3) }

/** Tab goes to the next cell and selects it. After the last one there is a new row. */
fun nextCell(all: String, from: Int, back: Boolean): Change? {
    val table = tableAt(all, from) ?: return null
    var row = table.row
    var at = cells(table.line(row)).indexOfFirst { from <= table.lines[row] + it.last + 1 } + if (back) -1 else 1
    if (row == 1) at = if (back) -1 else Int.MAX_VALUE
    if (at < 0) {
        if (row == 0) return null
        row -= if (row == 2) 2 else 1
        at = cells(table.line(row)).lastIndex
    } else if (at >= cells(table.line(row)).size) {
        row += if (row == 0) 2 else 1
        at = 0
    }
    if (row >= table.lines.size) return newRow(all, table)
    val line = table.line(row)
    val cell = cells(line).getOrNull(at) ?: IntRange.EMPTY
    val text = if (cell.isEmpty()) "" else line.substring(cell)
    val start = table.lines[row] + maxOf(cell.first, 0) + if (text.isBlank()) minOf(1, text.length) else text.length - text.trimStart().length
    return Change(start, start, "", start, start + text.trim().length)
}

/** Enter makes a new row, and in an empty last one it leaves the table. */
private fun tableEnter(all: String, at: Int): Change? {
    val table = tableAt(all, at) ?: return null
    val start = table.lines[table.row]
    if (table.row > 1 && table.row == table.lines.lastIndex && table.line(table.row).all { it == '|' || it.isWhitespace() }) return Change(start, lineEnd(all, at), "", start)
    return newRow(all, table, maxOf(1, table.row))
}

/** Where a tap in a line of a table belongs: to the text of its cell, and not to the spaces and pipes around it. */
fun inText(line: String, at: Int): Int {
    val all = cells(line)
    val cell = all.find { at <= it.last + 1 } ?: all.lastOrNull() ?: return at
    val text = if (cell.isEmpty()) "" else line.substring(cell)
    val from = cell.first + if (text.isBlank()) minOf(1, text.length) else text.length - text.trimStart().length
    return at.coerceIn(from, from + text.trim().length)
}

private val CELL = Regex("""(?:|(?:.*[^\\])?\|)[ \t]*""")

/** Backspace at the start of a cell. It would join two of them, so it only takes away empty rows and empty tables. Null everywhere else. */
fun eraseCell(all: String, at: Int): Change? {
    val table = tableAt(all, at) ?: return null
    val (lines, row) = table.lines to table.row
    if (row == 1 || !CELL.matches(all.substring(lines[row], at))) return null
    fun empty(i: Int) = i == 1 || table.line(i).all { it == '|' || it.isWhitespace() }
    if (row > 0 && empty(row)) {
        val above = if (row == 2) 0 else row - 1
        return Change(lines[row] - 1, lineEnd(all, at), "", lines[above] + inText(table.line(above), table.line(above).length))
    }
    if (row == 0 && lines.indices.all(::empty)) return Change(lines[0], lineEnd(all, lines.last()), "", lines[0])
    return Change(at, at, "", at)
}

/** A new one under the line of the cursor. */
fun addTable(all: String, from: Int): Change {
    val start = lineStart(all, from)
    val at = lineEnd(all, from)
    val before = if (all.substring(start, at).isNotBlank()) "\n\n" else if (start == 0 || all.substring(lineStart(all, start - 1), start).isBlank()) "" else "\n"
    val after = if (at == all.length || all.substring(at + 1, lineEnd(all, at + 1)).isBlank()) "" else "\n"
    return Change(at, at, "$before| A | B |\n| --- | --- |\n${emptyRow(2)}\n${emptyRow(2)}$after", at + before.length + 2, at + before.length + 3)
}

private val ITEM = Regex("""(\s*)(?:([-*+])|([0-9]{1,9})([.)]))( \[[ xX]])? (.*)""")
private val QUOTE = Regex("""((?:> ?)+)(.*)""")

/** Enter at the end of an item starts the next one, and in an empty one it ends the list. Null when it's only a new line. */
fun newline(all: String, at: Int): Change? {
    tableEnter(all, at)?.let { return it }
    val start = lineStart(all, at)
    val line = all.substring(start, at)
    val item = ITEM.matchEntire(line)?.groupValues
    val quote = QUOTE.matchEntire(line)?.groupValues
    if (item == null && quote == null) return null
    if ((item?.get(6) ?: quote!![2]).isBlank() && all.substring(at, lineEnd(all, at)).isBlank()) return Change(start, at, "", start)
    val next = if (item == null) quote!![1] else {
        val (_, indent, bullet, number, dot) = item
        "$indent${bullet.ifEmpty { "${number.toInt() + 1}$dot" }}${if (item[5].isEmpty()) "" else " [ ]"} "
    }
    return Change(at, at, "\n$next", at + next.length + 1)
}

/** Tab moves items under the one above, and in a table it goes to the next cell. Null outside of them. */
fun indent(all: String, from: Int, to: Int, back: Boolean): Change? {
    nextCell(all, if (back) from else to, back)?.let { return it }
    val start = lineStart(all, from)
    val end = lineEnd(all, to)
    val lines = all.substring(start, end).split("\n")
    if (lines.none(ITEM::matches)) return null
    val moved = lines.map { l -> if (!back) (if (l.isEmpty()) l else "    $l") else if (l.startsWith('\t')) l.drop(1) else l.drop(l.take(4).takeWhile { it == ' ' }.length) }
    val text = moved.joinToString("\n")
    val first = max(start, from + moved[0].length - lines[0].length)
    return Change(start, end, text, first, max(first, to + text.length - (end - start)))
}

private val ADDRESS = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
fun isAddress(text: String) = ADDRESS.matches(text)

/** Selected words become a link to [url], and the cursor goes to what is missing. */
fun link(all: String, from: Int, to: Int, url: String = ""): Change {
    val text = all.substring(from, to)
    if (url.isEmpty() && isAddress(text)) return Change(from, to, "[]($text)", from + 1)
    val made = "[$text]($url)"
    return Change(from, to, made, if (text.isEmpty()) from + 1 else if (url.isNotEmpty()) from + made.length else from + text.length + 3)
}
