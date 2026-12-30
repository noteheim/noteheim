package com.noteheim.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import com.noteheim.app.each
import com.noteheim.app.fold
import com.noteheim.app.piece
import com.noteheim.app.run
import com.noteheim.app.words

/** After "https://" there has to be something, and not only the end of the sentence. */
private const val ADDRESS = """(?:https?://(?![.,;:!?'"*…“”„‘’‚«»‹›)\]])|(?<![\p{L}\p{N}_])www\.(?=[\p{L}\p{N}]))[^\s<>"]+"""

/** The same rules as web/src/lib/text.ts. */
private val token = Regex("""```(?:[\w+-]*\n)?([\s\S]+?)```|`([^`\n]+)`|($ADDRESS)""", RegexOption.IGNORE_CASE)

/** Runs of text with links and inline code, and code blocks between them. */
sealed interface Part {
    data class Rich(val text: AnnotatedString) : Part
    data class Block(val text: String) : Part
}

fun parse(body: String, c: Palette, links: Boolean): List<Part> {
    val parts = ArrayList<Part>()
    var rich = AnnotatedString.Builder()
    fun flush() {
        val t = rich.toAnnotatedString()
        if (t.isNotEmpty()) parts += Part.Rich(t)
        rich = AnnotatedString.Builder()
    }
    var at = 0
    for (m in token.findAll(body)) {
        if (m.range.first < at) continue
        rich.append(body, at, m.range.first)
        at = m.range.last + 1
        val (block, code, link) = m.destructured
        when {
            block.isNotEmpty() -> {
                flush()
                parts += Part.Block(block.removeSuffix("\n"))
                if (body.getOrNull(at) == '\n') at++
            }
            code.isNotEmpty() -> rich.append(
                buildAnnotatedString {
                    withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = c.noteCode)) { append(code) }
                },
            )
            else -> {
                val url = trimLink(link)
                at -= link.length - url.length
                val style = TextLinkStyles(SpanStyle(color = c.link, textDecoration = TextDecoration.Underline))
                val target = LinkAnnotation.Url(href(url), style)
                rich.append(buildAnnotatedString { if (links) withLink(target) { append(url) } else withStyle(style.style!!) { append(url) } })
            }
        }
    }
    rich.append(body, at, body.length)
    flush()
    return parts
}

/** "(see https://a.b/c)." links to https://a.b/c, while https://a.b/x_(y) keeps its bracket. */
fun trimLink(link: String): String {
    var url = link
    fun open(sign: Char, first: Char) = url.last() == sign && url.count { it == sign } > url.count { it == first }
    while (url.last() in AFTER || open(')', '(') || open(']', '[')) url = url.dropLast(1)
    return url
}

/** Closing quotes of every language, also those that open in another one. */
private const val AFTER = ".,;:!?'\"*…“”„‘’‚«»‹›"

/** Other apps know only addresses in small letters, and a keyboard may have started it with a capital one. */
fun href(url: String) = if (url.startsWith("www.", true)) "https://$url" else url.substringBefore("://").lowercase() + "://" + url.substringAfter("://")

internal val address = Regex(ADDRESS, RegexOption.IGNORE_CASE)

/** The address, when the message is a single link and nothing else. */
fun onlyLink(body: String): String? {
    val url = body.trim()
    if (!address.matches(url) || trimLink(url) != url) return null
    return href(url)
}

/** One to three emoji and nothing else are shown large. */
fun isBigEmoji(body: String): Boolean {
    val s = body.filterNot(Char::isWhitespace)
    if (s.isEmpty() || s.length > 40 || s.any { it.code < 0x2000 && it != '\u00a9' && it != '\u00ae' }) return false
    val emoji = s.codePoints().allMatch {
        it >= 0x1F000 || it in 0x2190..0x2BFF || it == 0x200D || it == 0xFE0F || it == 0x20E3 || it == 0x3030 || it == 0x303D
    }
    return emoji && Regex("""\X""").findAll(s).count() <= 3
}

/** Where the search matched. The same rules as [com.noteheim.app.matcher]. */
fun matches(text: String, query: String): Sequence<IntRange> {
    val terms = words(query).map { it.replace(" ", "") }.sortedByDescending { it.length }
    if (terms.isEmpty()) return emptySequence()
    val most = terms[0].length * 4 // with accents that are characters of their own
    return run.each(text).flatMap { at ->
        val word = text.substring(at)
        var after = 0
        piece.each(word).mapNotNull {
            val from = it.first
            if (from < after) return@mapNotNull null
            val rest = word.substring(from).take(most)
            val folded = fold(rest)
            val term = terms.firstOrNull(folded::startsWith) ?: return@mapNotNull null
            var end = rest.length
            while (end > 1 && fold(rest.take(end)).length > term.length) end--
            after = from + end
            at.first + from until at.first + after
        }
    }
}

/** What fits in one line, starting shortly before the match. */
fun excerpt(text: String, query: String): String {
    val match = matches(text, query).firstOrNull()?.first ?: 0
    val from = match - 24
    if (from <= 0) return text.take(240)
    val space = text.indexOf(' ', from)
    return "…" + text.substring(if (space in from until match) space + 1 else from).take(240) // in a long link there is none
}

/** What to highlight in the note that the search is showing. */
val LocalSearch = compositionLocalOf { "" }

@Composable
fun marked(text: AnnotatedString): AnnotatedString {
    val query = LocalSearch.current
    if (query.isEmpty()) return text
    return remember(text, query) {
        buildAnnotatedString {
            append(text)
            for (r in matches(text.text, query)) addStyle(SpanStyle(color = OnMarigold, background = Marigold), r.first, r.last + 1)
        }
    }
}

@Composable
fun marked(text: String) = marked(AnnotatedString(text))
