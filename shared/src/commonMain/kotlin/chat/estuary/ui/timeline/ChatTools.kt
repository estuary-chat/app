package chat.estuary.ui.timeline

import chat.estuary.platform.elapsedRealtimeMillis
import chat.estuary.platform.rememberMediaPicker
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import chat.estuary.app.AppServices
import chat.estuary.platform.toast
import chat.estuary.app.LocalApp
import chat.estuary.resources.*
import chat.estuary.ui.common.SheetDialog
import chat.estuary.ui.common.AppPopup
import chat.estuary.ui.common.LruCache
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.estuary.core.ChatRef
import chat.estuary.core.CoreException
import chat.estuary.core.EventContent
import chat.estuary.core.ImagePack
import chat.estuary.core.LinkPreview
import chat.estuary.core.MessageBody
import chat.estuary.core.MessageSearchHit
import chat.estuary.core.NetworkKind
import chat.estuary.core.PackImage
import chat.estuary.core.TimelineEvent
import chat.estuary.ui.common.formatChatTimestamp
import chat.estuary.ui.media.rememberAvatarPath
import chat.estuary.core.userMessage
import kotlinx.coroutines.launch
import chat.estuary.notifications.ChatTarget
import chat.estuary.ui.search.snippetText
import com.mohamedrejeb.richeditor.model.RichTextState
import org.jetbrains.compose.resources.stringResource

// --- Link previews -------------------------------------------------------------------------------

/**
 * Previews asked for this session, by link. When there was none (the page has none, the homeserver
 * couldn't get it, offline) that's remembered too, but only for a while: then it's asked again.
 * Used on the main thread.
 */
private object LinkPreviews {
    private class Answer(val preview: LinkPreview?, val atMs: Long)

    /** The latest ones: the app can stay up for weeks, and a preview can carry its picture. */
    private val answers = LruCache<String, Answer>(MAX_CACHED)

    /** The preview of [url], if there's one from before. */
    fun known(url: String): LinkPreview? = answers[url]?.preview

    /** Whether to ask for [url]'s preview: not known, nor asked for lately. */
    fun shouldAsk(url: String): Boolean {
        val last = answers[url] ?: return true
        return last.preview == null && elapsedRealtimeMillis() - last.atMs >= RETRY_MS
    }

    fun put(url: String, preview: LinkPreview?) = answers.put(url, Answer(preview, elapsedRealtimeMillis()))

    private const val MAX_CACHED = 200
    private const val RETRY_MS = 5 * 60_000L
}

private val FIRST_URL = Regex("""https?://[^\s<>"]+[^\s<>"'.,;:!?)\]}]""", RegexOption.IGNORE_CASE)

/** App-wide choice: Matrix link previews in encrypted rooms (the homeserver sees the link). */
object PreviewPrefs {
    private const val PREFS = "privacy"
    private const val KEY = "previews_in_encrypted"
    fun inEncrypted(app: AppServices): Boolean = app.preferences(PREFS).getBoolean(KEY, false)

    fun setInEncrypted(app: AppServices, on: Boolean) = app.preferences(PREFS).edit { putBoolean(KEY, on) }
}

/**
 * The preview under a message with a link: the one sent with it (WhatsApp), or one made by the
 * homeserver (Matrix; in encrypted rooms only if the user allowed it).
 */
@Composable
fun LinkPreviewCard(event: TimelineEvent, chat: ChatRef) {
    val app = LocalApp.current
    val body = (event.content as? EventContent.Message)?.body as? MessageBody.Text ?: return
    val url = remember(body.text) { FIRST_URL.find(body.text)?.value } ?: return
    if (parseMatrixLink(url) != null) return
    val preview by produceState(event.linkPreview ?: LinkPreviews.known(url), url, event.linkPreview) {
        if (event.linkPreview != null || chat.network != NetworkKind.MATRIX) {
            value = event.linkPreview
            return@produceState
        }
        value = LinkPreviews.known(url)
        if (!LinkPreviews.shouldAsk(url)) return@produceState
        // Only the core's own errors mean "none": scrolled away before the answer (cancelled), the
        // link must be asked for the next time it's seen.
        val found = try {
            app.core.get().linkPreview(chat, url, PreviewPrefs.inEncrypted(app))
        } catch (_: CoreException) {
            null
        }
        LinkPreviews.put(url, found)
        value = found
    }
    val shown = preview ?: return
    val uriHandler = LocalUriHandler.current
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        onClick = { val _ = runCatching { uriHandler.openUri(shown.url) } },
        modifier = Modifier.padding(top = 6.dp).widthIn(max = 300.dp),
    ) {
        Column {
            val bytes = shown.image
            if (bytes != null) {
                // Decoded off the main thread (it used to be, in the middle of scrolling). The
                // same picture as before (the message updated, e.g. a reaction) keeps its request.
                val picture = remember(bytes.contentHashCode()) { bytes }
                coil3.compose.AsyncImage(
                    model = picture,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().height(120.dp),
                )
            } else {
                val file = rememberAvatarPath(chat.accountId, shown.imageUrl)
                if (file != null) {
                    coil3.compose.AsyncImage(
                        model = file,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxWidth().height(120.dp),
                    )
                }
            }
            Column(Modifier.padding(10.dp)) {
                shown.siteName?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, maxLines = 1)
                }
                shown.title?.let {
                    Text(it, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                shown.description?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

// --- Formatting toolbar ----------------------------------------------------------------------

/**
 * Bold, italic, strikethrough, code, code blocks, quotes, lists and links over the composer's
 * rich text (RichComposer.kt): the selection, or what's typed next. A highlighted button is on
 * where the cursor is. WhatsApp has no links of its own (they're sent as written).
 */
@Composable
fun FormattingBar(state: RichTextState, whatsApp: Boolean) {
    var linking by remember { mutableStateOf(false) }
    data class Format(val label: String, val style: SpanStyle, val description: String, val on: Boolean, val apply: () -> Unit)
    val formats = listOfNotNull(
        Format("B", SpanStyle(fontWeight = FontWeight.Bold), stringResource(Res.string.format_bold), state.has(TextFormat.Bold)) {
            state.toggle(TextFormat.Bold)
        },
        Format("I", SpanStyle(fontStyle = FontStyle.Italic), stringResource(Res.string.format_italic), state.has(TextFormat.Italic)) {
            state.toggle(TextFormat.Italic)
        },
        Format("S", SpanStyle(textDecoration = TextDecoration.LineThrough), stringResource(Res.string.format_strikethrough), state.has(TextFormat.Strikethrough)) {
            state.toggle(TextFormat.Strikethrough)
        },
        Format("</>", SpanStyle(fontFamily = FontFamily.Monospace), stringResource(Res.string.format_code), state.has(TextFormat.Code)) {
            state.toggle(TextFormat.Code)
        },
        Format("{ }", SpanStyle(fontFamily = FontFamily.Monospace), stringResource(Res.string.format_code_block), state.has(BlockFormat.CodeBlock)) {
            state.toggle(BlockFormat.CodeBlock)
        },
        Format("❝", SpanStyle(), stringResource(Res.string.format_quote), state.has(BlockFormat.Quote)) {
            state.toggle(BlockFormat.Quote)
        },
        Format("•", SpanStyle(), stringResource(Res.string.format_bullets), state.isUnorderedList) { state.toggleUnorderedList() },
        Format("1.", SpanStyle(), stringResource(Res.string.format_numbers), state.isOrderedList) { state.toggleOrderedList() },
        if (whatsApp) null else Format("🔗", SpanStyle(), stringResource(Res.string.format_link), state.isLink) { linking = true },
    )
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 4.dp),
    ) {
        formats.forEach { format ->
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = if (format.on) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                onClick = format.apply,
                modifier = Modifier.semantics { contentDescription = format.description },
            ) {
                Text(
                    androidx.compose.ui.text.AnnotatedString(format.label, format.style),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
        }
    }
    if (linking) {
        LinkDialog(
            selected = state.selection.takeIf { !it.collapsed }?.let { state.annotatedString.text.substring(it.min, it.max) },
            onDismiss = { linking = false },
            onAdd = { text, url ->
                linking = false
                state.link(text, url)
            },
        )
    }
}

/** Asks for a link's address (and its text, when nothing is selected). */
@Composable
private fun LinkDialog(selected: String?, onDismiss: () -> Unit, onAdd: (String, String) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    var url by rememberSaveable { mutableStateOf("https://") }
    val valid = url.trim().let { it.contains("://") && it.length > it.indexOf("://") + 3 }
    SheetDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.format_link_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (selected == null) {
                    androidx.compose.material3.OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        label = { Text(stringResource(Res.string.format_link_text)) },
                        singleLine = true,
                    )
                } else {
                    Text(selected, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                androidx.compose.material3.OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text(stringResource(Res.string.format_link_url)) },
                    singleLine = true,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri,
                    ),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onAdd(text.trim(), url.trim()) }, enabled = valid) {
                Text(stringResource(Res.string.format_link_add))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.action_cancel)) } },
    )
}

// --- Search in a chat ------------------------------------------------------------------------

/** Results of searching this chat; tapping one jumps to it. */
@Composable
fun ChatSearchResults(hits: List<MessageSearchHit>?, searching: Boolean, onOpen: (MessageSearchHit) -> Unit, modifier: Modifier = Modifier) {
    Surface(color = MaterialTheme.colorScheme.background, modifier = modifier.fillMaxSize()) {
        when {
            searching && hits == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            hits == null -> Unit
            hits.isEmpty() -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.TopCenter) {
                Text(stringResource(Res.string.search_none), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            else -> LazyColumn(contentPadding = PaddingValues(vertical = 8.dp)) {
                items(hits, key = { it.eventId }) { hit ->
                    Column(
                        Modifier.fillMaxWidth().clickable { onOpen(hit) }.padding(horizontal = 16.dp, vertical = 10.dp),
                    ) {
                        Text(
                            formatChatTimestamp(hit.timestampMs),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            snippetText(hit),
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

// --- Stickers ----------------------------------------------------------------------------------

/** The image packs' stickers (Matrix), by pack; tapping one sends it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StickerSheet(accountId: String, load: suspend () -> List<ImagePack>, onDismiss: () -> Unit, onSend: (PackImage) -> Unit) {
    AppPopup(onDismissRequest = onDismiss) {
        StickerGrid(accountId, load, onSend)
    }
}

/**
 * The sticker packs (Matrix image packs) as tabs, each a grid; tap one to send it. "Add" puts a
 * picture from the phone in the user's own pack (like Extera Next).
 */
@Composable
fun StickerGrid(accountId: String, load: suspend () -> List<ImagePack>, onSend: (PackImage) -> Unit) {
    val platform = LocalApp.current.platform
    var packs by remember { mutableStateOf<List<ImagePack>?>(null) }
    var failed by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableStateOf(0) }
    var adding by remember { mutableStateOf(false) }
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(reload) {
        try {
            packs = load().filter { pack -> pack.images.any { it.isSticker } }
        } catch (e: CoreException) {
            failed = e.message
            packs = emptyList()
        }
    }
    val pick = rememberMediaPicker { uris ->
        val uri = uris.first()
        run {
            adding = true
            scope.launch {
                try {
                    addStickerFromUri(app, accountId, uri)
                    reload++
                } catch (e: CoreException) {
                    platform.toast(e.userMessage(), long = true)
                } catch (e: Exception) {
                    platform.toast(Res.string.sticker_add_failed, long = true)
                } finally {
                    adding = false
                }
            }
        }
    }
    val addButton: @Composable () -> Unit = {
        androidx.compose.material3.AssistChip(
            onClick = {
                pick()
            },
            enabled = !adding,
            label = { Text(stringResource(if (adding) Res.string.sticker_adding else Res.string.sticker_add)) },
            leadingIcon = { Icon(Icons.Default.Add, null) },
        )
    }
    var selected by remember { mutableStateOf(0) }
    val list = packs
    when {
        list == null -> Box(Modifier.fillMaxWidth().height(240.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        list.isEmpty() -> Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(failed ?: stringResource(Res.string.stickers_none), color = MaterialTheme.colorScheme.onSurfaceVariant)
            addButton()
        }
        else -> Column(Modifier.heightIn(max = 480.dp)) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            ) {
                addButton()
                list.forEachIndexed { index, pack ->
                    FilterChip(selected = index == selected, onClick = { selected = index }, label = { Text(pack.name, maxLines = 1) })
                }
            }
            val pack = list[selected.coerceIn(0, list.lastIndex)]
            LazyVerticalGrid(
                columns = GridCells.Adaptive(88.dp),
                contentPadding = PaddingValues(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                items(pack.images.filter { it.isSticker }, key = { pack.id + it.shortcode }) { image ->
                    val file = rememberAvatarPath(accountId, image.url)
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .padding(4.dp)
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onSend(image) },
                    ) {
                        if (file != null) {
                            coil3.compose.AsyncImage(model = file, contentDescription = image.body ?: image.shortcode, modifier = Modifier.fillMaxSize())
                        } else {
                            Text(":${image.shortcode}:", style = MaterialTheme.typography.labelSmall, maxLines = 2)
                        }
                    }
                }
            }
        }
    }
}

// --- Private replies ---------------------------------------------------------------------------

/** "Reply privately": the group message being answered in a direct chat. */
/**
 * What a message bubble needs from its chat: the chat, which messages are starred, sender taps, and
 * the way to verifying this device ([onVerifyDevice]; `null` where a chat is on its own).
 */
class BubbleExtras(
    val chat: ChatRef,
    val starred: Set<String>,
    val onVerifyDevice: (() -> Unit)? = null,
    val onSender: (TimelineEvent) -> Unit,
)

val LocalBubbleExtras = androidx.compose.runtime.compositionLocalOf<BubbleExtras?> { null }

/**
 * "Reply privately" to a group message: opens the direct chat with its sender, whose composer
 * then quotes it (the reply bar). WhatsApp sends it as a native private reply; Matrix, which has
 * no cross-room replies, with a quote of it (shown by Estuary as the same box) and a link to it.
 */
fun replyPrivately(app: AppServices, chat: ChatRef, event: TimelineEvent) {
    if (event.eventId == null) return
    app.appScope.launch {
        try {
            val direct = app.core.get().openDirectChat(chat.accountId, event.senderId)
            app.putPrivateReply(direct.chat, PrivateReply(chat, event))
            app.requestOpenChat(ChatTarget(direct.chat, direct.name, direct.isDirect))
        } catch (e: CoreException) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                app.platform.toast(e.userMessage(), long = true)
            }
        }
    }
}

/** Opens (joining if needed) a Matrix room from a link, at message [eventId] if given. */
fun openMatrixRoom(app: AppServices, accountId: String, target: String, eventId: String?) {
    app.appScope.launch {
        try {
            val room = app.core.get().startChat(accountId, target)
            app.requestOpenChat(ChatTarget(room.chat, room.name, room.isDirect))
            if (eventId != null) app.pendingFocus.value = room.chat to eventId
        } catch (e: CoreException) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                app.platform.toast(e.userMessage(), long = true)
            }
        }
    }
}
