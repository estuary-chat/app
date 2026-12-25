package chat.estuary.ui.media

import chat.estuary.platform.FullScreenDialog
import chat.estuary.app.LocalApp
import chat.estuary.app.AppServices
import chat.estuary.platform.toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import org.jetbrains.compose.resources.painterResource
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import chat.estuary.ui.timeline.sendOnEnter
import chat.estuary.ui.timeline.suggestionKeys
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.CancellationException
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.estuary.resources.*
import coil3.compose.AsyncImage
import chat.estuary.core.ChatRef
import chat.estuary.core.CoreException
import chat.estuary.core.EstuaryCore
import chat.estuary.core.Member
import chat.estuary.core.Mention
import chat.estuary.ui.timeline.MentionSuggestions
import chat.estuary.ui.timeline.ReplyTarget
import chat.estuary.ui.timeline.replying
import chat.estuary.ui.timeline.everyoneMention
import chat.estuary.ui.timeline.mentionQuery
import chat.estuary.core.MediaKind
import chat.estuary.core.MediaUpload
import chat.estuary.core.NetworkKind
import chat.estuary.core.userMessage
import chat.estuary.media.Recording
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource

/**
 * One picked file on its way out: its caption (with the people tagged in it) and, for pictures,
 * the edited version.
 */
class Draft(val uri: String, val mime: String) {
    var caption by mutableStateOf("")
    val mentions = mutableStateListOf<Mention>()
    var edited by mutableStateOf<ImageBitmap?>(null)
    val isImage get() = mime.startsWith("image/") && mime != "image/gif"
    val isVideo get() = mime.startsWith("video/")

    /** The tagged people still in the caption. */
    fun captionMentions(): List<Mention> = mentions.filter { caption.contains(it.text) }.distinct()
}

/** What tagging people in captions needs: the chat's account and members, and its kind. */
class CaptionMentions(
    val accountId: String,
    val searchMembers: suspend (String) -> List<Member>,
    val whatsApp: Boolean,
    val isDirect: Boolean,
)

/** Preview of what will be sent: swipe through it, add captions, edit pictures, choose HD. */
@Composable
fun SendMediaDialog(
    uris: List<String>,
    onDismiss: () -> Unit,
    onSend: (List<Draft>, hd: Boolean) -> Unit,
    /** The first file's caption to start with (e.g. text shared along with it). */
    caption: String? = null,
    /** "@" in a caption suggests people (and everyone) when given. */
    mentionsIn: CaptionMentions? = null,
) {
    val tools = LocalApp.current.mediaTools
    val drafts = remember(uris) {
        mutableStateListOf<Draft>().apply {
            uris.forEach { add(Draft(it, tools.mimeType(it) ?: "application/octet-stream")) }
            caption?.let { firstOrNull()?.caption = it }
        }
    }
    if (drafts.isEmpty()) {
        onDismiss()
        return
    }
    val pager = rememberPagerState { drafts.size }
    val scope = rememberCoroutineScope()
    // Settings › Media › Send photos in HD.
    val prefs = LocalApp.current.prefs
    var hd by remember { mutableStateOf(prefs.current.sendHd) }
    var editing by remember { mutableStateOf<Pair<Draft, ImageBitmap>?>(null) }
    val current = drafts.getOrNull(pager.currentPage)
    // The caption works like the composer: Enter sends (Settings › Messages), ↑/↓ and Enter
    // pick a suggestion, and with a keyboard (the desktop) it has the focus from the start.
    val enterSends = prefs.current.enterSends.sends(LocalApp.current.platform.hardwareKeyboard)
    val send = { onSend(drafts.toList(), hd) }
    var picks by remember { mutableStateOf<List<() -> Unit>>(emptyList()) }
    var highlighted by remember { mutableIntStateOf(0) }
    val captionFocus = remember { FocusRequester() }
    val focusCaption = LocalApp.current.platform.mouseAndKeyboard

    FullScreenDialog(onDismissRequest = onDismiss, systemBarsShown = true) {
        Column(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .windowInsetsPadding(WindowInsets.safeDrawing.union(WindowInsets.ime)),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, stringResource(Res.string.action_cancel), tint = Color.White) }
                Text(
                    if (drafts.size > 1) "${pager.currentPage + 1} / ${drafts.size}" else "",
                    color = Color.White,
                    modifier = Modifier.weight(1f),
                )
                if (current?.isImage == true) {
                    IconButton(onClick = {
                        scope.launch {
                            val bitmap = current.edited ?: runCatching { tools.decodePicture(current.uri, 2048) }.getOrNull()
                            if (bitmap != null) editing = current to bitmap
                        }
                    }) { Icon(Icons.Default.Edit, stringResource(Res.string.editor_title), tint = Color.White) }
                }
            }
            HorizontalPager(pager, modifier = Modifier.weight(1f).fillMaxWidth()) { page ->
                DraftPreview(drafts[page])
            }
            if (drafts.size > 1) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    itemsIndexed(drafts) { index, draft ->
                        Box(
                            Modifier
                                .size(52.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .border(if (index == pager.currentPage) 2.dp else 0.dp, Color.White, RoundedCornerShape(8.dp))
                                .clickable { scope.launch { pager.animateScrollToPage(index) } },
                        ) { DraftPreview(draft, small = true) }
                    }
                }
            }
            if (mentionsIn != null && current != null) {
                CaptionMentionSuggestions(current, mentionsIn, highlighted) { rows ->
                    picks = rows
                    highlighted = 0
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                OutlinedTextField(
                    value = current?.caption.orEmpty(),
                    onValueChange = { current?.caption = it },
                    placeholder = { Text(stringResource(Res.string.media_caption)) },
                    maxLines = 4,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Sentences,
                        imeAction = if (enterSends) ImeAction.Send else ImeAction.Default,
                    ),
                    keyboardActions = KeyboardActions(onSend = { send() }),
                    shape = RoundedCornerShape(24.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color.White.copy(alpha = 0.6f),
                        unfocusedBorderColor = Color.White.copy(alpha = 0.3f),
                        focusedPlaceholderColor = Color.White.copy(alpha = 0.6f),
                        unfocusedPlaceholderColor = Color.White.copy(alpha = 0.6f),
                        cursorColor = Color.White,
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .focusRequester(captionFocus)
                        .suggestionKeys(
                            count = picks.size,
                            onMove = { step -> highlighted = (highlighted + step).mod(picks.size) },
                            onPick = { picks.getOrNull(highlighted)?.invoke() },
                        )
                        .sendOnEnter(enterSends, onNewLine = null, onSend = send),
                )
                if (focusCaption) LaunchedEffect(Unit) { val _ = runCatching { captionFocus.requestFocus() } }
                if (drafts.any { it.isImage || it.isVideo }) {
                    FilterChip(
                        selected = hd,
                        onClick = { hd = !hd },
                        label = { Text("HD") },
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
                FilledIconButton(
                    onClick = send,
                    modifier = Modifier.padding(start = 8.dp).size(52.dp),
                ) { Icon(Icons.AutoMirrored.Filled.Send, stringResource(Res.string.composer_send)) }
            }
        }
    }
    editing?.let { (draft, bitmap) ->
        ImageEditor(
            original = bitmap,
            onDone = { result ->
                draft.edited = result
                editing = null
            },
            onCancel = { editing = null },
        )
    }
}

@Composable
private fun DraftPreview(draft: Draft, small: Boolean = false) {
    val tools = LocalApp.current.mediaTools
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when {
            draft.edited != null -> androidx.compose.foundation.Image(
                draft.edited!!,
                contentDescription = null,
                contentScale = if (small) ContentScale.Crop else ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
            draft.mime.startsWith("image/") -> AsyncImage(
                model = draft.uri,
                contentDescription = null,
                contentScale = if (small) ContentScale.Crop else ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
            draft.isVideo -> {
                val frame by produceState<ImageBitmap?>(null, draft.uri) { value = tools.videoFrame(draft.uri) }
                frame?.let {
                    androidx.compose.foundation.Image(
                        it,
                        contentDescription = null,
                        contentScale = if (small) ContentScale.Crop else ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                if (!small) {
                    Surface(shape = CircleShape, color = Color.Black.copy(alpha = 0.55f)) {
                        Icon(Icons.Default.PlayArrow, null, tint = Color.White, modifier = Modifier.padding(12.dp).size(36.dp))
                    }
                }
            }
            else -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(painterResource(Res.drawable.ic_file), null, tint = Color.White, modifier = Modifier.size(if (small) 24.dp else 72.dp))
                if (!small) {
                    val name by produceState(draft.uri.substringAfterLast('/'), draft.uri) {
                        tools.displayName(draft.uri)?.let { value = it }
                    }
                    Text(
                        name,
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        }
    }
}

/** People (and everyone) matching the "@…" being typed in [draft]'s caption, above it. */
@Composable
private fun CaptionMentionSuggestions(
    draft: Draft,
    mentionsIn: CaptionMentions,
    highlighted: Int,
    /** The rows' picks in their order (everyone, then people), for the keyboard. */
    onPicks: (List<() -> Unit>) -> Unit,
) {
    val query = mentionQuery(draft.caption)
    var members by remember(draft) { mutableStateOf<List<Member>>(emptyList()) }
    LaunchedEffect(query, draft) {
        members = if (query == null) {
            emptyList()
        } else {
            kotlinx.coroutines.delay(150)
            try {
                mentionsIn.searchMembers(query)
            } catch (_: CoreException) {
                emptyList()
            }
        }
    }
    fun pick(mention: Mention) {
        draft.caption = draft.caption.substring(0, draft.caption.lastIndexOf('@')) + mention.text + " "
        draft.mentions += mention
        members = emptyList()
    }
    val everyone = query?.let { everyoneMention(it, mentionsIn.whatsApp, mentionsIn.isDirect) }
    val rows = if (query == null) {
        emptyList()
    } else {
        listOfNotNull(everyone?.let { { pick(it) } }) + members.map { member -> { pick(Mention(member.userId, "@" + member.name)) } }
    }
    val currentPicks by rememberUpdatedState(rows)
    LaunchedEffect(rows.size, query, members) { onPicks(currentPicks) }
    if (query == null) return
    Box(Modifier.padding(horizontal = 12.dp)) {
        MentionSuggestions(
            members = members,
            accountId = mentionsIn.accountId,
            onPick = { member -> pick(Mention(member.userId, "@" + member.name)) },
            everyone = everyone,
            onPickEveryone = ::pick,
            highlighted = highlighted.takeIf { rows.isNotEmpty() },
        )
    }
}

/**
 * Prepares (compresses) and sends [drafts] one by one in the app's scope, so it carries on if
 * the chat is closed. Problems show as a toast.
 */
fun sendDrafts(app: AppServices, chat: ChatRef, drafts: List<Draft>, hd: Boolean, reply: ReplyTarget?, thread: String? = null) {
    app.appScope.launch {
        val timeline = try {
            app.core.get().openFor(chat, thread)
        } catch (e: CoreException) {
            toast(app, e.userMessage())
            return@launch
        }
        try {
            drafts.forEachIndexed { i, draft ->
                // WhatsApp shows GIFs only as videos marked to play like GIFs.
                if (chat.network == NetworkKind.WHATS_APP && draft.mime == "image/gif" && draft.edited == null) {
                    val gif = app.mediaTools.gifAsVideo(draft.uri, draft.caption.takeIf { it.isNotBlank() }, null)
                        ?.copy(captionMentions = draft.captionMentions())
                        ?.replying(reply.takeIf { i == 0 })
                    if (gif != null) {
                        try {
                            app.core.get().sendGif(chat, gif)
                        } catch (e: CoreException) {
                            toast(app, e.userMessage())
                        }
                        return@forEachIndexed
                    }
                    // Couldn't convert it: it goes as a picture (only its first frame shows).
                }
                val upload = try {
                    app.mediaTools.prepare(draft.uri, draft.caption.takeIf { it.isNotBlank() }, hd, draft.edited, null)
                        .copy(captionMentions = draft.captionMentions())
                        .replying(reply.takeIf { i == 0 })
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    app.platform.toast(Res.string.media_prepare_failed, long = true)
                    return@forEachIndexed
                }
                try {
                    timeline.sendMedia(upload)
                } catch (e: CoreException) {
                    toast(app, e.userMessage())
                }
            }
        } finally {
            timeline.close()
        }
    }
}

/**
 * Sends a GIF or sticker picked in the keyboard right away. Matrix gets it as it is; WhatsApp gets
 * stickers as WebP stickers and GIFs as videos that play like GIFs (as pictures if converting
 * one fails).
 */
/**
 * Whether a picture from the keyboard is a photo rather than a sticker: Gboard offers the latest
 * screenshot through the same channel as stickers. Stickers are small (WhatsApp's are 512 px,
 * Gboard's and Emoji Kitchen's about the same); screenshots and photos are well over 1024 px on
 * their long side. GIFs are never photos.
 */
suspend fun keyboardImageIsPhoto(app: AppServices, uri: String): Boolean {
    if (app.mediaTools.mimeType(uri) == "image/gif") return false
    val (width, height) = app.mediaTools.pictureSize(uri) ?: return false
    return maxOf(width, height) > KEYBOARD_STICKER_MAX_EDGE
}

private const val KEYBOARD_STICKER_MAX_EDGE = 1024

fun sendKeyboardContent(app: AppServices, chat: ChatRef, uri: String, reply: ReplyTarget?, thread: String? = null) {
    app.appScope.launch {
        val mime = app.mediaTools.mimeType(uri) ?: "image/png"
        if (chat.network == NetworkKind.WHATS_APP && mime == "image/gif") {
            val gif = app.mediaTools.gifAsVideo(uri, null, null)?.replying(reply)
            if (gif != null) {
                try {
                    app.core.get().sendGif(chat, gif)
                } catch (e: CoreException) {
                    toast(app, e.userMessage())
                }
                return@launch
            }
        }
        val upload = try {
            when {
                mime == "image/gif" -> app.mediaTools.prepareOriginal(uri, mime, MediaKind.IMAGE, null)
                chat.network == NetworkKind.WHATS_APP -> app.mediaTools.prepareWhatsAppSticker(uri, null)
                else -> app.mediaTools.prepareOriginal(uri, mime, MediaKind.IMAGE, null)
            }.replying(reply)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            app.platform.toast(Res.string.media_prepare_failed, long = true)
            return@launch
        }
        try {
            val timeline = app.core.get().openFor(chat, thread)
            try {
                timeline.sendMedia(upload)
            } finally {
                timeline.close()
            }
        } catch (e: CoreException) {
            toast(app, e.userMessage())
        }
    }
}

/** Sends a recorded voice note. */
fun sendVoice(app: AppServices, chat: ChatRef, recording: Recording, reply: ReplyTarget?, thread: String? = null) {
    app.appScope.launch {
        try {
            val timeline = app.core.get().openFor(chat, thread)
            try {
                timeline.sendMedia(
                    MediaUpload(
                        path = recording.path,
                        filename = "voice-message.ogg",
                        // WhatsApp recognises voice notes by this exact type.
                        mimetype = if (chat.network == NetworkKind.WHATS_APP) "audio/ogg; codecs=opus" else "audio/ogg",
                        kind = MediaKind.AUDIO,
                        durationMs = recording.durationMs.toULong(),
                        isVoice = true,
                        waveform = recording.waveform,
                    ).replying(reply),
                )
            } finally {
                timeline.close()
            }
        } catch (e: CoreException) {
            toast(app, e.userMessage())
        }
    }
}

/** Where something for [chat] goes: into the thread of the message [thread] (Matrix), or the chat. */
private suspend fun EstuaryCore.openFor(chat: ChatRef, thread: String?) =
    if (thread != null) openThread(chat, thread) else openTimeline(chat)

private suspend fun toast(app: AppServices, message: String) = withContext(Dispatchers.Main) {
    app.platform.toast(message, long = true)
}
