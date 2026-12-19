package chat.estuary.ui.inbox

import chat.estuary.ui.common.onSecondaryClick
import chat.estuary.app.LocalApp
import org.jetbrains.compose.resources.painterResource
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import chat.estuary.resources.*
import chat.estuary.ui.common.SendingClock
import chat.estuary.ui.common.chatNameStyle
import androidx.compose.foundation.shape.RoundedCornerShape
import chat.estuary.core.MediaKind
import chat.estuary.core.MessageBody
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.estuary.core.ChatPreview
import chat.estuary.core.ChatSummary
import chat.estuary.core.EventContent
import chat.estuary.core.SpaceSummary
import chat.estuary.ui.common.InitialsAvatar
import chat.estuary.ui.common.eventContentText
import chat.estuary.ui.common.formatChatTimestamp
import chat.estuary.ui.theme.ListDensity
import chat.estuary.ui.theme.LocalAppearance
import chat.estuary.ui.media.rememberMedia
import chat.estuary.ui.timeline.Drafts
import chat.estuary.ui.timeline.previewText
import chat.estuary.ui.timeline.typingText
import org.jetbrains.compose.resources.stringResource

/**
 * One chat in a list: avatar with network badge, name and time, latest message and unread state.
 * Density and preview lines follow the user's appearance settings. A [space] (the space or
 * community the chat is in, see [rememberChatSpaces]) shows on the avatar's other corner and
 * after the name. [onAvatarClick]: what tapping the avatar does (the chat's info); without it the
 * avatar opens the chat like the rest of the row.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatRow(
    chat: ChatSummary,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    space: SpaceSummary? = null,
    onAvatarClick: (() -> Unit)? = null,
    /** Set while a call is going on in the chat: its "join" button. */
    onJoinCall: (() -> Unit)? = null,
    /** Others typing in the chat, shown instead of the latest message. */
    typing: List<String>? = null,
) {
    val unread = chat.unreadCount > 0u || chat.isMarkedUnread
    val colors = MaterialTheme.colorScheme
    val appearance = LocalAppearance.current
    val compact = appearance.density == ListDensity.Compact
    val background = if (selected) colors.secondaryContainer else colors.surface
    val desktop = if (androidx.compose.ui.platform.LocalInspectionMode.current) false else LocalApp.current.platform.mouseAndKeyboard
    val touch = if (androidx.compose.ui.platform.LocalInspectionMode.current) true else LocalApp.current.platform.touch
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp)
            .clip(MaterialTheme.shapes.large)
            .background(background)
            .onSecondaryClick(onLongClick)
            .rowOptionsShortcut(if (desktop) onLongClick else null)
            .combinedClickable(onClick = onClick, onLongClick = if (desktop) null else onLongClick)
            .padding(horizontal = 8.dp, vertical = if (compact) 6.dp else 10.dp),
    ) {
        val avatarSize = if (compact) 40.dp else 52.dp
        // The avatar (and its badges) has its own tap; a long press there still does what the
        // row's does (a picture itself is long-pressed to see it full size, in InitialsAvatar).
        val avatarTap = if (onAvatarClick != null) {
            Modifier.combinedClickable(
                onClickLabel = stringResource(Res.string.ci_title),
                onLongClick = if (!touch) null else onLongClick,
                onClick = onAvatarClick,
            )
        } else {
            Modifier
        }
        Box(avatarTap) {
            InitialsAvatar(
                name = chat.name,
                id = chat.chat.id,
                network = chat.chat.network,
                size = avatarSize,
                avatarUrl = chat.avatarUrl,
                accountId = chat.chat.accountId,
                onClick = onAvatarClick ?: onClick,
            )
            // Top start: the network badge is at the bottom end.
            if (space != null) SpaceBadge(space, avatarSize, ring = background, modifier = Modifier.align(Alignment.TopStart))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val name = @Composable { nameModifier: Modifier ->
                    Text(
                        chat.name,
                        style = chatNameStyle,
                        fontWeight = if (unread) FontWeight.Bold else FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = nameModifier,
                    )
                }
                // Not after a name that already says it (a community's announcements group).
                if (space != null && !space.name.equals(chat.name, ignoreCase = true)) {
                    NameWithSpace(space, Modifier.weight(1f)) { name(Modifier) }
                } else {
                    name(Modifier.weight(1f))
                }
                if (chat.isFavourite) {
                    Icon(
                        Icons.Default.Star,
                        contentDescription = stringResource(Res.string.chat_option_favourite),
                        tint = colors.primary,
                        modifier = Modifier.padding(start = 4.dp).size(16.dp),
                    )
                }
                chat.lastActivityMs?.let { ms ->
                    val time = remember(ms) { formatChatTimestamp(ms) }
                    Text(
                        time,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (unread) FontWeight.Bold else FontWeight.Medium,
                        color = if (unread) colors.primary else colors.onSurfaceVariant,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
            if (appearance.previewLines > 0) {
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val app = LocalApp.current
                    val drafts = app.drafts.current
                    val pollDrafts = app.pollDrafts.current
                    // A text draft, else an unsent poll ("📊 question").
                    val draft = drafts[Drafts.key(chat.chat)]
                        ?: pollDrafts[Drafts.key(chat.chat)]?.let { "📊 " + it.question.ifBlank { "…" } }
                    if (draft == null) chat.preview?.let { PreviewThumbnail(it, chat.chat.accountId) }
                    // The user's last message is still on its way.
                    if (draft == null && chat.preview?.isSending == true) SendingClock(colors.onSurfaceVariant, Modifier.padding(end = 6.dp))
                    val typingNow = !typing.isNullOrEmpty()
                    Text(
                        when {
                            typingNow -> AnnotatedString(typingText(typing.orEmpty(), chat.isDirect))
                            draft != null -> androidx.compose.ui.text.buildAnnotatedString {
                                pushStyle(androidx.compose.ui.text.SpanStyle(color = colors.error))
                                append(stringResource(Res.string.preview_draft))
                                pop()
                                append(" " + draft.replace('\n', ' '))
                            }
                            else -> chat.preview?.let { previewText(it, chat.isDirect) } ?: AnnotatedString("")
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = when {
                            typingNow -> colors.primary
                            unread -> colors.onSurface
                            else -> colors.onSurfaceVariant
                        },
                        maxLines = if (compact) 1 else appearance.previewLines,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    onJoinCall?.let { JoinCallChip(it) }
                    UnreadIndicator(chat)
                }
            } else {
                Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                    onJoinCall?.let { JoinCallChip(it) }
                    UnreadIndicator(chat)
                }
            }
        }
    }
}

/** Opens a focused chat row's context menu with Shift+F10 or the Menu key. */
internal fun Modifier.rowOptionsShortcut(action: (() -> Unit)?): Modifier {
    if (action == null) return this
    return onPreviewKeyEvent { event ->
        if (event.type == KeyEventType.KeyDown && (event.key == Key.Menu || (event.key == Key.F10 && event.isShiftPressed))) {
            action()
            true
        } else {
            false
        }
    }
}

/** A call is going on in the chat: tapping joins it. */
@Composable
private fun JoinCallChip(onClick: () -> Unit) {
    androidx.compose.material3.Surface(
        onClick = onClick,
        shape = androidx.compose.foundation.shape.CircleShape,
        color = androidx.compose.ui.graphics.Color(0xFF1E8E3E),
        contentColor = androidx.compose.ui.graphics.Color.White,
        modifier = Modifier.padding(start = 6.dp),
    ) {
        Icon(
            painterResource(Res.drawable.ic_call),
            contentDescription = stringResource(Res.string.call_join_ongoing),
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp).size(16.dp),
        )
    }
}

/** An invitation: who invited, with Accept / Decline. */
@Composable
fun InviteRow(chat: ChatSummary, responding: Boolean, onRespond: (Boolean) -> Unit) {
    val invite = chat.invite ?: return
    val inviter = invite.inviterName ?: invite.inviterId
    Row(
        verticalAlignment = Alignment.Top,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        InitialsAvatar(
            name = chat.name,
            id = chat.chat.id,
            network = chat.chat.network,
            avatarUrl = chat.avatarUrl,
            accountId = chat.chat.accountId,
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                chat.name,
                style = chatNameStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                when {
                    chat.isDirect -> stringResource(Res.string.invite_direct)
                    inviter != null -> stringResource(Res.string.invite_from, inviter)
                    else -> stringResource(Res.string.invite_unknown)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 8.dp),
            ) {
                if (responding) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                } else {
                    OutlinedButton(onClick = { onRespond(false) }) { Text(stringResource(Res.string.invite_decline)) }
                    Button(onClick = { onRespond(true) }) { Text(stringResource(Res.string.invite_accept)) }
                }
            }
        }
    }
}

@Composable
fun SectionHeader(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 4.dp),
    )
}

/** A centred message for empty or loading lists. */
@Composable
fun EmptyState(title: String, body: String? = null, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.widthIn(max = 360.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            if (body != null) {
                Text(
                    body,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
fun previewText(preview: ChatPreview, isDirect: Boolean): AnnotatedString {
    val text = eventContentText(preview.content, preview.isOwn)
    if (preview.content is EventContent.State) return AnnotatedString(text)
    // "You: " / "Alice: " before the (formatted) message.
    val senderName = preview.senderName
    val prefix = when {
        preview.isOwn -> stringResource(Res.string.preview_own, "")
        !isDirect && senderName != null -> stringResource(Res.string.preview_sender, senderName, "")
        else -> ""
    }
    val html = when (val body = (preview.content as? EventContent.Message)?.body) {
        is MessageBody.Text -> body.html
        is MessageBody.Notice -> body.html
        else -> null
    }
    return remember(prefix, text, html) { previewText(prefix, text, html) }
}

/** A small picture before the preview of a photo, video or sticker (like Beeper). */
@Composable
private fun PreviewThumbnail(preview: ChatPreview, accountId: String) {
    val body = (preview.content as? EventContent.Message)?.body as? MessageBody.Media ?: return
    if (body.kind != MediaKind.IMAGE && body.kind != MediaKind.VIDEO && body.kind != MediaKind.STICKER) return
    val thumbnail = rememberMedia(accountId, body.media?.thumbnail)?.path ?: return
    coil3.compose.AsyncImage(
        model = thumbnail,
        contentDescription = null,
        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
        modifier = Modifier
            .padding(end = 6.dp)
            .size(22.dp)
            .clip(RoundedCornerShape(5.dp)),
    )
}

/** Unread count (or "@" for mentions) in an accent pill, or a dot for "marked unread". */
@Composable
private fun UnreadIndicator(chat: ChatSummary) {
    val count = chat.unreadCount.toInt()
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        // Muted: a crossed-out bell, and a quiet count.
        if (chat.isMuted) {
            Icon(
                painterResource(Res.drawable.ic_notifications_off),
                contentDescription = stringResource(Res.string.chat_muted),
                tint = colors.onSurfaceVariant,
                modifier = Modifier.padding(start = 6.dp).size(16.dp),
            )
        }
        // Mentioned (or replied to) in an unread message.
        if (chat.mentionCount > 0u) {
            CountBadge("@", colors.primary, colors.onPrimary, stringResource(Res.string.chat_mentioned))
        }
        val text = when {
            count > 0 -> if (count > 999) "999+" else count.toString()
            chat.isMarkedUnread -> null
            else -> return@Row
        }
        val background = if (chat.isMuted) colors.outline else colors.primary
        CountBadge(text, background, if (chat.isMuted) colors.surface else colors.onPrimary, null)
    }
}

/** A round badge with [text] (a dot when `null`). */
@Composable
fun CountBadge(text: String?, background: Color, content: Color, description: String?) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .padding(start = 6.dp)
            .then(if (text == null) Modifier.size(10.dp) else Modifier.height(20.dp).widthIn(min = 20.dp))
            .background(background, CircleShape)
            .padding(horizontal = if (text == null) 0.dp else 6.dp)
            .then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier),
    ) {
        if (text != null) {
            Text(text, style = MaterialTheme.typography.labelSmall, color = content, maxLines = 1)
        }
    }
}
