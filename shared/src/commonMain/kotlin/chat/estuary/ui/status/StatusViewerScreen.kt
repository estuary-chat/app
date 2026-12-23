package chat.estuary.ui.status

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.estuary.app.LocalApp
import chat.estuary.core.MediaKind
import chat.estuary.core.MessageBody
import chat.estuary.core.StatusUpdate
import chat.estuary.core.userMessage
import chat.estuary.platform.toast
import chat.estuary.resources.Res
import chat.estuary.resources.action_cancel
import chat.estuary.resources.status_cant_show
import chat.estuary.resources.status_close
import chat.estuary.resources.status_delete
import chat.estuary.resources.status_delete_confirm
import chat.estuary.resources.status_deleted
import chat.estuary.resources.status_loading_failed
import chat.estuary.resources.status_my
import chat.estuary.resources.status_no_viewers
import chat.estuary.resources.status_reaction_sent
import chat.estuary.resources.status_reply_hint
import chat.estuary.resources.status_reply_sent
import chat.estuary.resources.status_seen_by
import chat.estuary.resources.status_send_reply
import chat.estuary.resources.status_viewers_title
import chat.estuary.ui.common.AppPopup
import chat.estuary.ui.common.InitialsAvatar
import chat.estuary.ui.common.SheetDialog
import chat.estuary.ui.common.formatChatTimestamp
import chat.estuary.ui.emoji.EmojiPrefs
import chat.estuary.ui.media.InlinePlayer
import chat.estuary.ui.media.MediaLoad
import chat.estuary.ui.media.MediaPicture
import chat.estuary.ui.media.rememberMedia
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** How long a photo or text update shows before the next. */
private const val SHOWN_MS = 5_000

/**
 * WhatsApp status updates full screen, starting with [authorId]'s (of [accountId]) and going on
 * through the others in the strip's order: tap the right side (or →) for the next, the left (or
 * ←) for the one before, hold to pause. Others' updates can be answered or reacted to; the user's
 * own show who saw them, and can be deleted. Seeing one tells its author (unless read receipts
 * are off).
 */
@Composable
fun StatusViewerScreen(accountId: String, authorId: String, onBack: () -> Unit) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val live = rememberStatuses(enabled = true)
    // The order when opened: updates being seen (which reorders the strip) don't move things.
    var order by remember { mutableStateOf<List<Pair<String, String>>?>(null) }
    LaunchedEffect(live) {
        if (order == null && live.isNotEmpty()) order = live.map { it.accountId to it.userId }
    }
    val authors = order?.mapNotNull { key -> live.firstOrNull { it.accountId to it.userId == key } }
    var authorIndex by remember { mutableIntStateOf(-1) }
    var updateIndex by remember { mutableIntStateOf(0) }
    LaunchedEffect(authors != null) {
        val list = authors ?: return@LaunchedEffect
        authorIndex = list.indexOfFirst { it.accountId == accountId && it.userId == authorId }.coerceAtLeast(0)
        // Others' updates open at the first unseen one.
        updateIndex = list.getOrNull(authorIndex)?.updates?.indexOfFirst { !it.seen }?.coerceAtLeast(0) ?: 0
    }
    val author = authors?.getOrNull(authorIndex)
    val update = author?.updates?.getOrNull(updateIndex)
    if (authors != null && authorIndex >= 0 && update == null) {
        // Everything was deleted or ran out while open.
        LaunchedEffect(Unit) { onBack() }
        return
    }

    fun next() {
        val list = authors ?: return
        val current = list.getOrNull(authorIndex) ?: return onBack()
        if (updateIndex + 1 < current.updates.size) {
            updateIndex++
        } else if (authorIndex + 1 < list.size) {
            authorIndex++
            updateIndex = list[authorIndex].updates.indexOfFirst { !it.seen }.coerceAtLeast(0)
        } else {
            onBack()
        }
    }

    fun previous() {
        val list = authors ?: return
        if (updateIndex > 0) {
            updateIndex--
        } else if (authorIndex > 0) {
            authorIndex--
            updateIndex = list[authorIndex].updates.lastIndex
        }
    }

    var held by remember { mutableStateOf(false) }
    var typing by remember { mutableStateOf(false) }
    var showViewers by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val paused = held || typing || showViewers || confirmDelete
    val progress = remember { Animatable(0f) }
    val isVideo = (update?.body as? MessageBody.Media)?.kind == MediaKind.VIDEO
    // A new update starts from nothing; photos and text run for SHOWN_MS (videos for themselves).
    LaunchedEffect(update?.accountId, update?.authorId, update?.id) {
        progress.snapTo(0f)
    }
    LaunchedEffect(update?.id, paused, isVideo) {
        if (update == null || paused || isVideo) return@LaunchedEffect
        val left = 1f - progress.value
        progress.animateTo(1f, tween((SHOWN_MS * left).toInt().coerceAtLeast(1), easing = LinearEasing))
        next()
    }
    // Seen once shown (the author is told, unless read receipts are off).
    LaunchedEffect(update?.id) {
        val shown = update ?: return@LaunchedEffect
        if (!shown.isOwn && !shown.seen) {
            val _ = runCatching { app.core.get().whatsappMarkStatusSeen(shown.accountId, shown.authorId, shown.id) }
        }
    }

    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { val _ = runCatching { focus.requestFocus() } }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(focus)
            .focusable()
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown || typing) return@onKeyEvent false
                when (event.key) {
                    Key.DirectionRight -> next()
                    Key.DirectionLeft -> previous()
                    Key.Escape -> onBack()
                    Key.Spacebar -> held = !held
                    else -> return@onKeyEvent false
                }
                true
            },
    ) {
        when {
            author == null || update == null -> CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color.White)
            else -> StatusContent(update, onEnded = ::next, onProgress = { scope.launch { progress.snapTo(it) } })
        }
        // Tap zones: the left third goes back, the rest forward; holding pauses.
        Row(Modifier.fillMaxSize().padding(top = 96.dp, bottom = 140.dp)) {
            Box(Modifier.weight(1f).fillMaxSize().tapZone(onTap = ::previous, onHold = { held = it }))
            Box(Modifier.weight(2f).fillMaxSize().tapZone(onTap = ::next, onHold = { held = it }))
        }
        if (author != null && update != null) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.35f))
                    .statusBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 8.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(3.dp), modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
                    author.updates.forEachIndexed { i, _ ->
                        LinearProgressIndicator(
                            progress = {
                                when {
                                    i < updateIndex -> 1f
                                    i == updateIndex -> progress.value
                                    else -> 0f
                                }
                            },
                            color = Color.White,
                            trackColor = Color.White.copy(alpha = 0.35f),
                            drawStopIndicator = {},
                            gapSize = 0.dp,
                            modifier = Modifier.weight(1f).height(3.dp).clip(RoundedCornerShape(2.dp)),
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                    InitialsAvatar(author.name, author.userId, size = 36.dp, avatarUrl = author.avatarUrl, accountId = author.accountId)
                    Column(Modifier.weight(1f).padding(start = 10.dp)) {
                        Text(
                            if (author.isOwn) stringResource(Res.string.status_my) else author.name,
                            color = Color.White,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(formatChatTimestamp(update.timestampMs), color = Color.White.copy(alpha = 0.75f), style = MaterialTheme.typography.labelMedium)
                    }
                    if (update.isOwn) {
                        IconButton(onClick = { confirmDelete = true }) {
                            Icon(Icons.Default.Delete, stringResource(Res.string.status_delete), tint = Color.White)
                        }
                    }
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.Close, stringResource(Res.string.status_close), tint = Color.White)
                    }
                }
            }
            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.35f))
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(12.dp),
            ) {
                val caption = (update.body as? MessageBody.Media)?.caption?.takeIf { it.isNotBlank() }
                if (caption != null) {
                    Text(
                        caption,
                        color = Color.White,
                        style = MaterialTheme.typography.bodyLarge,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    )
                }
                if (update.isOwn) {
                    TextButton(onClick = { showViewers = true }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                        Text(pluralStringResource(Res.plurals.status_seen_by, update.viewers.size, update.viewers.size), color = Color.White)
                    }
                } else {
                    ReplyBar(update, onTyping = { typing = it })
                }
            }
        }
    }
    if (showViewers && update != null) {
        ViewersSheet(update, onDismiss = { showViewers = false })
    }
    if (confirmDelete && update != null) {
        SheetDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(Res.string.status_delete)) },
            text = { Text(stringResource(Res.string.status_delete_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    app.appScope.launch {
                        runCatching { app.core.get().whatsappDeleteStatus(update.accountId, update.id) }
                            .onSuccess { app.platform.toast(Res.string.status_deleted) }
                            .onFailure { app.platform.toast(it.userMessage(), long = true) }
                    }
                }) { Text(stringResource(Res.string.status_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text(stringResource(Res.string.action_cancel)) }
            },
        )
    }
}

/** Taps call [onTap]; pressing and holding pauses ([onHold] true until let go). */
private fun Modifier.tapZone(onTap: () -> Unit, onHold: (Boolean) -> Unit): Modifier = pointerInput(Unit) {
    detectTapGestures(
        onPress = {
            onHold(true)
            tryAwaitRelease()
            onHold(false)
        },
        onTap = { onTap() },
    )
}

/** The update itself: text on its colour, or its photo or video, fitted to the screen. */
@Composable
private fun StatusContent(update: StatusUpdate, onEnded: () -> Unit, onProgress: (Float) -> Unit) {
    when (val body = update.body) {
        is MessageBody.Text -> Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.fillMaxSize().background(statusBackground(update.backgroundArgb)).padding(32.dp),
        ) {
            Text(
                body.text,
                color = Color.White,
                textAlign = TextAlign.Center,
                style = statusTextStyle(update.font).copy(fontSize = if (body.text.length > 120) 22.sp else 30.sp),
            )
        }
        is MessageBody.Media -> {
            val media = rememberMedia(update.accountId, body.media?.source)
            when (val state = media?.state) {
                is MediaLoad.Ready -> if (body.kind == MediaKind.VIDEO) {
                    InlinePlayer(state.path, sound = true, modifier = Modifier.fillMaxSize(), onEnded = onEnded, onProgress = onProgress)
                } else {
                    MediaPicture(state.path, contentDescription = body.caption, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                }
                is MediaLoad.Failed -> CenteredNote(stringResource(Res.string.status_loading_failed))
                else -> Box(Modifier.fillMaxSize()) {
                    CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color.White)
                }
            }
        }
        else -> CenteredNote(stringResource(Res.string.status_cant_show))
    }
}

@Composable
private fun CenteredNote(text: String) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Text(text, color = Color.White, textAlign = TextAlign.Center)
    }
}

/** Quick reactions and a reply box for someone else's update. */
@Composable
private fun ReplyBar(update: StatusUpdate, onTyping: (Boolean) -> Unit) {
    val app = LocalApp.current
    val emojiStore = app.preferences("emoji")
    val quick = remember { EmojiPrefs(emojiStore).quickReactions().take(6) }
    var text by remember(update.id) { mutableStateOf("") }
    Row(horizontalArrangement = Arrangement.SpaceEvenly, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        quick.forEach { emoji ->
            Text(
                emoji,
                fontSize = 26.sp,
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable {
                        app.appScope.launch {
                            runCatching { app.core.get().whatsappReactToStatus(update.accountId, update.authorId, update.id, emoji) }
                                .onSuccess { app.platform.toast(Res.string.status_reaction_sent) }
                                .onFailure { app.platform.toast(it.userMessage(), long = true) }
                        }
                    }
                    .padding(6.dp),
            )
        }
    }
    fun send() {
        val reply = text.trim()
        if (reply.isEmpty()) return
        text = ""
        app.appScope.launch {
            runCatching { app.core.get().whatsappReplyToStatus(update.accountId, update.authorId, update.id, reply) }
                .onSuccess { app.platform.toast(Res.string.status_reply_sent) }
                .onFailure { app.platform.toast(it.userMessage(), long = true) }
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            placeholder = { Text(stringResource(Res.string.status_reply_hint)) },
            singleLine = true,
            shape = RoundedCornerShape(24.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { send() }),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = Color.White,
                unfocusedTextColor = Color.White,
                focusedBorderColor = Color.White,
                unfocusedBorderColor = Color.White.copy(alpha = 0.6f),
                focusedPlaceholderColor = Color.White.copy(alpha = 0.7f),
                unfocusedPlaceholderColor = Color.White.copy(alpha = 0.7f),
                cursorColor = Color.White,
            ),
            modifier = Modifier.weight(1f).onFocusChanged { onTyping(it.isFocused) },
        )
        Spacer(Modifier.width(8.dp))
        IconButton(onClick = ::send, enabled = text.isNotBlank()) {
            Icon(Icons.AutoMirrored.Filled.Send, stringResource(Res.string.status_send_reply), tint = Color.White)
        }
    }
}

/** Who saw the user's update, latest first, with their reactions. */
@Composable
private fun ViewersSheet(update: StatusUpdate, onDismiss: () -> Unit) {
    AppPopup(onDismissRequest = onDismiss) {
        Column(Modifier.padding(bottom = 24.dp)) {
            Text(
                stringResource(Res.string.status_viewers_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
            )
            if (update.viewers.isEmpty()) {
                Text(
                    stringResource(Res.string.status_no_viewers),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                )
            }
            LazyColumn {
                items(update.viewers, key = { it.userId }) { viewer ->
                    ListItem(
                        leadingContent = {
                            InitialsAvatar(viewer.name, viewer.userId, size = 40.dp, avatarUrl = viewer.avatarUrl, accountId = update.accountId)
                        },
                        supportingContent = { Text(formatChatTimestamp(viewer.timestampMs)) },
                        trailingContent = viewer.reaction?.let { { Text(it, fontSize = 22.sp) } },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    ) { Text(viewer.name, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
            }
        }
    }
}

