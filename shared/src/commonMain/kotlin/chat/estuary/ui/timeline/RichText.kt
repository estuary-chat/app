package chat.estuary.ui.timeline

import chat.estuary.app.LocalApp
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import chat.estuary.ui.common.LruCache
import chat.estuary.ui.common.SelectableWithMouse
import chat.estuary.ui.media.LocalMessageGestures
import chat.estuary.ui.common.htmlToAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import chat.estuary.core.NetworkKind
import chat.estuary.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * A message's text: its formatting when it has some ([html], already sanitized by the core to a
 * safe subset of tags; nothing here can run scripts), otherwise plain [text] with clickable web
 * links. In a Matrix chat, links to people, rooms and messages show as references ("pills") with
 * their names and pictures, like other Matrix clients show them. In a WhatsApp chat, mentions of
 * people and groups (named by the core) show as pills the same way. Holding a link (or a
 * right-click) offers what can be done with it ([LinkMenu]). Also for other text people write, as
 * a chat's description ([maxLines], [modifier]). A long text can be cut short, with a button for
 * the rest ([readMore]).
 */
@Composable
fun MessageText(
    text: String,
    html: String?,
    style: TextStyle,
    color: Color = Color.Unspecified,
    fontStyle: FontStyle? = null,
    prefix: String = "",
    maxLines: Int = Int.MAX_VALUE,
    modifier: Modifier = Modifier,
    readMore: Boolean = false,
) {
    val linkColor = MaterialTheme.colorScheme.primary
    val matrixLinks = LocalMatrixLinks.current
    val uriHandler = LocalUriHandler.current
    val app = LocalApp.current
    val bubbleChat = LocalBubbleExtras.current?.chat
    // Names and pictures are looked up for the Matrix chat being shown.
    val chat = bubbleChat?.takeIf { matrixLinks != null && it.network == NetworkKind.MATRIX }
    // WhatsApp mentions come named; their pills open the person's profile or the group.
    val whatsAppChat = bubbleChat?.takeIf { it.network == NetworkKind.WHATS_APP }
    val mentionState = remember { WhatsAppMentionState() }
    val texts = PillTexts(
        message = stringResource(Res.string.link_pill_message),
        room = stringResource(Res.string.link_pill_room),
        messageIn = stringResource(Res.string.link_pill_message_in),
        messageFrom = stringResource(Res.string.link_pill_message_from),
        withExcerpt = stringResource(Res.string.link_pill_excerpt),
    )
    val parsed = remember(text, html, matrixLinks != null, chat != null, whatsAppChat != null) {
        val key = ParsedKey(text, html, pillify = matrixLinks != null, matrixChat = chat != null, whatsApp = whatsAppChat != null)
        parsedMessages[key] ?: parseLinks(text, html, key.pillify, key.matrixChat, key.whatsApp).also { parsedMessages.put(key, it) }
    }
    if (chat != null && parsed.sources.isNotEmpty()) {
        LaunchedEffect(parsed, chat) {
            parsed.sources.forEach { MatrixReferences.request(app, chat, it.link) }
        }
    }
    // Read here, so the pills update when their lookups finish.
    val known = parsed.sources.map { source -> chat?.let { MatrixReferences.peek(it, source.link) } }
    val pills = remember(parsed, known, chat, texts) {
        parsed.mentionPills ?: parsed.sources.mapIndexed { index, source ->
            // IDs written out become pills once found; until then (or if never) clickable IDs.
            if (source.written && known[index]?.name == null) null else pillFor(source, known[index], chat, texts)
        }
    }
    // Quotes: muted text with a bar along their start (Quotes.kt).
    val quoteColor = (if (color != Color.Unspecified) color else LocalContentColor.current).copy(alpha = 0.72f)
    val barColor = linkColor.copy(alpha = 0.6f)
    val openUrl = { url: String -> runCatching { uriHandler.openUri(url) }.let { } }
    // A web address: a Matrix link in the app, where it can.
    val openAny = { url: String ->
        val link = parseMatrixLink(url)
        if (link == null || matrixLinks?.open(link) != true) openUrl(url)
    }
    val annotated = remember(parsed, pills, linkColor, prefix, matrixLinks, whatsAppChat, quoteColor) {
        val styles = LinkStyles(
            web = TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)),
            id = TextLinkStyles(SpanStyle(color = linkColor, fontWeight = FontWeight.Medium)),
            pill = TextLinkStyles(
                SpanStyle(color = linkColor, fontWeight = FontWeight.Medium, background = linkColor.copy(alpha = 0.12f)),
            ),
        )
        // Matrix links (people, rooms, messages) and WhatsApp mentions open in the app; the rest
        // in the browser.
        val open: (PillLink, String?) -> Unit = { link, url ->
            val opened = when (link) {
                is PillLink.Matrix -> matrixLinks?.open(link.link) == true
                is PillLink.WhatsApp -> whatsAppChat?.let { chat ->
                    openWhatsAppMention(app, chat, link.mention, mentionState)
                    true
                } == true
            }
            if (!opened && url != null) openUrl(url)
        }
        val listener = LinkInteractionListener { annotation ->
            (annotation as? LinkAnnotation.Url)?.url?.let(openAny)
        }
        val body = if (parsed.html != null) {
            renderHtml(parsed.html, parsed.anchors, pills, styles, listener, open)
        } else {
            linkify(text, parsed.tokens, pills, styles, matrixLinks != null, open)
        }
        val quoted = body.withQuotes(quoteColor)
        if (prefix.isEmpty()) quoted else AnnotatedString(prefix) + quoted
    }
    val accountId = chat?.accountId ?: whatsAppChat?.accountId
    val pictures = remember(pills, parsed, accountId) {
        val emoji = if (accountId != null) emojiPictures(parsed.emoji, accountId) else emptyMap()
        pillPictures(pills, accountId) + emoji
    }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var held by remember { mutableStateOf<String?>(null) }
    val gestures = LocalMessageGestures.current
    fun hold(url: String) {
        when {
            gestures?.selecting == true -> gestures.onToggleSelect()
            // A mention without an address: the message's own actions.
            url.isEmpty() -> gestures?.onLongPress?.invoke()
            else -> held = url
        }
    }
    // With a mouse, part of a message can be selected and copied (touch: a long press selects
    // whole messages instead).
    val shown = @Composable { lines: Int ->
        SelectableWithMouse {
            Text(
                annotated,
                style = style,
                color = color,
                fontStyle = fontStyle,
                inlineContent = pictures,
                onTextLayout = { layout = it },
                maxLines = lines,
                overflow = if (lines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis,
                modifier = modifier
                    .then(
                        if (!annotated.hasLinks) {
                            Modifier
                        } else {
                            Modifier.holdLinks(
                                linkAt = { linkAt(annotated, layout, it) },
                                // The message around it answers right-clicks, before this sees them.
                                onHover = { url -> gestures?.linkUnderMouse = url?.takeIf { it.isNotEmpty() }?.let { { hold(it) } } },
                                onHold = ::hold,
                            )
                        },
                    )
                    .quoteBars(annotated, { layout }, barColor),
            )
        }
    }
    if (readMore && remember(annotated) { mayBeLong(annotated) }) ReadMore({ layout }, shown) else shown(maxLines)
    held?.let { url -> LinkMenu(url, onOpen = { openAny(url) }, onDismiss = { held = null }) }
    if (whatsAppChat != null) WhatsAppMentionSheet(whatsAppChat, mentionState)
}

/**
 * A message's text for a one- or two-line preview: formatted like in the chat, but links are not
 * clickable (the whole row is), and line breaks become spaces.
 */
fun previewText(prefix: String, text: String, html: String?): AnnotatedString {
    if (html == null) return AnnotatedString(prefix + text.replace('\n', ' '))
    val flat = forAndroid(html)
        .replace(ANCHOR, "")
        .replace(BREAKS, " ")
        .replace(BLOCKS, " ")
    val formatted = htmlToAnnotatedString(flat)
    // Paragraph ends can still come out as line breaks: flatten them too (same length, so the
    // styles stay where they were).
    return AnnotatedString(prefix) +
        AnnotatedString(formatted.text.replace('\n', ' '), formatted.spanStyles)
}

private val ANCHOR = Regex("""</?a\b[^>]*>""", RegexOption.IGNORE_CASE)
private val BREAKS = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
private val BLOCKS = Regex("""</?(p|div|blockquote|ul|ol|li|h[1-6])\b[^>]*>""", RegexOption.IGNORE_CASE)

/**
 * Adapts the HTML to what Android's HTML reader understands: monospace for code, line breaks in
 * preformatted blocks, and inline images (custom emoji) as their alt text.
 */
private fun forAndroid(html: String): String = html
    .replace(PRE) { match -> "<tt>" + match.groupValues[1].trimEnd('\n').replace("\n", "<br>") + "</tt><br>" }
    .replace("<code>", "<tt>")
    .replace("</code>", "</tt>")
    .replace(IMG) { match -> ALT.find(match.value)?.groupValues?.get(1).orEmpty() }

/** Tags that start or end a block of their own: a line break next to one is only layout. */
private val BLOCK_TAGS = setOf(
    "p", "div", "br", "hr", "ul", "ol", "li", "blockquote", "pre", "h1", "h2", "h3", "h4", "h5", "h6",
    "table", "thead", "tbody", "tfoot", "tr", "td", "th", "details", "summary", "mx-reply", "figure",
)

/**
 * [html] with the line breaks written in its text as `<br>`, so they show as the sender typed
 * them, as in the plain text. Many apps and bridges send a single line break of Markdown (a "soft
 * break") as it is, which HTML would show as a space. Left alone: breaks that only lay out the
 * HTML (next to a block's tag, `</p>\n<p>`), at its very start or end, and those in `<pre>`.
 */
internal fun softBreaksToBr(html: String): String {
    if ('\n' !in html) return html
    // The HTML as tags and the text between them.
    val parts = ArrayList<String>()
    var at = 0
    while (at < html.length) {
        val open = html.indexOf('<', at)
        if (open < 0) {
            parts += html.substring(at)
            break
        }
        if (open > at) parts += html.substring(at, open)
        val close = html.indexOf('>', open)
        if (close < 0) {
            parts += html.substring(open)
            break
        }
        parts += html.substring(open, close + 1)
        at = close + 1
    }
    fun isTag(part: String?) = part != null && part.startsWith("<") && part.endsWith(">")
    fun name(tag: String) = tag.removePrefix("<").removePrefix("/").takeWhile { it.isLetterOrDigit() || it == '-' }.lowercase()
    // The start or end, or a block's tag: what a break next to is only layout.
    fun edge(part: String?) = part == null || (isTag(part) && name(part) in BLOCK_TAGS)
    val out = StringBuilder(html.length + 16)
    var inPre = 0
    parts.forEachIndexed { index, part ->
        if (isTag(part)) {
            if (name(part) == "pre") inPre += if (part.startsWith("</")) -1 else 1
            out.append(part)
            return@forEachIndexed
        }
        if (inPre > 0 || '\n' !in part) {
            out.append(part)
            return@forEachIndexed
        }
        val lines = part.split('\n')
        // Whether there's text before each line (in this part), and after it.
        val textBefore = BooleanArray(lines.size)
        for (n in 1 until lines.size) textBefore[n] = textBefore[n - 1] || lines[n - 1].isNotBlank()
        val textAfter = BooleanArray(lines.size)
        for (n in lines.size - 2 downTo 0) textAfter[n] = textAfter[n + 1] || lines[n + 1].isNotBlank()
        lines.forEachIndexed { n, line ->
            if (n > 0) {
                val before = textBefore[n] || !edge(parts.getOrNull(index - 1))
                val after = lines[n].isNotBlank() || textAfter[n] || !edge(parts.getOrNull(index + 1))
                out.append(if (before && after) "<br>" else "\n")
            }
            out.append(line)
        }
    }
    return out.toString()
}

private val PARAGRAPHS = Regex("""</p\s*>\s*<p\b[^>]*>""", RegexOption.IGNORE_CASE)

/**
 * [html] with an empty line between paragraphs, as whoever wrote them left one (Markdown makes a
 * paragraph of the text after an empty line); as `<p>` alone they'd show as lines right under
 * each other.
 */
internal fun spaceParagraphs(html: String): String = html.replace(PARAGRAPHS, "<br><br>")

/**
 * Whether [html] only puts [text] in lines and paragraphs: it then shows as the text itself, with
 * every empty line its sender left (HTML makes one gap of several).
 */
internal fun onlyLines(html: String, text: String): Boolean {
    val words = StringBuilder(html.length)
    var at = 0
    for (tag in TAG.findAll(html)) {
        if (TAG_NAME.find(tag.value)?.groupValues?.get(1)?.lowercase().let { it != "p" && it != "br" }) return false
        words.append(html, at, tag.range.first).append(' ')
        at = tag.range.last + 1
    }
    words.append(html, at, html.length)
    return WORDS.findAll(decodeEntities(words.toString())).map { it.value }.toList() == WORDS.findAll(text).map { it.value }.toList()
}

private val WORDS = Regex("""\S+""")

private val PRE = Regex("""(?s)<pre[^>]*>(.*?)</pre>""")
private val IMG = Regex("""<img\b[^>]*>""", RegexOption.IGNORE_CASE)
private val ALT = Regex("""\balt="([^"]*)"""", RegexOption.IGNORE_CASE)

/** Custom emoji of an image pack (MSC2545), and the attributes read from them. */
private val EMOTICON = Regex("""<img\b[^>]*\bdata-mx-emoticon\b[^>]*>""", RegexOption.IGNORE_CASE)
private val SRC = Regex("""\bsrc\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)
private val WIDTH = Regex("""\bwidth\s*=\s*"?(\d+)""", RegexOption.IGNORE_CASE)
private val HEIGHT = Regex("""\bheight\s*=\s*"?(\d+)""", RegexOption.IGNORE_CASE)

/** Marks a custom emoji in HTML (an `<annotation>` attribute, read back as a string annotation). */
private const val EMOJI_KEY = "estuaryemoji"

/**
 * [html] with its custom emoji (`<img data-mx-emoticon src="mxc://…">`) replaced by marks where
 * their pictures go, and the emoji in order. Other images are left as they are.
 */
fun markEmoji(html: String): Pair<String, List<CustomEmoji>> {
    val emoji = mutableListOf<CustomEmoji>()
    val marked = EMOTICON.replace(html) { match ->
        val tag = match.value
        val url = SRC.find(tag)?.groupValues?.get(1)?.let(::decodeEntities)
        if (url == null || !url.startsWith("mxc://")) return@replace tag
        val alt = ALT.find(tag)?.groupValues?.get(1)?.let(::decodeEntities).orEmpty()
        val width = WIDTH.find(tag)?.groupValues?.get(1)?.toFloatOrNull()
        val height = HEIGHT.find(tag)?.groupValues?.get(1)?.toFloatOrNull()
        val aspect = if (width != null && height != null && width > 0f && height > 0f) {
            (width / height).coerceIn(0.5f, 3f)
        } else {
            1f
        }
        emoji += CustomEmoji(url, alt, aspect)
        "<annotation $EMOJI_KEY=\"${emoji.size - 1}\">$PICTURE_TEXT</annotation>"
    }
    return marked to emoji
}

/**
 * Whether a Matrix ID written out is worth looking up (to show it as a pill): its server has a
 * domain name, so "@10:30" isn't.
 */
fun isLookupWorthy(id: String): Boolean {
    val host = id.substringAfter(':', "").substringBefore(':')
    return host.contains('.') || host == "localhost"
}

/** Marks an `<a>` this file made from a Matrix ID written out in the text. */
private const val WRITTEN_ATTRIBUTE = "data-estuary-written"
private val WRITTEN = Regex("""\b$WRITTEN_ATTRIBUTE\b""")

/** Matrix IDs written out: `@person:server`, `#room:server`. */
private val MATRIX_ID = Regex("""(?<![\w@#/:.])[@#][A-Za-z0-9._=\-/+]+:[A-Za-z0-9.\-]+(?::\d+)?""")

/** A whole `<a …>…</a>` element of sanitized HTML (attributes, content). */
// [\s\S]: any character, newlines too (DOT_MATCHES_ALL is JVM-only).
private val ANCHOR_ELEMENT = Regex("""<a\b([^>]*)>([\s\S]*?)</a\s*>""", RegexOption.IGNORE_CASE)
private val HREF = Regex("""\bhref\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)
private val TAG = Regex("""<[^>]*>""")
private val ENTITY = Regex("""&(#[xX][0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);""")
private val NAMED_ENTITIES = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to "\u00A0")

/** Marks a pill in HTML (an `<annotation>` attribute, read back as a string annotation). */
private const val PILL_KEY = "estuarypill"
private const val PILL_TAG = "matrix-pill"

/** Where a pill's picture goes, and the narrow spaces padding it. */
private const val PICTURE_TEXT = "\uFFFD"
private const val PILL_GAP = "\u202F"

/** Compose's annotation for inline content (as `appendInlineContent` adds), to add one to existing text. */
private const val INLINE_CONTENT_TAG = "androidx.compose.foundation.text.inlineContent"

private class LinkStyles(val web: TextLinkStyles, val id: TextLinkStyles, val pill: TextLinkStyles)

/**
 * A web link or written-out Matrix ID in plain text, at [start] until [end]. [isPill]: shown as a
 * pill (written-out IDs only once found).
 */
private class Token(
    val start: Int,
    val end: Int,
    val raw: String,
    val url: String?,
    val link: MatrixLink?,
    val isPill: Boolean,
    val written: Boolean,
)

/**
 * An `<a>` element of the HTML (at [start] until [end]) to show as a pill; [written]: made from
 * a Matrix ID written out in the text (a pill only once found).
 */
private class PillAnchor(
    val start: Int,
    val end: Int,
    val href: String?,
    val link: PillLink,
    val ownText: String?,
    val written: Boolean,
)

/** Whether there's a link in it. */
private val AnnotatedString.hasLinks: Boolean get() = hasLinkAnnotations(0, length)

/** What [parseLinks] read, by what it was given: a message scrolled back to isn't read again. */
private data class ParsedKey(val text: String, val html: String?, val pillify: Boolean, val matrixChat: Boolean, val whatsApp: Boolean)

private val parsedMessages = LruCache<ParsedKey, ParsedLinks>(300)

/** Where a message's links and custom emoji are, found once per message. */
private class ParsedLinks(
    val html: String?,
    val anchors: List<PillAnchor>,
    val tokens: List<Token>,
    val emoji: List<CustomEmoji>,
    /** WhatsApp mentions: their pills, one per anchor (named already: nothing to look up). */
    val mentionPills: List<Pill>? = null,
) {
    /** The Matrix links shown as pills, in order. */
    val sources: List<PillSource> = when {
        mentionPills != null -> emptyList()
        html != null -> anchors.mapNotNull { anchor ->
            (anchor.link as? PillLink.Matrix)?.let { PillSource(it.link, anchor.ownText, anchor.written) }
        }
        else -> tokens.mapNotNull { token -> token.link?.takeIf { token.isPill }?.let { PillSource(it, null, token.written) } }
    }
}

/**
 * [pillify]: show Matrix links as pills. [matrixChat]: the message is in a Matrix chat, where
 * Matrix IDs written out become pills too once found, and custom emoji show as pictures.
 * [whatsApp]: the message is in a WhatsApp chat, where mentions show as pills.
 */
private fun parseLinks(text: String, html: String?, pillify: Boolean, matrixChat: Boolean, whatsApp: Boolean): ParsedLinks {
    if (html != null && !onlyLines(html, text)) {
        val (withEmoji, emoji) = if (matrixChat) markEmoji(html) else html to emptyList()
        // Quotes are marked first, so the pills' and links' places are found in the final HTML.
        val prepared = markHtmlQuotes(autolinkHtml(forAndroid(spaceParagraphs(softBreaksToBr(withEmoji))), written = pillify && matrixChat))
        if (whatsApp) {
            val mentions = mentionAnchors(prepared)
            return ParsedLinks(prepared, mentions.map { it.first }, emptyList(), emoji, mentions.map { it.second.pill() })
        }
        return ParsedLinks(prepared, if (pillify) pillAnchors(prepared) else emptyList(), emptyList(), emoji)
    }
    return ParsedLinks(null, emptyList(), tokenize(text, pillify, written = pillify && matrixChat), emptyList())
}

/**
 * [html] with web links written in its text (outside links and code) made into `<a>` elements,
 * so they are clickable, and matrix.to links among them become pills like any other. With
 * [written], Matrix IDs written out (`@person:server`, `#room:server`) become links too, marked
 * as such.
 */
fun autolinkHtml(html: String, written: Boolean): String {
    val out = StringBuilder(html.length + 64)
    var inLink = 0
    var inCode = 0
    var at = 0
    fun text(until: Int) {
        val part = html.substring(at, until)
        if (inLink > 0 || inCode > 0) {
            out.append(part)
        } else {
            out.append(autolinkText(part, written))
        }
    }
    for (tag in TAG.findAll(html)) {
        text(tag.range.first)
        val closing = tag.value.startsWith("</")
        val name = TAG_NAME.find(tag.value)?.groupValues?.get(1)?.lowercase()
        val step = if (closing) -1 else if (tag.value.endsWith("/>")) 0 else 1
        when (name) {
            "a" -> inLink = (inLink + step).coerceAtLeast(0)
            "tt", "code", "pre" -> inCode = (inCode + step).coerceAtLeast(0)
        }
        out.append(tag.value)
        at = tag.range.last + 1
    }
    text(html.length)
    return out.toString()
}

private val TAG_NAME = Regex("""^</?\s*([A-Za-z0-9]+)""")

/** Web links (and with [written], Matrix IDs worth looking up) in a piece of HTML text, as `<a>`. */
private fun autolinkText(part: String, written: Boolean): String {
    val matches = linkMatches(part, ids = written)
    if (matches.isEmpty()) return part
    val out = StringBuilder(part.length + 64 * matches.size)
    var at = 0
    for ((range, raw, url) in matches) {
        if (range.first < at) continue
        out.append(part, at, range.first)
        when {
            url != null -> out.append("<a href=\"").append(url).append("\">").append(raw).append("</a>")
            isLookupWorthy(raw) -> out.append("<a href=\"").append(matrixToLink(raw)).append("\" ")
                .append(WRITTEN_ATTRIBUTE).append("=\"1\">").append(raw).append("</a>")
            else -> out.append(raw)
        }
        at = range.last + 1
    }
    out.append(part, at, part.length)
    return out.toString()
}

/** [written]: Matrix IDs written out become pills once found. */
private fun tokenize(text: String, pillify: Boolean, written: Boolean): List<Token> {
    val tokens = mutableListOf<Token>()
    var at = 0
    for ((range, raw, url) in linkMatches(text, ids = true)) {
        if (range.first < at) continue
        val link = when {
            url != null -> parseMatrixLink(url)
            raw.startsWith('@') -> MatrixLink.User(raw)
            else -> MatrixLink.Room(raw)
        }
        val isPill = if (url != null) pillify && link != null else written && isLookupWorthy(raw)
        tokens += Token(range.first, range.last + 1, raw, url, link, isPill, written = url == null)
        at = range.last + 1
    }
    return tokens
}

/** A link in text: where, as written, and its web address (`null`: a Matrix ID written out). */
private data class LinkMatch(val range: IntRange, val raw: String, val url: String?)

/** Web links in [text] and, with [ids], Matrix IDs written out, in order. */
private fun linkMatches(text: String, ids: Boolean): List<LinkMatch> {
    val web = findWebLinks(text).map { LinkMatch(it.range, it.raw, it.url) }
    if (!ids) return web
    return (web + MATRIX_ID.findAll(text).map { LinkMatch(it.range, it.value, null) })
        .sortedBy { it.range.first }
}

/**
 * The anchors of [html] to show as pills. Like Element: links to people and rooms always (named
 * after them), links to messages only when the link's text is the link itself (not words of the
 * sender's choosing).
 */
private fun pillAnchors(html: String): List<PillAnchor> = ANCHOR_ELEMENT.findAll(html).mapNotNull { match ->
    val href = HREF.find(match.groupValues[1])
        ?.let { decodeEntities(it.groupValues[1].ifEmpty { it.groupValues[2] }) }
        ?: return@mapNotNull null
    val link = parseMatrixLink(href) ?: return@mapNotNull null
    val text = decodeEntities(TAG.replace(match.groupValues[2], "")).trim()
    val isLinkText = text.isEmpty() || text == href || parseMatrixLink(text) != null || text == idOf(link)
    if (link is MatrixLink.Event && !isLinkText) return@mapNotNull null
    val written = WRITTEN.containsMatchIn(match.groupValues[1])
    PillAnchor(match.range.first, match.range.last + 1, href, PillLink.Matrix(link), text.takeUnless { isLinkText }, written)
}.toList()

/** Marks the core puts on a WhatsApp mention's `<a>`: who or what it is, and a group that's one of the user's chats. */
private val MENTION = Regex("""\bdata-wa-mention\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)
private val MENTION_CHAT = Regex("""\bdata-wa-chat\b""", RegexOption.IGNORE_CASE)

/** The `<a>` elements of [html] that the core made of WhatsApp mentions, with the mentions. */
private fun mentionAnchors(html: String): List<Pair<PillAnchor, WhatsAppMention>> = ANCHOR_ELEMENT.findAll(html).mapNotNull { match ->
    val attributes = match.groupValues[1]
    val jid = MENTION.find(attributes)?.let { decodeEntities(it.groupValues[1]) }?.takeIf { '@' in it }
        ?: return@mapNotNull null
    val href = HREF.find(attributes)?.let { decodeEntities(it.groupValues[1].ifEmpty { it.groupValues[2] }) }
    val text = decodeEntities(TAG.replace(match.groupValues[2], "")).trim()
    val name = text.removePrefix("@").trim().ifEmpty { jid.substringBefore('@') }
    val mention = WhatsAppMention(jid, name, isChat = MENTION_CHAT.containsMatchIn(attributes))
    PillAnchor(match.range.first, match.range.last + 1, href, PillLink.WhatsApp(mention), text, written = false) to mention
}.toList()

private fun idOf(link: MatrixLink) = when (link) {
    is MatrixLink.User -> link.userId
    is MatrixLink.Room -> link.target
    is MatrixLink.Event -> link.eventId
}

/**
 * [html] with its [anchors] shown as [pills]: each becomes the pill's picture and label, which
 * open the link in the app (an ID written out without a pill yet stays a clickable ID). Custom
 * emoji marked by [markEmoji] get their pictures' places. The rest of the formatting stays as it
 * is.
 */
private fun renderHtml(
    html: String,
    anchors: List<PillAnchor>,
    pills: List<Pill?>,
    styles: LinkStyles,
    listener: LinkInteractionListener,
    open: (PillLink, String?) -> Unit,
): AnnotatedString {
    val hasEmoji = html.contains(EMOJI_KEY)
    if (anchors.isEmpty() && !hasEmoji) {
        return htmlToAnnotatedString(html, styles.web, listener)
    }
    val marked = StringBuilder(html.length + 64 * anchors.size)
    var at = 0
    anchors.forEachIndexed { index, anchor ->
        val pill = pills.getOrNull(index)
        // Written-out IDs are Matrix links: until found, they show as clickable IDs.
        val writtenId = (anchor.link as? PillLink.Matrix)?.link?.takeIf { anchor.written }?.let(::idOf)
        if (pill == null && writtenId == null) return@forEachIndexed
        marked.append(html, at, anchor.start)
            .append("<annotation ").append(PILL_KEY).append("=\"").append(index).append("\">")
        if (pill != null) {
            marked.append(PILL_GAP).append(PICTURE_TEXT).append(PILL_GAP)
                .append(escapeHtml(pill.label)).append(PILL_GAP)
        } else {
            marked.append(escapeHtml(writtenId.orEmpty()))
        }
        marked.append("</annotation>")
        at = anchor.end
    }
    marked.append(html, at, html.length)
    val formatted = htmlToAnnotatedString(marked.toString(), styles.web, listener)
    val builder = AnnotatedString.Builder(formatted)
    for (range in formatted.getStringAnnotations(PILL_KEY, 0, formatted.length)) {
        val index = range.item.toIntOrNull() ?: continue
        val anchor = anchors.getOrNull(index) ?: continue
        val pill = pills.getOrNull(index)
        if (pill == null) {
            builder.addLink(LinkAnnotation.Clickable("matrix", styles.id) { open(anchor.link, anchor.href) }, range.start, range.end)
            builder.addStringAnnotation(LINK_ADDRESS, anchor.href.orEmpty(), range.start, range.end)
            continue
        }
        builder.addLink(LinkAnnotation.Clickable(PILL_TAG, styles.pill) { open(pill.link, anchor.href) }, range.start, range.end)
        builder.addStringAnnotation(LINK_ADDRESS, anchor.href.orEmpty(), range.start, range.end)
        val picture = formatted.text.indexOf(PICTURE_TEXT, range.start)
        if (picture >= 0 && picture < range.end) {
            builder.addStringAnnotation(INLINE_CONTENT_TAG, pillContentId(index), picture, picture + PICTURE_TEXT.length)
        }
    }
    if (hasEmoji) {
        for (range in formatted.getStringAnnotations(EMOJI_KEY, 0, formatted.length)) {
            val index = range.item.toIntOrNull() ?: continue
            val picture = formatted.text.indexOf(PICTURE_TEXT, range.start)
            if (picture >= 0 && picture < range.end) {
                builder.addStringAnnotation(INLINE_CONTENT_TAG, emojiContentId(index), picture, picture + PICTURE_TEXT.length)
            }
        }
    }
    return builder.toAnnotatedString()
}

/**
 * Plain text with clickable links. With [pillify] (a Matrix chat), matrix.to links show as
 * [pills] (the person, room or message they point at), and written-out IDs are clickable too
 * (pills once found).
 */
private fun linkify(
    text: String,
    tokens: List<Token>,
    pills: List<Pill?>,
    styles: LinkStyles,
    pillify: Boolean,
    open: (PillLink, String?) -> Unit,
): AnnotatedString = buildAnnotatedString {
    var at = 0
    var pillIndex = 0
    for (token in tokens) {
        append(text, at, token.start)
        val link = token.link
        val from = length
        val pill = if (token.isPill) pills.getOrNull(pillIndex++) else null
        when {
            pill != null -> {
                val index = pillIndex - 1
                withLink(LinkAnnotation.Clickable(PILL_TAG, styles.pill) { open(pill.link, token.url) }) {
                    append(PILL_GAP)
                    appendInlineContent(pillContentId(index), PICTURE_TEXT)
                    append(PILL_GAP)
                    append(pill.label)
                    append(PILL_GAP)
                }
            }
            link != null && pillify -> withLink(LinkAnnotation.Clickable("matrix", styles.id) { open(PillLink.Matrix(link), token.url) }) {
                append(token.raw)
            }
            token.url != null -> withLink(LinkAnnotation.Url(token.url, styles.web)) { append(token.raw) }
            else -> append(token.raw)
        }
        if (pill != null || (link != null && pillify)) {
            addStringAnnotation(LINK_ADDRESS, token.url ?: matrixToLink(token.raw), from, length)
        }
        at = token.end
    }
    append(text, at, text.length)
}

private fun decodeEntities(text: String): String = if ('&' !in text) {
    text
} else {
    ENTITY.replace(text) { match ->
        val name = match.groupValues[1]
        val decoded = when {
            name.startsWith("#x") || name.startsWith("#X") -> name.substring(2).toIntOrNull(16)?.let(::codePoint)
            name.startsWith("#") -> name.substring(1).toIntOrNull()?.let(::codePoint)
            else -> NAMED_ENTITIES[name.lowercase()]
        }
        decoded ?: match.value
    }
}

private fun codePoint(value: Int): String? =
    if (Character.isValidCodePoint(value)) String(Character.toChars(value)) else null

private fun escapeHtml(text: String) = text
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")
