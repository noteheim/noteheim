package com.noteheim.app

import kotlin.math.min

/* Checklists. The same as web/src/lib/list.ts, which explains how a note says one. */

/** A line of a checklist. [done] is null for one that isn't an item. An older app may have added it. */
data class Entry(val text: String, val done: Boolean? = false)

data class Checklist(val title: String, val rows: List<Entry>)

/** A text from somewhere else can have line breaks of another kind in it, which "." doesn't match. */
private val ITEM = Regex("""^\s*[-*] \[([ xX])](?:\s+([\s\S]*))?$""")

/** Any text, line by line. */
fun checklistOf(body: String): Checklist {
    val all = body.split("\r\n", "\n").map { line ->
        val item = ITEM.matchEntire(line) ?: return@map Entry(line.trim(), null)
        Entry(item.groupValues[2].trim(), item.groupValues[1] != " ")
    }
    val titled = all[0].done == null
    return Checklist(if (titled) all[0].text else "", all.drop(if (titled) 1 else 0).filter { it.text.isNotEmpty() || it.done != null })
}

/** Null when the text is something else, which may still have a few items in it. */
fun parseList(body: String): Checklist? {
    if ('[' !in body || parseSnippet(body) != null) return null // most notes
    val list = checklistOf(body)
    val items = list.rows.count { it.done != null }
    return list.takeIf { items > 0 && items * 2 >= it.rows.size }
}

fun parseList(m: Message) = if (m.files.isEmpty()) parseList(m.body) else null

fun formatList(list: Checklist) =
    (listOf(list.title).filter { it.isNotEmpty() } + list.rows.map { if (it.done == null) it.text else "- [${if (it.done) "x" else " "}] ${it.text}" }).joinToString("\n")

/** A checklist with nothing in it. */
val EMPTY_LIST = formatList(Checklist("", listOf(Entry(""))))

/** What is worth keeping of what somebody has typed. Without an item it wouldn't be a checklist anymore. */
fun tidy(list: Checklist): Checklist {
    val kept = list.rows.map { it.copy(text = it.text.trim()) }.filter { it.text.isNotEmpty() }
    return Checklist(list.title.trim(), kept.ifEmpty { listOf(Entry("")) })
}

/** Without the marks, for the search and for reminders. */
fun plain(list: Checklist) = (listOf(list.title) + list.rows.map { it.text }).filter { it.isNotEmpty() }.joinToString("\n")

/* ---------- Several people at once ---------- */

/** "milk" and "oat milk" are the same item, "milk" and "bread" aren't. */
private fun similar(a: String, b: String): Boolean {
    val short = min(a.length, b.length)
    var start = 0
    var end = 0
    while (start < short && a[start] == b[start]) start++
    while (end < short - start && a[a.lastIndex - end] == b[b.lastIndex - end]) end++
    return (start + end) * 2 >= short
}

/** Which row of [now] each row of [before] has become, -1 for a deleted one. */
private fun follow(before: List<Entry>, now: List<Entry>): IntArray {
    val places = HashMap<String, ArrayDeque<Int>>()
    now.forEachIndexed { i, r -> places.getOrPut(r.text, ::ArrayDeque).add(i) }
    val to = IntArray(before.size) { places[before[it].text]?.removeFirstOrNull() ?: -1 }
    val taken = to.toHashSet()
    // Edited: another text in the same place.
    var last = -1
    before.forEachIndexed { i, r ->
        val next = last + 1
        if (to[i] < 0 && next < now.size && next !in taken && similar(r.text, now[next].text)) {
            to[i] = next
            taken += next
        }
        if (to[i] >= 0) last = to[i]
    }
    return to
}

/** A row of the result, and which row of `mine` it comes from, or -1. Two with the same text are still two. */
class Merged(val row: Entry, val from: Int)

/**
 * Brings together what two sides have made of the same rows. Everything is decided for each item by itself: a tick here
 * doesn't touch a new text there. What both sides have added stays once, so repeating a change does nothing.
 */
fun mergeRows(base: List<Entry>, mine: List<Entry>, theirs: List<Entry>): List<Merged> {
    val before = base.filter { it.text.isNotEmpty() }
    val other = theirs.filter { it.text.isNotEmpty() }
    val toMine = follow(before, mine)
    val toOther = follow(before, other)
    // What a row is in the end, for both of the rows it comes from.
    val endsMine = HashMap<Int, Merged>()
    val endsOther = HashMap<Int, Merged>()
    before.forEachIndexed { i, b ->
        val m = mine.getOrNull(toMine[i])
        val o = other.getOrNull(toOther[i])
        if (m != null && o != null) {
            val row = Merged(Entry(if (m.text == b.text) o.text else m.text, if (m.done == b.done) o.done else m.done), toMine[i])
            endsMine[toMine[i]] = row
            endsOther[toOther[i]] = row
        } else if (m != null && m.text != b.text) endsMine[toMine[i]] = Merged(m, toMine[i]) // deleted there, but changed here
        else if (o != null && o.text != b.text) endsOther[toOther[i]] = Merged(o, -1)
    }
    val fresh = HashMap<String, ArrayDeque<Int>>()
    other.forEachIndexed { i, r -> if (i !in toOther) fresh.getOrPut(r.text, ::ArrayDeque).add(i) }
    mine.forEachIndexed { i, r ->
        if (i in toMine) return@forEachIndexed
        val same = fresh[r.text]?.removeFirstOrNull()
        val row = Merged(if (same != null && other[same].done == true) r.copy(done = true) else r, i)
        endsMine[i] = row
        if (same != null) endsOther[same] = row
    }
    for (i in fresh.values.flatten()) endsOther[i] = Merged(other[i], -1)

    // The order is from whoever has changed it, and the rows that only the other side has go after the same row as there.
    val moved = toMine.filter { it >= 0 }.zipWithNext().any { (a, b) -> b < a }
    val (first, second) = listOf(endsMine, endsOther).map { it.toSortedMap().values.toList() }.let { if (moved) it else it.reversed() }
    val result = first.toMutableList()
    val here = first.toHashSet()
    var at = 0
    for (row in second) if (row in here) at = result.indexOf(row) + 1 else result.add(at++, row)
    return result
}

/** The same for whole notes, also for snippets. Of two new titles, or two new texts of one item, [mine] wins. */
fun mergeNotes(base: String, mine: String, theirs: String): String {
    if (theirs == base || mine == theirs) return mine
    if (mine == base) return theirs
    if (parseSnippet(mine) != null || parseSnippet(theirs) != null) return mergeSnippets(base, mine, theirs)
    val (b, m, t) = listOf(base, mine, theirs).map(::checklistOf)
    val rows = mergeRows(b.rows, m.rows.filter { it.text.isNotEmpty() }, t.rows).map { it.row }
    // An emptied checklist is still one.
    return formatList(Checklist(if (m.title == b.title) t.title else m.title, if (rows.isEmpty() && parseList(theirs) != null) listOf(Entry("")) else rows))
}

/* ---------- Typing ---------- */

/** The ticks after the text was changed: they stay with their lines, and new lines have none. */
fun retick(before: List<Entry>, texts: List<String>): List<Entry> {
    val short = min(before.size, texts.size)
    var start = 0
    var end = 0
    while (start < short && before[start].text == texts[start]) start++
    while (end < short - start && before[before.lastIndex - end].text == texts[texts.lastIndex - end]) end++
    return texts.mapIndexed { i, text ->
        val same = i >= texts.size - end
        val from = if (same) before.size - (texts.size - i) else i
        Entry(text, text.isNotEmpty() && (same || from < before.size - end) && before.getOrNull(from)?.done == true)
    }
}

private val MARK = Regex("""^\s*(?:(?:[-*+•] )?(\[([ xX])]|☐|☑|✓|✅)\s*|[-*+•]\s+)([\s\S]*)$""")

/** Lines from somewhere else, without the marks that lists have there. */
fun pasted(text: String) = text.trimEnd('\n').split("\r\n", "\n").map { line ->
    val m = MARK.matchEntire(line) ?: return@map Entry(line.trim())
    val (box, tick, rest) = m.destructured
    Entry(rest.trim(), tick.isNotBlank() || box in listOf("☑", "✓", "✅"))
}
