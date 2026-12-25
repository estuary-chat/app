package chat.estuary.ui.timeline

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/*
 * Quotes in messages: Matrix's `<blockquote>` (Markdown `> `) and lines written with "> " (how
 * WhatsApp formats a quote, and plain-text Markdown). They show indented and muted, with a bar
 * along their start edge, like other clients draw them.
 */

/** Marks a quoted range of a message's text (see [withQuotes]). */
const val QUOTE_KEY = "quote"

private val BLOCKQUOTE_OPEN = Regex("""<blockquote\b[^>]*>""", RegexOption.IGNORE_CASE)
private val BLOCKQUOTE_CLOSE = Regex("""</blockquote\s*>""", RegexOption.IGNORE_CASE)

/**
 * [html] with its `<blockquote>`s as annotations, which Android's HTML reader keeps (it drops the
 * quote itself): [withQuotes] then styles them.
 */
fun markHtmlQuotes(html: String): String {
    if (!BLOCKQUOTE_OPEN.containsMatchIn(html)) return html
    return html
        .replace(BLOCKQUOTE_OPEN, "<annotation $QUOTE_KEY=\"1\">")
        .replace(BLOCKQUOTE_CLOSE, "</annotation><br>")
}

/**
 * [text] with its quotes styled: lines starting with "> " lose the marker and join the quoted
 * ranges (with those [markHtmlQuotes] made); each range then covers whole lines, gets [color] and
 * room at its start for the bar ([quoteBars]).
 */
fun AnnotatedString.withQuotes(color: Color): AnnotatedString {
    val marked = getStringAnnotations(QUOTE_KEY, 0, length)
    val hasMarkers = text.startsWith(">") || text.contains("\n>")
    if (marked.isEmpty() && !hasMarkers) return this
    // Lines written as quotes: drop "> " and remember where they are in the new text.
    val ranges = mutableListOf<IntRange>()
    val rebuilt = AnnotatedString.Builder(length)
    var lineStart = 0
    while (lineStart <= length) {
        val newline = text.indexOf('\n', lineStart).let { if (it < 0) length else it }
        val line = text.substring(lineStart, newline)
        val marker = when {
            line.startsWith("> ") -> 2
            line == ">" -> 1
            else -> 0
        }
        val from = rebuilt.length
        rebuilt.append(subSequence(lineStart + marker, newline))
        if (marker > 0) ranges += from until rebuilt.length
        if (newline < length) rebuilt.append(subSequence(newline, newline + 1))
        lineStart = newline + 1
    }
    var result = rebuilt.toAnnotatedString()
    // Blockquotes (their positions moved with any markers dropped before them, as annotations do).
    result.getStringAnnotations(QUOTE_KEY, 0, result.length).forEach { ranges += it.start until it.end }
    if (ranges.isEmpty()) return result
    // Whole lines, merged where they touch, without the paragraph breaks around them.
    val lines = ranges
        .map { wholeLines(result.text, it) }
        .filter { !it.isEmpty() }
        .sortedBy { it.first }
        .fold(mutableListOf<IntRange>()) { merged, range ->
            val last = merged.lastOrNull()
            if (last != null && range.first <= last.last + 2) merged[merged.size - 1] = last.first..maxOf(last.last, range.last)
            else merged += range
            merged
        }
    // Paragraph styles may not overlap others: indent (and draw bars) only when the text has none.
    val indent = result.paragraphStyles.isEmpty()
    val builder = AnnotatedString.Builder(result)
    for (range in lines) {
        val end = range.last + 1
        builder.addStyle(SpanStyle(color = color), range.first, end)
        if (indent) {
            builder.addStyle(ParagraphStyle(textIndent = TextIndent(firstLine = QUOTE_INDENT, restLine = QUOTE_INDENT)), range.first, end)
            builder.addStringAnnotation(QUOTE_BAR_KEY, "1", range.first, end)
        }
    }
    result = builder.toAnnotatedString()
    return result
}

/** [range] grown to the whole lines it touches, without a trailing line break. */
private fun wholeLines(text: String, range: IntRange): IntRange {
    if (text.isEmpty()) return IntRange.EMPTY
    var start = range.first.coerceIn(0, text.length)
    var end = (range.last + 1).coerceIn(start, text.length)
    // Skip line breaks the quote starts or ends with (paragraph spacing).
    while (start < end && text[start] == '\n') start++
    while (end > start && text[end - 1] == '\n') end--
    if (start >= end) return IntRange.EMPTY
    start = text.lastIndexOf('\n', start - 1).let { if (it < 0) 0 else it + 1 }
    end = text.indexOf('\n', end).let { if (it < 0) text.length else it }
    return start until end
}

/** The quoted ranges that get a bar (and their indent). */
private const val QUOTE_BAR_KEY = "quote-bar"

private val QUOTE_INDENT = 12.sp

/**
 * Draws a rounded bar along the start edge of each quoted range of [text] (from [withQuotes]),
 * once [layout] is known.
 */
fun Modifier.quoteBars(text: AnnotatedString, layout: () -> TextLayoutResult?, color: Color): Modifier {
    val bars = text.getStringAnnotations(QUOTE_BAR_KEY, 0, text.length)
    if (bars.isEmpty()) return this
    return drawBehind {
        val result = layout() ?: return@drawBehind
        if (result.layoutInput.text.text != text.text) return@drawBehind
        val width = 3.dp.toPx()
        val laidOut = result.laidOutLength
        for (bar in bars) {
            if (bar.start >= laidOut) continue
            val first = result.getLineForOffset(bar.start)
            val last = result.getLineForOffset((minOf(bar.end, laidOut) - 1).coerceAtLeast(bar.start))
            val top = result.getLineTop(first)
            val bottom = result.getLineBottom(last)
            val x = if (layoutDirection == LayoutDirection.Rtl) size.width - width else 0f
            drawRoundRect(color, Offset(x, top), Size(width, bottom - top), CornerRadius(width / 2, width / 2))
        }
    }
}

/**
 * How much of the text has a place: with a maximum of lines, asking for the line or the bounds of
 * a character past them can throw (paragraphs after the last line aren't laid out).
 */
internal val TextLayoutResult.laidOutLength: Int
    get() = if (lineCount == 0) 0 else getLineEnd(lineCount - 1).coerceAtMost(layoutInput.text.length)
