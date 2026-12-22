@file:OptIn(ExperimentalRichTextApi::class)

package chat.estuary.ui.timeline

import chat.estuary.platform.previousCharacterStart
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.unit.sp
import chat.estuary.core.EventContent
import chat.estuary.core.Mention
import chat.estuary.core.MessageBody
import chat.estuary.core.TimelineEvent
import com.mohamedrejeb.richeditor.annotation.ExperimentalRichTextApi
import com.mohamedrejeb.richeditor.document.RichTextBlock
import com.mohamedrejeb.richeditor.document.RichTextBlockType
import com.mohamedrejeb.richeditor.document.RichTextDocument
import com.mohamedrejeb.richeditor.document.RichTextSpanMark
import com.mohamedrejeb.richeditor.model.RichSpanStyle
import com.mohamedrejeb.richeditor.model.RichTextConfig
import com.mohamedrejeb.richeditor.model.RichTextState

// The composer's rich text, on compose-rich-editor's RichTextState: formatting shows as it's
// typed, and becomes Matrix HTML or WhatsApp's markers when sent.
//
// The editor has no quotes or code blocks of its own, so they are paragraphs carrying an indent
// of their own ([QuoteIndent], [CodeBlockIndent]) that nothing else sets; a code block's text is
// also inline code, so it shows in monospace. Inline code is [MonoCode] rather than the editor's
// own code span, which keeps the body font.

/** Marks a paragraph as a quote (it's indented, with a bar drawn beside it). */
val QuoteIndent = TextIndent(firstLine = 14.sp, restLine = 14.sp)

/** Marks a paragraph as a line of a code block. */
val CodeBlockIndent = TextIndent(firstLine = 6.sp, restLine = 6.sp)

/** Inline code: monospace on a tinted background (the editor config's code colours). */
object MonoCode : RichSpanStyle {
    override fun getSpanStyle(config: RichTextConfig) =
        SpanStyle(fontFamily = FontFamily.Monospace, color = config.codeSpanColor)

    override fun DrawScope.drawCustomStyle(
        layoutResult: TextLayoutResult,
        textRange: TextRange,
        config: RichTextConfig,
        topPadding: Float,
        startPadding: Float,
    ) {
        val end = textRange.end.coerceAtMost(layoutResult.layoutInput.text.length)
        if (textRange.start >= end) return
        val path = layoutResult.getPathForRange(textRange.start, end)
        translate(startPadding, topPadding) { drawPath(path, config.codeSpanBackgroundColor) }
    }
}

private val Bold = SpanStyle(fontWeight = FontWeight.Bold)
private val Italic = SpanStyle(fontStyle = FontStyle.Italic)
private val Strikethrough = SpanStyle(textDecoration = TextDecoration.LineThrough)

/** The formats of the toolbar and the selection menu. */
enum class TextFormat { Bold, Italic, Strikethrough, Code }

private fun TextFormat.spanStyle(): SpanStyle? = when (this) {
    TextFormat.Bold -> Bold
    TextFormat.Italic -> Italic
    TextFormat.Strikethrough -> Strikethrough
    TextFormat.Code -> null
}

/** Whether [format] applies at the cursor (or to the whole selection). */
fun RichTextState.has(format: TextFormat): Boolean = when (format) {
    TextFormat.Bold -> (currentSpanStyle.fontWeight?.weight ?: 400) >= 600
    TextFormat.Italic -> currentSpanStyle.fontStyle == FontStyle.Italic
    TextFormat.Strikethrough -> currentSpanStyle.textDecoration?.contains(TextDecoration.LineThrough) == true
    TextFormat.Code -> isRichSpan(MonoCode::class) || isRichSpan(RichSpanStyle.Code::class)
}

/** Turns [format] on or off for the selection, or for what's typed next. */
fun RichTextState.toggle(format: TextFormat) {
    val style = format.spanStyle()
    when {
        style != null -> toggleSpanStyle(style)
        isRichSpan(RichSpanStyle.Code::class) -> removeRichSpan(RichSpanStyle.Code())
        else -> toggleRichSpan(MonoCode)
    }
}

/** Kinds of paragraph the toolbar switches between. */
enum class BlockFormat { Quote, CodeBlock }

/** Whether the cursor's paragraph is a quote or a code block. */
fun RichTextState.has(format: BlockFormat): Boolean {
    val wanted = if (format == BlockFormat.Quote) QuoteIndent else CodeBlockIndent
    val block = toRichTextDocument().blocks.getOrNull(paragraphIndexAt(toText(), selection.min))
    return block != null && block.type == RichTextBlockType.Paragraph && block.textIndent == wanted
}

/**
 * Makes the selected paragraphs (or the cursor's) quotes or code, or plain again when the first
 * of them already is one. Rebuilt from the document: the editor's own paragraph-style calls apply
 * to the paragraph before the cursor when it starts an empty line.
 */
fun RichTextState.toggle(format: BlockFormat) {
    val text = toText()
    val first = paragraphIndexAt(text, selection.min)
    val last = paragraphIndexAt(text, selection.max)
    val document = toRichTextDocument()
    val wanted = if (format == BlockFormat.Quote) QuoteIndent else CodeBlockIndent
    val on = document.blocks.getOrNull(first)?.let { it.type == RichTextBlockType.Paragraph && it.textIndent == wanted } != true
    val blocks = document.blocks.mapIndexed { index, block ->
        if (index !in first..last) block else block.withKind(if (on) format else null)
    }
    setRichTextDocument(RichTextDocument(blocks), selection)
}

/** Which paragraph (line of [text], the editor's text) offset [at] is in. */
private fun paragraphIndexAt(text: String, at: Int): Int {
    var count = 0
    for (i in 0 until at.coerceAtMost(text.length)) if (text[i] == '\n') count++
    return count
}

/** [block] as a plain paragraph, a quote or a code line. */
private fun RichTextBlock.withKind(format: BlockFormat?): RichTextBlock {
    val plainMarks = spans.filterNot { it is RichTextSpanMark.Custom && it.style == MonoCode }
    return when (format) {
        null -> copy(type = RichTextBlockType.Paragraph, textIndent = null, spans = if (textIndent == CodeBlockIndent) plainMarks else spans)
        BlockFormat.Quote -> copy(type = RichTextBlockType.Paragraph, textIndent = QuoteIndent, spans = if (textIndent == CodeBlockIndent) plainMarks else spans)
        BlockFormat.CodeBlock -> copy(
            type = RichTextBlockType.Paragraph,
            textIndent = CodeBlockIndent,
            spans = if (text.isEmpty()) emptyList() else listOf(RichTextSpanMark.Custom(text.indices, MonoCode)),
        )
    }
}

/** Makes the selection a link to [url]; with nothing selected, adds [text] as one. */
fun RichTextState.link(text: String, url: String) {
    if (selection.collapsed) {
        addLink(text = text.ifBlank { url }, url = url)
    } else {
        addLinkToSelection(url)
    }
}

// --- Loading --------------------------------------------------------------------------------

/** Replaces the content with plain [text] (one paragraph per line), the cursor at the end. */
fun RichTextState.loadPlain(text: String) {
    setRichTextDocument(RichTextDocument(text.split('\n').map { RichTextBlock(text = it) }))
}

/** Replaces the content with [html] (a message's or a draft's), the cursor at the end. */
fun RichTextState.loadHtml(html: String) {
    setRichTextDocument(htmlToDocument(html))
}

/** [html] (a message's or a draft's) as the editor's document. */
fun htmlToDocument(html: String): RichTextDocument = HtmlReader(html).read()

/** Loads the chat's draft ([Drafts]): with its formatting if it has any. */
fun RichTextState.loadDraft(drafts: Drafts, key: String) {
    val html = drafts.html(key)
    if (html != null) loadHtml(html) else loadPlain(drafts.get(key))
}

/**
 * Keeps [editor]'s text as the chat's draft: the plain text (shown in the chat list) and, if it's
 * formatted, the HTML it's restored from.
 */
fun saveDraft(drafts: Drafts, key: String, editor: RichTextState) {
    val document = editor.toRichTextDocument()
    if (document.isFormatted()) {
        drafts.set(key, document.toPlainBody(), document.toMatrixHtml())
    } else {
        drafts.set(key, editor.toText())
    }
}

/** The formatting of a text message (to edit it), as HTML; `null` if it has none. */
fun TimelineEvent.formattedText(): String? = when (val body = (content as? EventContent.Message)?.body) {
    is MessageBody.Text -> body.html
    is MessageBody.Emote -> body.html
    is MessageBody.Notice -> body.html
    else -> null
}

/** Adds [text] at the cursor (replacing a selection), as if typed. */
fun RichTextState.insertAtCursor(text: String) = replaceSelectedText(text)

/** Deletes the selection, or the character (a whole emoji, with its modifiers) before the cursor. */
fun RichTextState.deleteBeforeCursor() {
    if (!selection.collapsed) {
        removeSelectedText()
        return
    }
    val end = selection.start
    if (end == 0) return
    val start = previousCharacterStart(annotatedString.text, end)
    removeTextRange(TextRange(start, end))
}

/**
 * A composer's editor. Addresses stay text as typed or pasted: the editor would make them links
 * as it goes (on by default since compose-rich-editor 1.3), which would send every message with an
 * address in it as formatted text. Receiving apps and the timeline link them anyway.
 */
fun composerState(): RichTextState = RichTextState().apply { config.autoLinkEnabled = false }

/** Keeps the composer's text and formatting across configuration changes. */
val RichComposerSaver: Saver<RichTextState, *> = listSaver(
    save = { state ->
        val document = state.toRichTextDocument()
        listOf(document.toMatrixHtml(), state.selection.start, state.selection.end)
    },
    restore = { saved ->
        composerState().apply {
            loadHtml(saved[0] as String)
            val length = annotatedString.text.length
            selection = TextRange((saved[1] as Int).coerceIn(0, length), (saved[2] as Int).coerceIn(0, length))
        }
    },
)

// --- Typing shortcuts -------------------------------------------------------------------------

/** An inline Markdown (or WhatsApp) marker and what it turns its text into. */
private class Marker(val marker: String, val format: TextFormat)

private val MatrixMarkers = listOf(
    Marker("**", TextFormat.Bold),
    Marker("__", TextFormat.Bold),
    Marker("~~", TextFormat.Strikethrough),
    Marker("*", TextFormat.Italic),
    Marker("_", TextFormat.Italic),
    Marker("`", TextFormat.Code),
)

private val WhatsAppMarkers = listOf(
    Marker("```", TextFormat.Code),
    Marker("*", TextFormat.Bold),
    Marker("_", TextFormat.Italic),
    Marker("~", TextFormat.Strikethrough),
    Marker("`", TextFormat.Code),
)

/**
 * After one character was typed at the cursor: Markdown (or, on WhatsApp, WhatsApp's markers)
 * typed out becomes formatting, so "**bold**" turns bold as the last "*" is typed, "> " at the start
 * of a line makes it a quote and "```" a code block. Lists ("- ", "1. ") are the editor's own.
 * Returns whether the text changed.
 */
fun RichTextState.applyTypingShortcut(whatsApp: Boolean): Boolean {
    if (!selection.collapsed) return false
    val text = toText()
    val cursor = selection.min
    if (cursor == 0 || cursor > text.length) return false
    val lineStart = text.lastIndexOf('\n', cursor - 1) + 1
    val line = text.substring(lineStart, cursor)
    val paragraph = paragraphIndexAt(text, cursor)
    val block = toRichTextDocument().blocks.getOrNull(paragraph) ?: return false
    if (block.type == RichTextBlockType.Paragraph && block.textIndent == null) {
        val format = when (line) {
            "> " -> BlockFormat.Quote
            "```" -> BlockFormat.CodeBlock
            else -> null
        }
        if (format != null) {
            removeTextRange(TextRange(lineStart, cursor))
            toggle(format)
            return true
        }
    }
    if (block.textIndent == CodeBlockIndent) {
        // The closing fence typed ("```hello```"): the block already shows where it ends.
        if (!line.endsWith("```")) return false
        removeTextRange(TextRange(cursor - 3, cursor))
        return true
    }
    for (marker in if (whatsApp) WhatsAppMarkers else MatrixMarkers) {
        val open = openingOf(line, marker.marker) ?: continue
        val start = lineStart + open
        val closeAt = cursor - marker.marker.length
        removeTextRange(TextRange(closeAt, cursor))
        removeTextRange(TextRange(start, start + marker.marker.length))
        val range = TextRange(start, closeAt - marker.marker.length)
        val style = marker.format.spanStyle()
        if (style != null) addSpanStyle(style, range) else addRichSpan(MonoCode, range)
        selection = TextRange(range.end)
        // What's typed next is plain again.
        if (style != null) removeSpanStyle(style) else removeRichSpan(MonoCode)
        return true
    }
    return false
}

/**
 * Where the opening [marker] is in [line] if the line ends with a closed "[marker]text[marker]":
 * the text not empty and not starting or ending with a space, the opening marker at the start of
 * a word (so "snake_case_name" and "2*3*4" stay as they are).
 */
private fun openingOf(line: String, marker: String): Int? {
    if (!line.endsWith(marker)) return null
    val close = line.length - marker.length
    val open = line.lastIndexOf(marker, close - marker.length - 1)
    if (open < 0) return null
    val content = line.substring(open + marker.length, close)
    if (content.isEmpty() || content.first().isWhitespace() || content.last().isWhitespace()) return null
    if (marker.length < 3 && content.contains(marker)) return null
    val before = line.getOrNull(open - 1)
    if (before != null && (before.isLetterOrDigit() || before == marker[0])) return null
    // "***" and the like: the marker's own character right inside it.
    if (content.first() == marker[0] || content.last() == marker[0]) return null
    return open
}

/**
 * After Enter at the end of an empty quote or code line: that line goes and the new one is
 * plain, the way other editors leave a quote. Returns whether the text changed.
 */
fun RichTextState.leaveEmptyBlock(): Boolean {
    if (!selection.collapsed) return false
    val text = toText()
    val cursor = selection.min
    if (cursor == 0 || text.getOrNull(cursor - 1) != '\n') return false
    val paragraph = paragraphIndexAt(text, cursor)
    val document = toRichTextDocument()
    val previous = document.blocks.getOrNull(paragraph - 1) ?: return false
    val current = document.blocks.getOrNull(paragraph) ?: return false
    val marked = previous.textIndent == QuoteIndent || previous.textIndent == CodeBlockIndent
    if (!marked || previous.text.isNotEmpty() || previous.type != RichTextBlockType.Paragraph) return false
    val blocks = document.blocks.toMutableList()
    blocks[paragraph] = current.withKind(null)
    blocks.removeAt(paragraph - 1)
    setRichTextDocument(RichTextDocument(blocks), TextRange(cursor - 1))
    return true
}

// --- Sending ----------------------------------------------------------------------------------

/** What the composer sends: the text and, for Matrix, how it's formatted (see `FormattedText`). */
data class ComposedMessage(
    /** Matrix: the plain text; WhatsApp: the text with WhatsApp's markers. */
    val body: String,
    /** Matrix: the formatting as HTML. */
    val html: String?,
    /** Matrix, without [html]: [body] is read as Markdown. */
    val markdown: Boolean,
    /** Matrix: an action (`/me`). */
    val emote: Boolean,
    val mentions: List<Mention>,
)

/**
 * The message [editor] holds, written for the network: WhatsApp's markers, or Matrix HTML when
 * it's formatted. Unformatted Matrix text is sent as Markdown, as before the rich composer (so
 * links and the like typed in Markdown still work). [command]: the text command it was typed with
 * (`/me`, `/plain`, `/html`, `/spoiler`, `/shrug`, …), which changes how it's sent.
 */
fun composeMessage(editor: RichTextState, whatsApp: Boolean, mentions: List<Mention>, command: CommandSpec?): ComposedMessage {
    val document = editor.toRichTextDocument()
    val formatted = document.isFormatted()
    val typed = editor.toText().trim()
    val plain = if (formatted) document.toPlainBody() else typed
    val used = mentions.filter { plain.contains(it.text) }.distinct()
    if (whatsApp) return ComposedMessage(document.toWhatsAppMarkup(), null, markdown = false, emote = false, mentions = used)
    val html = if (formatted) document.toMatrixHtml() else null
    return when (command) {
        CommandSpec.Plain -> ComposedMessage(typed, null, markdown = false, emote = false, mentions = used)
        CommandSpec.Html -> ComposedMessage(htmlToPlain(typed), typed, markdown = false, emote = false, mentions = emptyList())
        CommandSpec.Spoiler -> ComposedMessage(
            plain,
            "<span data-mx-spoiler>" + (html ?: escapedHtml(plain).replace("\n", "<br>")) + "</span>",
            markdown = false,
            emote = false,
            mentions = used,
        )
        // Markdown as typed for messages and actions; the faces of /shrug and the like have
        // characters Markdown would eat.
        else -> ComposedMessage(
            plain,
            html,
            markdown = !formatted && (command == null || command == CommandSpec.Me || command == CommandSpec.Send),
            emote = command == CommandSpec.Me,
            mentions = used,
        )
    }
}

/** The text of [html] (lines kept), e.g. the plain body of a message sent with /html. */
fun htmlToPlain(html: String): String = htmlToDocument(html).toPlainBody()

/** Whether the text has any formatting (else it's sent as typed). */
fun RichTextDocument.isFormatted(): Boolean = blocks.any { block ->
    block.type != RichTextBlockType.Paragraph ||
        block.textIndent == QuoteIndent ||
        block.textIndent == CodeBlockIndent ||
        block.spans.any { it.inline() != null }
}

/** Inline formats a mark stands for, outermost first; `null` for what isn't sent. */
private sealed class Inline(val order: Int) {
    class Link(val url: String) : Inline(0) {
        override fun equals(other: Any?) = other is Link && other.url == url
        override fun hashCode() = url.hashCode()
    }
    data object Bold : Inline(1)
    data object Italic : Inline(2)
    data object Strike : Inline(3)
    data object Underline : Inline(4)
    data object Code : Inline(5)
}

private fun RichTextSpanMark.inline(): Inline? = when (this) {
    is RichTextSpanMark.Bold -> Inline.Bold
    is RichTextSpanMark.FontWeight -> if (weight >= 600) Inline.Bold else null
    is RichTextSpanMark.Italic -> Inline.Italic
    is RichTextSpanMark.Strikethrough -> Inline.Strike
    is RichTextSpanMark.Underline -> Inline.Underline
    is RichTextSpanMark.CodeSpan -> Inline.Code
    is RichTextSpanMark.Custom -> if (style == MonoCode) Inline.Code else null
    is RichTextSpanMark.Link -> Inline.Link(url)
    else -> null
}

/** [block]'s text in pieces, each with the formats over it (outermost first). */
private fun runs(block: RichTextBlock): List<Pair<String, List<Inline>>> {
    val text = block.text
    if (text.isEmpty()) return emptyList()
    val marks = block.spans.mapNotNull { mark -> mark.inline()?.let { mark.range to it } }
    val cuts = sortedSetOf(0, text.length)
    marks.forEach { (range, _) ->
        cuts += range.first.coerceIn(0, text.length)
        cuts += (range.last + 1).coerceIn(0, text.length)
    }
    return cuts.zipWithNext().filter { (a, b) -> a < b }.map { (a, b) ->
        val formats = marks.filter { (range, _) -> range.first <= a && b - 1 <= range.last }
            .map { it.second }
            .distinct()
            .sortedBy { it.order }
        text.substring(a, b) to formats
    }
}

/** Groups of consecutive blocks sent together: a paragraph line, a list, a quote, code. */
private sealed interface Group {
    class Line(val block: RichTextBlock) : Group
    class Items(val blocks: List<RichTextBlock>) : Group
    class Quote(val blocks: List<RichTextBlock>) : Group
    class Code(val blocks: List<RichTextBlock>) : Group
}

private fun RichTextDocument.groups(): List<Group> {
    val groups = mutableListOf<Group>()
    var index = 0
    val all = blocks
    fun takeWhile(predicate: (RichTextBlock) -> Boolean): List<RichTextBlock> {
        val taken = mutableListOf<RichTextBlock>()
        while (index < all.size && predicate(all[index])) taken += all[index++]
        return taken
    }
    while (index < all.size) {
        val block = all[index]
        groups += when {
            block.type is RichTextBlockType.ListItem -> Group.Items(takeWhile { it.type is RichTextBlockType.ListItem })
            block.textIndent == QuoteIndent -> Group.Quote(takeWhile { it.type == RichTextBlockType.Paragraph && it.textIndent == QuoteIndent })
            block.textIndent == CodeBlockIndent -> Group.Code(takeWhile { it.type == RichTextBlockType.Paragraph && it.textIndent == CodeBlockIndent })
            else -> Group.Line(all[index++])
        }
    }
    return groups
}

/** The text as Matrix HTML (`formatted_body`). */
fun RichTextDocument.toMatrixHtml(): String {
    val html = StringBuilder()
    var lineBefore = false
    for (group in trimmed().groups()) {
        when (group) {
            is Group.Line -> {
                if (lineBefore) html.append("<br>")
                appendHtmlInline(html, group.block)
                lineBefore = true
                continue
            }
            is Group.Items -> appendHtmlList(html, group.blocks)
            is Group.Quote -> {
                html.append("<blockquote>")
                group.blocks.forEachIndexed { i, block ->
                    if (i > 0) html.append("<br>")
                    appendHtmlInline(html, block)
                }
                html.append("</blockquote>")
            }
            is Group.Code -> {
                html.append("<pre><code>")
                html.append(group.blocks.joinToString("\n") { escapedHtml(it.text) })
                html.append("</code></pre>")
            }
        }
        lineBefore = false
    }
    return html.toString()
}

private fun appendHtmlInline(html: StringBuilder, block: RichTextBlock) {
    val open = mutableListOf<Inline>()
    fun close(format: Inline) {
        html.append(
            when (format) {
                is Inline.Link -> "</a>"
                Inline.Bold -> "</strong>"
                Inline.Italic -> "</em>"
                Inline.Strike -> "</del>"
                Inline.Underline -> "</u>"
                Inline.Code -> "</code>"
            },
        )
    }
    for ((piece, formats) in runs(block)) {
        val common = open.zip(formats).takeWhile { (a, b) -> a == b }.size
        while (open.size > common) close(open.removeAt(open.lastIndex))
        for (format in formats.drop(common)) {
            html.append(
                when (format) {
                    is Inline.Link -> "<a href=\"${escapedHtml(format.url)}\">"
                    Inline.Bold -> "<strong>"
                    Inline.Italic -> "<em>"
                    Inline.Strike -> "<del>"
                    Inline.Underline -> "<u>"
                    Inline.Code -> "<code>"
                },
            )
            open += format
        }
        html.append(escapedHtml(piece))
    }
    while (open.isNotEmpty()) close(open.removeAt(open.lastIndex))
}

/** Nested `<ul>`/`<ol>` for consecutive list items (their indent is the depth). */
private fun appendHtmlList(html: StringBuilder, items: List<RichTextBlock>) {
    // The lists open, innermost last: ordered or not.
    val stack = mutableListOf<Boolean>()
    for (item in items) {
        val type = item.type as RichTextBlockType.ListItem
        val depth = type.indent + 1
        while (stack.size > depth) {
            html.append(if (stack.removeAt(stack.lastIndex)) "</li></ol>" else "</li></ul>")
        }
        if (stack.size == depth && stack.last() != type.ordered) {
            html.append(if (stack.removeAt(stack.lastIndex)) "</li></ol>" else "</li></ul>")
        }
        if (stack.size == depth) {
            html.append("</li>")
        }
        while (stack.size < depth) {
            val ordered = if (stack.size == depth - 1) type.ordered else false
            val start = type.startNumber?.takeIf { ordered && stack.size == depth - 1 && it != 1 }
            html.append(if (ordered) (if (start != null) "<ol start=\"$start\">" else "<ol>") else "<ul>")
            stack += ordered
        }
        html.append("<li>")
        appendHtmlInline(html, item)
    }
    while (stack.isNotEmpty()) html.append(if (stack.removeAt(stack.lastIndex)) "</li></ol>" else "</li></ul>")
}

/** The plain text sent with the HTML (Matrix `body`): lists, quotes and links written out. */
fun RichTextDocument.toPlainBody(): String = writeOut(Markup.Plain)

/** The text written with WhatsApp's markers (`*bold*`, `_italic_`, `~strike~`, `` `code` ``). */
fun RichTextDocument.toWhatsAppMarkup(): String = writeOut(Markup.WhatsApp)

private enum class Markup { Plain, WhatsApp }

private fun RichTextDocument.writeOut(markup: Markup): String {
    val lines = mutableListOf<String>()
    for (group in trimmed().groups()) {
        when (group) {
            is Group.Line -> lines += inlineText(group.block, markup)
            is Group.Quote -> group.blocks.forEach { lines += "> " + inlineText(it, markup) }
            is Group.Code -> {
                val code = group.blocks.joinToString("\n") { it.text }
                lines += if (markup == Markup.WhatsApp) "```$code```" else code
            }
            is Group.Items -> {
                // Numbers per depth, restarting when a shallower item comes.
                val numbers = mutableMapOf<Int, Int>()
                for (item in group.blocks) {
                    val type = item.type as RichTextBlockType.ListItem
                    numbers.keys.filter { it > type.indent }.forEach(numbers::remove)
                    val bullet = if (type.ordered) {
                        val number = type.startNumber ?: ((numbers[type.indent] ?: 0) + 1)
                        numbers[type.indent] = number
                        "$number. "
                    } else {
                        numbers.remove(type.indent)
                        "- "
                    }
                    lines += "  ".repeat(type.indent) + bullet + inlineText(item, markup)
                }
            }
        }
    }
    return lines.joinToString("\n")
}

/** A block's text with WhatsApp's markers (or none) and links written out as "text (url)". */
private fun inlineText(block: RichTextBlock, markup: Markup): String {
    val out = StringBuilder()
    val pieces = runs(block)
    var index = 0
    while (index < pieces.size) {
        // The pieces of one link (or of the text between links) together.
        val link = pieces[index].second.firstOrNull { it is Inline.Link } as Inline.Link?
        var end = index + 1
        while (end < pieces.size && pieces[end].second.firstOrNull { it is Inline.Link } == link) end++
        val segment = pieces.subList(index, end)
        out.append(markers(segment, markup))
        if (link != null && segment.joinToString("") { it.first }.trim() != link.url) {
            out.append(" (").append(link.url).append(')')
        }
        index = end
    }
    return out.toString()
}

/** [pieces] with WhatsApp's markers around each format's runs (spaces kept outside them). */
private fun markers(pieces: List<Pair<String, List<Inline>>>, markup: Markup): String {
    val text = pieces.joinToString("") { it.first }
    if (markup == Markup.Plain) return text
    // Where each piece starts in text.
    val starts = pieces.runningFold(0) { at, piece -> at + piece.first.length }
    val opens = sortedMapOf<Int, MutableList<Inline>>()
    val closes = sortedMapOf<Int, MutableList<Inline>>()
    val formats = listOf(Inline.Code, Inline.Bold, Inline.Italic, Inline.Strike)
    for (format in formats) {
        var i = 0
        while (i < pieces.size) {
            // Inside code, WhatsApp shows other markers as they are.
            val inCode = Inline.Code in pieces[i].second && format != Inline.Code
            if (format !in pieces[i].second || inCode) {
                i++
                continue
            }
            var j = i
            while (j < pieces.size && format in pieces[j].second && !(Inline.Code in pieces[j].second && format != Inline.Code)) j++
            var start = starts[i]
            var end = starts[j]
            while (start < end && text[start].isWhitespace()) start++
            while (end > start && text[end - 1].isWhitespace()) end--
            if (start < end) {
                opens.getOrPut(start) { mutableListOf() } += format
                closes.getOrPut(end) { mutableListOf() } += format
            }
            i = j
        }
    }
    val out = StringBuilder()
    for (at in 0..text.length) {
        closes[at]?.sortedByDescending { it.order }?.forEach { out.append(whatsAppMarker(it)) }
        opens[at]?.sortedBy { it.order }?.forEach { out.append(whatsAppMarker(it)) }
        if (at < text.length) out.append(text[at])
    }
    return out.toString()
}

private fun whatsAppMarker(format: Inline) = when (format) {
    Inline.Bold -> "*"
    Inline.Italic -> "_"
    Inline.Strike -> "~"
    Inline.Code -> "`"
    else -> ""
}

/** Without the empty lines at the start and the end (the editor keeps one while typing). */
private fun RichTextDocument.trimmed(): RichTextDocument {
    fun RichTextBlock.blank() = text.isBlank() && type == RichTextBlockType.Paragraph
    val first = blocks.indexOfFirst { !it.blank() }
    if (first < 0) return RichTextDocument.empty()
    val last = blocks.indexOfLast { !it.blank() }
    return RichTextDocument(blocks.subList(first, last + 1))
}

private fun escapedHtml(text: String): String {
    val out = StringBuilder(text.length)
    for (c in text) {
        when (c) {
            '&' -> out.append("&amp;")
            '<' -> out.append("&lt;")
            '>' -> out.append("&gt;")
            '"' -> out.append("&quot;")
            '\'' -> out.append("&#39;")
            else -> out.append(c)
        }
    }
    return out.toString()
}

// --- Reading HTML -------------------------------------------------------------------------------

/**
 * Reads the HTML of a message being edited (or of a draft) into the editor's document: Matrix's
 * HTML subset and what the core makes of WhatsApp's markers. People mentioned (links to them)
 * come back as the "@Name" typed, rooms and custom emoji as their text, so editing sends them as
 * references again; other tags keep their text.
 */
private class HtmlReader(private val html: String) {
    private val blocks = mutableListOf<RichTextBlock>()
    private val text = StringBuilder()
    private val marks = mutableListOf<RichTextSpanMark>()

    /** Inline formats open, with where they started in the current block. */
    private class Open(val tag: String, val format: Inline?, var start: Int)
    private val open = mutableListOf<Open>()

    private class ListContext(val ordered: Boolean, val start: Int, var items: Int = 0)
    private val lists = mutableListOf<ListContext>()

    /** The current list item's block type, if in one. */
    private var item: RichTextBlockType.ListItem? = null
    private var quotes = 0
    private var pre = 0
    /** Inside an element whose content isn't shown (reply fallbacks, scripts). */
    private var skipping = 0
    /** A link to a person was opened: their name is typed with an "@". */
    private var mention = false

    fun read(): RichTextDocument {
        var i = 0
        while (i < html.length) {
            if (html[i] == '<') {
                if (html.startsWith("<!--", i)) {
                    val end = html.indexOf("-->", i + 4)
                    i = if (end < 0) html.length else end + 3
                    continue
                }
                val end = tagEnd(i)
                if (end > i && tag(html.substring(i + 1, end))) {
                    i = end + 1
                    continue
                }
                if (skipping == 0) append("<")
                i++
                continue
            }
            val next = html.indexOf('<', i).let { if (it < 0) html.length else it }
            if (skipping == 0) append(decodeEntities(html.substring(i, next)))
            i = next
        }
        endBlock(force = false)
        while (blocks.size > 1 && blocks.last().text.isEmpty() && blocks.last().type == RichTextBlockType.Paragraph) {
            blocks.removeAt(blocks.lastIndex)
        }
        return RichTextDocument(blocks.ifEmpty { listOf(RichTextBlock(text = "")) })
    }

    /** Where the tag starting at [start] ends ('>' outside quotes), or -1. */
    private fun tagEnd(start: Int): Int {
        var quote: Char? = null
        for (i in start + 1 until html.length) {
            val c = html[i]
            when {
                quote != null -> if (c == quote) quote = null
                c == '"' || c == '\'' -> quote = c
                c == '>' -> return i
            }
        }
        return -1
    }

    /** Handles the tag `<body>`; `false` if it isn't one. */
    private fun tag(body: String): Boolean {
        val closing = body.startsWith("/")
        val rest = body.removePrefix("/").trimEnd('/', ' ')
        val name = rest.takeWhile { it.isLetterOrDigit() || it == '-' }.lowercase()
        if (name.isEmpty() || !rest[0].isLetter()) return false
        val attributes = if (closing) emptyMap() else attributes(rest.substring(name.length))
        if (name in setOf("mx-reply", "script", "style")) {
            skipping = (skipping + if (closing) -1 else 1).coerceAtLeast(0)
            return true
        }
        if (skipping > 0) return true
        if (closing) close(name) else open(name, attributes)
        return true
    }

    private fun open(name: String, attributes: Map<String, String>) {
        when (name) {
            "br" -> endBlock(force = true)
            "p", "div", "h1", "h2", "h3", "h4", "h5", "h6", "hr", "tr", "table" -> {
                endBlock(force = false)
                if (name.length == 2 && name[0] == 'h' && name[1].isDigit()) openInline(name, Inline.Bold)
            }
            "blockquote" -> {
                endBlock(force = false)
                quotes++
            }
            "pre" -> {
                endBlock(force = false)
                pre++
            }
            "ul", "ol" -> {
                endBlock(force = false)
                val start = attributes["start"]?.toIntOrNull() ?: 1
                lists += ListContext(ordered = name == "ol", start = start)
            }
            "li" -> {
                endBlock(force = false)
                val list = lists.lastOrNull()
                if (list != null) {
                    list.items++
                    val restart = list.start.takeIf { list.ordered && list.items == 1 && it != 1 }
                    item = RichTextBlockType.ListItem(ordered = list.ordered, indent = lists.size - 1, startNumber = restart)
                }
            }
            "strong", "b" -> openInline(name, Inline.Bold)
            "em", "i", "cite" -> openInline(name, Inline.Italic)
            "del", "s", "strike" -> openInline(name, Inline.Strike)
            "u", "ins" -> openInline(name, Inline.Underline)
            "code" -> openInline(name, if (pre > 0) null else Inline.Code)
            "a" -> {
                val href = attributes["href"].orEmpty()
                // WhatsApp mentions as the core shows them: "@Name", sent as a mention again.
                val kind = if ("data-wa-mention" in attributes) '@' else referenceKind(href)
                when (kind) {
                    '@' -> {
                        mention = true
                        openInline(name, null)
                    }
                    '#' -> openInline(name, null)
                    else -> openInline(name, href.takeIf { it.isNotBlank() }?.let { Inline.Link(it) })
                }
            }
            "img" -> attributes["alt"]?.takeIf { it.isNotBlank() }?.let(::append)
            else -> Unit
        }
    }

    private fun close(name: String) {
        when (name) {
            "p", "div", "tr", "table" -> endBlock(force = false)
            "h1", "h2", "h3", "h4", "h5", "h6" -> {
                closeInline(name)
                endBlock(force = false)
            }
            "blockquote" -> {
                endBlock(force = false)
                quotes = (quotes - 1).coerceAtLeast(0)
            }
            "pre" -> {
                endBlock(force = false)
                pre = (pre - 1).coerceAtLeast(0)
            }
            "ul", "ol" -> {
                endBlock(force = false)
                if (lists.isNotEmpty()) lists.removeAt(lists.lastIndex)
                item = null
            }
            "li" -> {
                endBlock(force = false)
                item = null
            }
            "a" -> {
                mention = false
                closeInline(name)
            }
            else -> closeInline(name)
        }
    }

    /** '@' for a link to a person, '#' for one to a room, else null (an ordinary link). */
    private fun referenceKind(href: String): Char? {
        val id = when {
            href.startsWith("https://matrix.to/#/") -> href.removePrefix("https://matrix.to/#/").substringBefore('?')
            href.startsWith("matrix:u/") -> "@"
            href.startsWith("matrix:r/") || href.startsWith("matrix:roomid/") -> "#"
            else -> return null
        }
        return when {
            id.startsWith("@") || id.startsWith("%40") -> '@'
            (id.startsWith("#") || id.startsWith("%23") || id.startsWith("!")) && '/' !in id -> '#'
            else -> null
        }
    }

    private fun openInline(tag: String, format: Inline?) {
        open += Open(tag, format, text.length)
    }

    private fun closeInline(tag: String) {
        val index = open.indexOfLast { it.tag == tag }
        if (index < 0) return
        val closed = open.removeAt(index)
        mark(closed)
    }

    private fun mark(open: Open) {
        val format = open.format ?: return
        if (text.length <= open.start) return
        val range = open.start until text.length
        marks += when (format) {
            is Inline.Link -> RichTextSpanMark.Link(range, format.url)
            Inline.Bold -> RichTextSpanMark.Bold(range)
            Inline.Italic -> RichTextSpanMark.Italic(range)
            Inline.Strike -> RichTextSpanMark.Strikethrough(range)
            Inline.Underline -> RichTextSpanMark.Underline(range)
            Inline.Code -> RichTextSpanMark.Custom(range, MonoCode)
        }
    }

    private fun append(chunk: String) {
        if (pre > 0) {
            chunk.split('\n').forEachIndexed { index, line ->
                if (index > 0) endBlock(force = true)
                text.append(line)
            }
            return
        }
        var piece = chunk.replace('\n', ' ').replace('\t', ' ')
        // Spaces between block tags aren't text.
        if (text.isEmpty() && piece.isBlank()) return
        if (mention) {
            if (!piece.startsWith("@")) piece = "@$piece"
            mention = false
        }
        text.append(piece)
    }

    /** Ends the current block; [force]: even if it's empty (a line break). */
    private fun endBlock(force: Boolean) {
        if (!force && text.isEmpty()) return
        open.forEach(::mark)
        val content = text.toString()
        val block = when {
            item != null -> RichTextBlock(text = content, type = item!!, spans = marks.toList())
            pre > 0 -> RichTextBlock(
                text = content,
                textIndent = CodeBlockIndent,
                spans = if (content.isEmpty()) emptyList() else listOf(RichTextSpanMark.Custom(content.indices, MonoCode)),
            )
            quotes > 0 -> RichTextBlock(text = content, textIndent = QuoteIndent, spans = marks.toList())
            else -> RichTextBlock(text = content, spans = marks.toList())
        }
        blocks += block
        // A list item's later lines (after a <br>) are its own lines, not new items.
        item = item?.let { RichTextBlockType.ListItem(ordered = it.ordered, indent = it.indent) }
        text.clear()
        marks.clear()
        open.forEach { it.start = 0 }
    }

    private fun attributes(source: String): Map<String, String> {
        val found = mutableMapOf<String, String>()
        ATTRIBUTE.findAll(source).forEach { match ->
            val value = match.groupValues[2].ifEmpty { match.groupValues[3].ifEmpty { match.groupValues[4] } }
            found[match.groupValues[1].lowercase()] = decodeEntities(value)
        }
        return found
    }

    private companion object {
        val ATTRIBUTE = Regex("""([a-zA-Z_:][-a-zA-Z0-9_:.]*)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+)))?""")
        val ENTITY = Regex("""&(#[0-9]+|#[xX][0-9a-fA-F]+|[a-zA-Z]+);""")
        val NAMED = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ")

        fun decodeEntities(text: String): String {
            if ('&' !in text) return text
            return ENTITY.replace(text) { match ->
                val name = match.groupValues[1]
                when {
                    name.startsWith("#x") || name.startsWith("#X") ->
                        name.substring(2).toIntOrNull(16)?.let { String(Character.toChars(it)) } ?: match.value
                    name.startsWith("#") -> name.substring(1).toIntOrNull()?.let { String(Character.toChars(it)) } ?: match.value
                    else -> NAMED[name] ?: match.value
                }
            }
        }
    }
}
