package com.noteheim.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.noteheim.app.at
import com.noteheim.app.children
import com.noteheim.app.each
import com.noteheim.app.safeLink
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.task.list.items.TaskListItemMarker
import org.commonmark.node.BlockQuote
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.ListBlock
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.ThematicBreak
import org.commonmark.node.Text as Words

/** How a text is drawn. The same in the chat, only smaller and without what somebody can press by accident. */
@Immutable
class Look(val size: TextUnit, val quiet: Color, val code: Color, val links: Boolean = true, val copies: Boolean = false, /** Gets the place of the letter between the brackets. */ val tick: ((Int) -> Unit)? = null)

/** The items of a list by themselves, so that a long one isn't drawn all at once. */
fun pieces(blocks: List<Node>) = blocks.flatMap { if (it is ListBlock) it.children() else listOf(it) }

fun gap(above: Node, n: Node) = when {
    n is ListItem && above is ListItem && above.parent === n.parent -> 4.dp
    n is ListBlock && n.parent is ListItem -> 4.dp
    n is Heading -> 18.dp
    else -> 12.dp
}

@Composable
fun Blocks(all: List<Node>, look: Look, modifier: Modifier = Modifier) = Column(modifier) {
    all.forEachIndexed { i, n -> Box(if (i == 0) Modifier else Modifier.padding(top = gap(all[i - 1], n))) { MarkdownBlock(n, look) } }
}

/** What isn't here is a definition of a link, which nobody has to see. */
@Composable
fun MarkdownBlock(n: Node, look: Look) {
    val c = LocalPalette.current
    when (n) {
        is Heading -> Rich(n, look, Modifier.semantics { heading() }, look.size * (listOf(1.4f, 1.22f, 1.08f).getOrNull(n.level - 1) ?: 1f), FontWeight.SemiBold)
        is Paragraph -> Rich(n, look)
        is ListBlock -> Blocks(n.children(), look)
        is ListItem -> Item(n, look)
        is BlockQuote -> Blocks(n.children(), look, Modifier.drawBehind { drawRect(Marigold, Offset.Zero, Size(3.dp.toPx(), size.height)) }.padding(start = 15.dp))
        is FencedCodeBlock -> Listing(n.literal, look)
        is IndentedCodeBlock -> Listing(n.literal, look)
        is HtmlBlock -> Text(marked(n.literal), color = c.ink, fontSize = look.size, lineHeight = look.size * 1.5f)
        is ThematicBreak -> HorizontalDivider(Modifier.padding(vertical = 6.dp), color = look.quiet.copy(alpha = .4f))
        is TableBlock -> Table(n, look)
    }
}

@Composable
private fun Item(n: ListItem, look: Look) {
    val task = n.firstChild as? TaskListItemMarker
    Row(Modifier.fillMaxWidth()) {
        if (task != null) {
            val at = task.next!!.at + 1
            val line = with(LocalDensity.current) { (look.size * 1.5f).toDp() }
            Box(
                Modifier.then(if (look.tick == null) Modifier else Modifier.clickable { look.tick(at) }).semantics {
                    role = Role.Checkbox
                    toggleableState = ToggleableState(task.isChecked)
                    contentDescription = plain(task.next!!)
                }.padding(top = (line - 20.dp) / 2, bottom = (line - 20.dp) / 2, end = 11.dp),
            ) { Tick(task.isChecked) }
        } else {
            val number = remember(n) { (n.parent as? OrderedList)?.let { (it.markerStartNumber ?: 1) + generateSequence(n.previous) { p -> p.previous }.count() } }
            Text(
                if (number == null) "•" else "$number.", Modifier.widthIn(min = if (number == null) 18.dp else 24.dp).padding(end = 6.dp),
                look.quiet, fontSize = look.size, lineHeight = look.size * 1.5f,
            )
        }
        Blocks(n.children().filter { it !== task }, look, Modifier.weight(1f))
    }
}

@Composable
private fun Listing(literal: String, look: Look) {
    val c = LocalPalette.current
    val context = LocalContext.current
    val code = literal.trimEnd('\n')
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(look.code)) {
        Text(
            marked(code), Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 11.dp).padding(end = if (look.copies) 34.dp else 0.dp),
            c.ink, fontFamily = FontFamily.Monospace, fontSize = look.size * .85f, lineHeight = look.size * 1.3f, softWrap = false,
        )
        if (look.copies) IconButton({ copy(context, code) }, Modifier.align(Alignment.TopEnd).size(42.dp).background(look.code)) { Icon(Icons.copy.value, "Copy code", Modifier.size(18.dp), look.quiet) }
    }
}

/** As wide as its cells need, up to a point, and then it scrolls. */
// ponytail: all cells at once. A table with thousands of them opens slowly.
@Composable
private fun Table(n: TableBlock, look: Look) {
    val rows = remember(n) { n.children().flatMap { it.children() }.map { it.children() } }
    val line = look.quiet.copy(alpha = .35f)
    Layout({
        for (row in rows) for (cell in row) {
            cell as TableCell
            val align = when (cell.alignment) {
                TableCell.Alignment.CENTER -> TextAlign.Center
                TableCell.Alignment.RIGHT -> TextAlign.End
                else -> TextAlign.Start
            }
            Rich(cell, look, Modifier.border(.5.dp, line).padding(horizontal = 11.dp, vertical = 6.dp), look.size * .92f, if (cell.isHeader) FontWeight.SemiBold else null, align)
        }
    }, Modifier.horizontalScroll(rememberScrollState())) { cells, _ ->
        var next = 0
        val grid = rows.map { row -> row.map { cells[next++] } }
        val widths = List(grid.maxOf { it.size }) { x -> grid.maxOf { it.getOrNull(x)?.maxIntrinsicWidth(Constraints.Infinity) ?: 0 }.coerceAtMost(280.dp.roundToPx()) }
        val heights = grid.map { row -> row.withIndex().maxOfOrNull { (x, cell) -> cell.minIntrinsicHeight(widths[x]) } ?: 0 }
        val placed = grid.mapIndexed { y, row -> row.mapIndexed { x, cell -> cell.measure(Constraints.fixed(widths[x], heights[y])) } }
        layout(widths.sum(), heights.sum()) {
            var top = 0
            placed.forEachIndexed { y, row ->
                var left = 0
                row.forEachIndexed { x, cell ->
                    cell.place(left, top)
                    left += widths[x]
                }
                top += heights[y]
            }
        }
    }
}

@Composable
private fun Rich(n: Node, look: Look, modifier: Modifier = Modifier, size: TextUnit = look.size, weight: FontWeight? = null, align: TextAlign? = null) {
    val c = LocalPalette.current
    val text = remember(n, c, look.links) { buildAnnotatedString { inline(n, c, look) } }
    Text(marked(text), modifier, c.ink, fontSize = size, lineHeight = size * 1.5f, fontWeight = weight, textAlign = align)
}

private fun plain(n: Node): String = n.children().joinToString("") { if (it is Words) it.literal else if (it is Code) it.literal else plain(it) }

/** [linked] is inside of a link, where there can't be another one. */
private fun AnnotatedString.Builder.inline(parent: Node, c: Palette, look: Look, linked: Boolean = false) {
    fun to(address: String, content: AnnotatedString.Builder.() -> Unit) {
        val style = SpanStyle(c.link, textDecoration = TextDecoration.Underline)
        val url = if (linked) null else safeLink(address)
        if (url == null) content() else if (look.links) withLink(LinkAnnotation.Url(url, TextLinkStyles(style))) { content() } else withStyle(style) { content() }
    }
    for (n in parent.children()) when (n) {
        is Words -> {
            var at = 0
            for (m in address.each(n.literal)) {
                val url = trimLink(n.literal.substring(m))
                append(n.literal, at, m.first)
                to(if (url.startsWith("www.")) "https://$url" else url) { append(url) }
                at = m.first + url.length
            }
            append(n.literal, at, n.literal.length)
        }
        is StrongEmphasis -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { inline(n, c, look, linked) }
        is Emphasis -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { inline(n, c, look, linked) }
        is Strikethrough -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { inline(n, c, look, linked) }
        is Code -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace, fontSize = look.size * .88f, background = look.code)) { append(n.literal) }
        is SoftLineBreak, is HardLineBreak -> append('\n')
        is Link -> to(n.destination) { if (n.firstChild == null) append(n.destination) else inline(n, c, look, true) }
        // Loading it would tell its server who reads this.
        is Image -> to(n.destination) { if (n.firstChild == null) append(n.destination) else inline(n, c, look, true) }
        is HtmlInline -> append(n.literal)
        else -> inline(n, c, look, linked)
    }
}
