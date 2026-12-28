package com.noteheim.app

import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.task.list.items.TaskListItemsExtension
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.Text
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser

/** Everything deeper than anybody reads is text. The screen can only be so deep. */
private val parser by lazy { build(IncludeSourceSpans.BLOCKS) }
private val exact by lazy { build(IncludeSourceSpans.BLOCKS_AND_INLINES) }
private fun build(spans: IncludeSourceSpans) =
    Parser.builder().extensions(listOf(TablesExtension.create(), StrikethroughExtension.create(), TaskListItemsExtension.create()))
        .includeSourceSpans(spans).maxOpenBlockParsers(30).build()

/** The blocks of a text, for ui/Markdown.kt. */
fun parseMarkdown(text: String) = parse(parser, text)

/** The same for the field, where it matters where every mark is. */
fun parseWritten(text: String) = parse(exact, text)

private fun parse(parser: Parser, text: String): List<Node> = try {
    parser.parse(text).children()
} catch (_: RuntimeException) {
    // A table with a million cells. Nobody writes that, but a note can say anything.
    listOf(Paragraph().apply { appendChild(Text(text)) })
}

fun Node.children(): List<Node> = generateSequence(firstChild) { it.next }.toList()

/** Where it starts in the text, -1 if the parser doesn't know. */
val Node.at get() = sourceSpans.firstOrNull()?.inputIndex ?: -1

private val SAFE = Regex("""(?:https?://|mailto:).+""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

/** Only what a text may lead to. Other apps would open anything else. */
fun safeLink(address: String) = address.takeIf(SAFE::matches)
