package chat.estuary.ui.timeline

import chat.estuary.app.AppServices
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import org.jetbrains.compose.resources.getString
import chat.estuary.platform.toast
import chat.estuary.app.LocalApp
import chat.estuary.resources.*
import chat.estuary.ui.common.SheetDialog
import chat.estuary.ui.common.AppPopup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import chat.estuary.ui.common.onSecondaryClick
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import chat.estuary.ui.common.InitialsAvatar
import chat.estuary.ui.emoji.EmojiGrid
import chat.estuary.ui.emoji.EmojiPrefs
import chat.estuary.core.ImagePack
import chat.estuary.core.ChatRef
import chat.estuary.core.CoreException
import chat.estuary.core.EventContent
import chat.estuary.core.MediaKind
import chat.estuary.core.MessageBody
import chat.estuary.core.NetworkKind
import chat.estuary.core.ReactionGroup
import chat.estuary.core.SendState
import chat.estuary.core.TimelineEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** Reactions offered first, like other messengers. */

/** One of the user's messages whose text can still be changed (not a file's caption, say). */
fun TimelineEvent.editable(): Boolean = canEdit && eventId != null && (content as? EventContent.Message)?.body.let {
    it is MessageBody.Text || it is MessageBody.Emote || it is MessageBody.Notice
}

/** The plain text of a text message, for copying and editing. */
fun TimelineEvent.plainText(): String? = when (val body = (content as? EventContent.Message)?.body) {
    is MessageBody.Text -> body.text
    is MessageBody.Emote -> body.text
    is MessageBody.Notice -> body.text
    is MessageBody.Media -> body.caption.takeIf { it.isNotBlank() }
    else -> null
}

/**
 * What can be done with a message, by name: the rows of its menu ([messageActions]), which the
 * composer's message commands (`/edit`, `/pin`, …: [CommandSpec.message]) run too.
 */
enum class MessageCommand {
    Reply, Copy, Translate, Link, Edit, Retry, Discard, Thread, ReplyPrivately, DeleteForMe, Star,
    Forward, Save, SaveSticker, Select, Pin, Info, History, Source, Report, Delete,

    /** Reacting (the menu's row of emoji, not one of its rows): `/react` without an emoji. */
    React,
}

/** One row of a message's menu: [label] and [icon], and what it does ([run]). */
class MessageAction(
    val command: MessageCommand,
    val label: String,
    val icon: @Composable () -> Unit,
    val run: () -> Unit,
)

/**
 * What can be done with [event] here, in the menu's order: what its long-press menu shows, and
 * what the composer's message commands may do. [onAskDelete] asks before deleting for everyone.
 */
@Composable
fun messageActions(
    event: TimelineEvent,
    onReply: () -> Unit,
    onEdit: () -> Unit,
    onAskDelete: () -> Unit,
    onThread: (() -> Unit)? = null,
    onForward: (() -> Unit)? = null,
    onSelect: (() -> Unit)? = null,
    isPinned: Boolean = false,
    onPin: (() -> Unit)? = null,
    onHistory: (() -> Unit)? = null,
    onSource: (() -> Unit)? = null,
    onRetry: (() -> Unit)? = null,
    onDiscard: (() -> Unit)? = null,
    isStarred: Boolean = false,
    onStar: (() -> Unit)? = null,
    onDeleteForMe: (() -> Unit)? = null,
    onReplyPrivately: (() -> Unit)? = null,
    /** "Message info": when it was sent, who received and read it. */
    onInfo: (() -> Unit)? = null,
    /** WhatsApp groups that allow it: report someone's message to the admins. */
    onReport: (() -> Unit)? = null,
    accountId: String = "",
): List<MessageAction> {
    val copyLabel = stringResource(Res.string.message_copy)
    val app = LocalApp.current
    val platform = app.platform
    val sent = event.eventId != null
    val text = event.plainText()
    // Android's translation, or an app that translates (see Translation).
    val canTranslate = remember { app.translator.available }
    // Matrix messages have links (matrix.to permalinks) to share.
    val linkChat = LocalBubbleExtras.current?.chat?.takeIf { it.network == NetworkKind.MATRIX }
    val editable = event.editable()
    // Any file, picture, video, audio or voice message: a copy on the device, downloaded first if
    // need be (Android: Downloads, Pictures, Movies or Music; the desktop: Downloads).
    val attached = ((event.content as? EventContent.Message)?.body as? MessageBody.Media)?.media
    // A Matrix photo or sticker: into the user's own sticker pack.
    val picture = (event.content as? EventContent.Message)?.body as? MessageBody.Media
    val pictureMedia = picture?.media
    val source = pictureMedia?.source
    val actions = ArrayList<MessageAction>()
    fun add(command: MessageCommand, label: String, icon: @Composable () -> Unit, run: () -> Unit) {
        actions += MessageAction(command, label, icon, run)
    }
    if (event.canReply && sent) {
        add(MessageCommand.Reply, stringResource(Res.string.message_reply), { Icon(painterResource(Res.drawable.ic_reply), null) }, onReply)
    }
    if (text != null) {
        add(MessageCommand.Copy, copyLabel, { Icon(painterResource(Res.drawable.ic_copy), null) }) {
            platform.copyText(text, copyLabel)
            platform.toast(Res.string.message_copied)
        }
    }
    if (text != null && canTranslate) {
        add(MessageCommand.Translate, stringResource(Res.string.message_translate), { Icon(painterResource(Res.drawable.ic_translate), null) }) {
            app.translator.translate(text)
        }
    }
    if (linkChat != null && sent) {
        add(MessageCommand.Link, stringResource(Res.string.message_copy_link), { Icon(painterResource(Res.drawable.ic_link), null) }) {
            copyMessageLink(app, linkChat, event)
        }
    }
    if (editable) add(MessageCommand.Edit, stringResource(Res.string.message_edit), { Icon(Icons.Default.Edit, null) }, onEdit)
    if (onRetry != null) {
        add(MessageCommand.Retry, stringResource(Res.string.message_retry), { Icon(painterResource(Res.drawable.ic_forward), null) }, onRetry)
    }
    if (onDiscard != null) {
        // Still sending: it goes at once, and is deleted for everyone should it still arrive.
        val label = if (event.sendState is SendState.Failed) Res.string.message_discard else Res.string.message_discard_sending
        add(MessageCommand.Discard, stringResource(label), { Icon(Icons.Default.Delete, null) }, onDiscard)
    }
    if (onThread != null && sent) {
        add(MessageCommand.Thread, stringResource(Res.string.message_thread), { Icon(painterResource(Res.drawable.ic_thread), null) }, onThread)
    }
    if (onReplyPrivately != null && sent) {
        add(MessageCommand.ReplyPrivately, stringResource(Res.string.message_reply_privately), { Icon(painterResource(Res.drawable.ic_reply), null) }, onReplyPrivately)
    }
    if (onDeleteForMe != null && sent) {
        add(MessageCommand.DeleteForMe, stringResource(Res.string.message_delete_for_me), { Icon(Icons.Default.Delete, null) }, onDeleteForMe)
    }
    if (onStar != null && sent) {
        add(MessageCommand.Star, stringResource(if (isStarred) Res.string.message_unstar else Res.string.message_star), { Icon(Icons.Default.Star, null) }, onStar)
    }
    if (onForward != null && sent) {
        add(MessageCommand.Forward, stringResource(Res.string.message_forward), { Icon(painterResource(Res.drawable.ic_forward), null) }, onForward)
    }
    if (attached != null && accountId.isNotEmpty()) {
        add(MessageCommand.Save, stringResource(Res.string.media_save), { Icon(painterResource(Res.drawable.ic_download), null) }) {
            app.appScope.launch {
                val path = runCatching { app.core.get().loadMedia(accountId, attached.source) }.getOrNull()
                if (path == null) {
                    platform.toast(Res.string.media_save_failed)
                } else {
                    platform.saveForUser(path, attached.mimetype, attached.filename)
                }
            }
        }
    }
    if (linkChat != null && sent && source != null &&
        (picture.kind == MediaKind.IMAGE || picture.kind == MediaKind.STICKER)
    ) {
        add(MessageCommand.SaveSticker, stringResource(Res.string.sticker_save), { Icon(painterResource(Res.drawable.ic_image), null) }) {
            app.appScope.launch {
                val result = runCatching {
                    val path = app.core.get().loadMedia(linkChat.accountId, source)
                    addStickerFromFile(app, linkChat.accountId, path, pictureMedia.filename ?: picture.caption.takeIf { it.isNotBlank() })
                }
                withContext(Dispatchers.Main) {
                    app.platform.toast(if (result.isSuccess) Res.string.sticker_saved else Res.string.sticker_add_failed)
                }
            }
        }
    }
    if (onSelect != null && sent) {
        add(MessageCommand.Select, stringResource(Res.string.message_select), { Icon(painterResource(Res.drawable.ic_copy), null) }, onSelect)
    }
    if (onPin != null && sent) {
        add(MessageCommand.Pin, stringResource(if (isPinned) Res.string.message_unpin else Res.string.message_pin), { Icon(painterResource(Res.drawable.ic_pin), null) }, onPin)
    }
    if (onInfo != null && sent) add(MessageCommand.Info, stringResource(Res.string.message_info), { Icon(Icons.Default.Info, null) }, onInfo)
    if (onHistory != null && event.isEdited && sent) {
        add(MessageCommand.History, stringResource(Res.string.message_history), { Icon(painterResource(Res.drawable.ic_history), null) }, onHistory)
    }
    if (onSource != null && sent) {
        add(MessageCommand.Source, stringResource(Res.string.message_source), { Icon(painterResource(Res.drawable.ic_code), null) }, onSource)
    }
    if (onReport != null && sent && !event.isOwn) {
        add(MessageCommand.Report, stringResource(Res.string.message_report_admins), { Icon(Icons.Default.Warning, null) }, onReport)
    }
    if (event.canDelete && sent && event.sendState == SendState.Sent) {
        add(MessageCommand.Delete, stringResource(Res.string.message_delete), { Icon(Icons.Default.Delete, null, tint = MaterialTheme.colorScheme.error) }, onAskDelete)
    }
    return actions
}

/** Long-press options of a message: its reactions, then its [actions] ([messageActions]). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MessageActionsSheet(
    event: TimelineEvent,
    onDismiss: () -> Unit,
    onReact: (String) -> Unit,
    actions: List<MessageAction>,
    /** Matrix: the image packs, for reacting with custom emoji. */
    imagePacks: (suspend () -> List<ImagePack>)? = null,
    accountId: String = "",
    /** Opened from the keyboard (Enter on the chosen message): its first row is highlighted at once. */
    fromKeys: Boolean = false,
    /** Reactions can be sent (not to a group the user left). */
    canReact: Boolean = true,
) {
    var picking by remember { mutableStateOf(false) }
    val sent = event.eventId != null && canReact
    val platform = LocalApp.current.platform
    // With a keyboard, each row shows the command that does the same from the message box.
    val commands = platform.mouseAndKeyboard
    // The six quick reactions: the user's own or their most used (Settings › Emoji and reactions).
    val emojiPrefsStore = LocalApp.current.preferences("emoji")
    val emojiPrefs = remember { EmojiPrefs(emojiPrefsStore) }
    val quick = remember { emojiPrefs.quickReactions() }
    val own = event.reactions.filter { it.isOwn }.map { it.key }.toSet()
    val react = { emoji: String ->
        if (emoji !in own) emojiPrefs.usedReaction(emoji)
        onReact(emoji)
        onDismiss()
    }
    // A hardware keyboard: ↑ and ↓ go through the rows (↑ from the first: the reactions, where
    // ← and → choose), Enter does the highlighted one. The highlight: [NO_ROW] until an arrow key
    // (unless opened from the keyboard), [REACTIONS], or an action's place.
    val keys = platform.hardwareKeyboard
    var row by remember { mutableIntStateOf(if (fromKeys && actions.isNotEmpty()) 0 else NO_ROW) }
    var reaction by remember { mutableIntStateOf(0) }
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    if (keys) LaunchedEffect(Unit) { val _ = runCatching { focus.requestFocus() } }
    val onKey = { event: KeyEvent ->
        val firstRow = if (actions.isNotEmpty()) 0 else REACTIONS
        when (event.key) {
            Key.DirectionDown -> {
                row = when {
                    row == NO_ROW || row == REACTIONS -> firstRow
                    else -> (row + 1).coerceAtMost(actions.lastIndex)
                }
                true
            }
            Key.DirectionUp -> {
                row = when {
                    row == NO_ROW -> firstRow
                    row > 0 -> row - 1
                    sent -> REACTIONS
                    else -> row
                }
                true
            }
            Key.DirectionLeft, Key.DirectionRight -> if (row == REACTIONS) {
                reaction = (reaction + if (event.key == Key.DirectionLeft) -1 else 1).coerceIn(0, quick.size)
                true
            } else {
                false
            }
            Key.Enter, Key.NumPadEnter, Key.Spacebar -> when {
                row == REACTIONS && reaction < quick.size -> {
                    react(quick[reaction])
                    true
                }
                row == REACTIONS -> {
                    picking = true
                    true
                }
                row >= 0 -> {
                    actions.getOrNull(row)?.let { action ->
                        action.run()
                        onDismiss()
                    }
                    true
                }
                else -> false
            }
            else -> false
        }
    }
    AppPopup(onDismissRequest = onDismiss, scrollable = true) {
        Column(
            Modifier
                .padding(bottom = 24.dp)
                .then(
                    if (keys) {
                        Modifier
                            .focusRequester(focus)
                            .onFocusChanged { focused = it.isFocused }
                            .focusable()
                            // Only while the menu itself has focus: Tab still goes from button to button.
                            .onPreviewKeyEvent { event -> focused && event.type == KeyEventType.KeyDown && onKey(event) }
                    } else {
                        Modifier
                    },
                ),
        ) {
            if (sent) {
                Row(
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    val ring = MaterialTheme.colorScheme.primary
                    quick.forEachIndexed { index, emoji ->
                        val lit = row == REACTIONS && reaction == index
                        Surface(
                            shape = CircleShape,
                            color = if (emoji in own) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                            border = if (lit) BorderStroke(2.dp, ring) else null,
                            onClick = { react(emoji) },
                        ) {
                            Text(emoji, fontSize = 26.sp, modifier = Modifier.padding(8.dp))
                        }
                    }
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        border = if (row == REACTIONS && reaction == quick.size) BorderStroke(2.dp, ring) else null,
                        onClick = { picking = true },
                    ) {
                        Icon(
                            Icons.Default.Add,
                            stringResource(Res.string.message_more_reactions),
                            modifier = Modifier.padding(10.dp).size(22.dp),
                        )
                    }
                }
            }
            actions.forEachIndexed { index, action ->
                Option(
                    action.label,
                    action.icon,
                    command = if (commands) commandFor(action.command) else null,
                    highlighted = index == row,
                ) {
                    action.run()
                    onDismiss()
                }
            }
        }
    }
    if (picking) {
        EmojiPickerDialog(onDismiss = { picking = false }, packs = imagePacks, accountId = accountId) { emoji ->
            picking = false
            // Custom emoji (pictures) stay out of the quick reactions, which are text.
            if (!emoji.startsWith("mxc://")) emojiPrefs.usedReaction(emoji)
            onReact(emoji)
            onDismiss()
        }
    }
}

/** "Delete for everyone?", before [onDelete]. */
@Composable
fun DeleteMessageDialog(onDismiss: () -> Unit, onDelete: () -> Unit) {
    SheetDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.message_delete_title)) },
        text = { Text(stringResource(Res.string.message_delete_text)) },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                onDelete()
            }) { Text(stringResource(Res.string.message_delete), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(Res.string.action_cancel)) }
        },
    )
}

/** The command typed for [command] ("/edit"), if it has one. */
private fun commandFor(command: MessageCommand): String? =
    CommandSpec.entries.firstOrNull { it.message == command && it.wants != false }?.let { "/" + it.command }

@Composable
private fun Option(
    label: String,
    icon: @Composable () -> Unit,
    command: String? = null,
    /** The keyboard's highlight is on it: marked, and scrolled into sight. */
    highlighted: Boolean = false,
    onClick: () -> Unit,
) {
    val sight = remember { BringIntoViewRequester() }
    if (highlighted) LaunchedEffect(Unit) { sight.bringIntoView() }
    ListItem(
        leadingContent = icon,
        trailingContent = command?.let {
            { Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.bringIntoViewRequester(sight).highlighted(highlighted).combinedClickableCompat(onClick),
    ) { Text(label) }
}

/** The menu's keyboard highlight: on nothing yet, or on the row of reactions. */
private const val NO_ROW = -2
private const val REACTIONS = -1

@OptIn(ExperimentalFoundationApi::class)
private fun Modifier.combinedClickableCompat(onClick: () -> Unit) = combinedClickable(onClick = onClick)

/**
 * Copies a matrix.to link to the message, with servers that can find its room (from the core, as
 * Element does; if that fails, the sender's server).
 */
private fun copyMessageLink(app: AppServices, chat: ChatRef, event: TimelineEvent) {
    val eventId = event.eventId ?: return
    app.appScope.launch {
        val link = try {
            app.core.get().matrixMessageLink(chat, eventId)
        } catch (_: CoreException) {
            messagePermalink(chat.id, eventId, serverOf(event.senderId))
        }
        withContext(Dispatchers.Main) {
            app.platform.copyText(link, getString(Res.string.message_copy_link))
            app.platform.toast(Res.string.message_link_copied)
        }
    }
}

/**
 * Every emoji, to react with, in a dialog. With [packs] (Matrix), a second tab has the image
 * packs' custom emoji: picking one gives its picture's `mxc://` URL (MSC4027 reactions).
 */
@Composable
fun EmojiPickerDialog(
    onDismiss: () -> Unit,
    packs: (suspend () -> List<ImagePack>)? = null,
    accountId: String = "",
    onPicked: (String) -> Unit,
) {
    AppPopup(onDismissRequest = onDismiss) {
        Box {
            Column(Modifier.fillMaxWidth().height(480.dp)) {
                var custom by remember { mutableStateOf(false) }
                if (packs != null) {
                    androidx.compose.material3.PrimaryTabRow(
                        selectedTabIndex = if (custom) 1 else 0,
                        containerColor = Color.Transparent,
                    ) {
                        androidx.compose.material3.Tab(
                            selected = !custom,
                            onClick = { custom = false },
                            text = { Text(stringResource(Res.string.composer_emoji_tab)) },
                        )
                        androidx.compose.material3.Tab(
                            selected = custom,
                            onClick = { custom = true },
                            text = { Text(stringResource(Res.string.custom_emoji_tab)) },
                        )
                    }
                }
                Box(Modifier.weight(1f).padding(8.dp)) {
                    if (custom && packs != null) {
                        CustomEmojiGrid(accountId = accountId, load = packs, onPick = { onPicked(it.url) })
                    } else {
                        EmojiGrid(onPick = onPicked, modifier = Modifier.fillMaxSize())
                    }
                }
            }
        }
    }
}

/** A reaction: the emoji, or the picture of a custom one (`mxc://`), [size] tall. */
@Composable
fun ReactionKey(key: String, accountId: String, size: androidx.compose.ui.unit.TextUnit) {
    if (key.startsWith("mxc://")) {
        val height = with(androidx.compose.ui.platform.LocalDensity.current) { size.toDp() } * 1.2f
        Box(Modifier.size(height)) { CustomEmojiPicture(CustomEmoji(key, ""), accountId) }
    } else {
        Text(key, fontSize = size)
    }
}

/** Tap to toggle yours. On desktop, hover for a preview and right-click for the full list. */
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun ReactionChips(reactions: List<ReactionGroup>, accountId: String, onToggle: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val desktop = LocalApp.current.platform.mouseAndKeyboard
    val touch = LocalApp.current.platform.touch
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.padding(top = 2.dp),
    ) {
        reactions.forEach { reaction ->
            var showWho by remember(reaction.key) { mutableStateOf(false) }
            val tooltipState = if (desktop && reaction.reactors.isNotEmpty()) rememberTooltipState() else null
            val showReactors = {
                tooltipState?.dismiss()
                showWho = true
            }
            Box {
                val chip: @Composable () -> Unit = {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (reaction.isOwn) colors.primaryContainer else colors.surfaceContainerHigh,
                        border = if (reaction.isOwn) BorderStroke(1.dp, colors.primary) else null,
                        modifier = Modifier
                            .onSecondaryClick(if (desktop) showReactors else null)
                            .combinedClickable(
                                onClick = { onToggle(reaction.key) },
                                onLongClick = if (!touch) null else showReactors,
                            ),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        ) {
                            ReactionKey(reaction.key, accountId, 15.sp)
                            if (reaction.count > 1u) {
                                Text(
                                    " ${reaction.count}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (reaction.isOwn) colors.onPrimaryContainer else colors.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                if (tooltipState == null) {
                    chip()
                } else {
                    TooltipBox(
                        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
                        state = tooltipState,
                        enableUserInput = !showWho,
                        tooltip = {
                            PlainTooltip {
                                Column {
                                    val preview = reaction.reactors.take(5)
                                    preview.forEach { Text(it.name, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                    val others = reaction.reactors.size - preview.size
                                    if (others > 0) {
                                        Text(pluralStringResource(Res.plurals.timeline_seen_by_more, others, others))
                                    }
                                }
                            }
                        },
                        content = chip,
                    )
                }
                DropdownMenu(expanded = showWho, onDismissRequest = { showWho = false }) {
                    val openPerson = LocalOpenPerson.current
                    reaction.reactors.forEach { reactor ->
                        DropdownMenuItem(
                            leadingIcon = {
                                InitialsAvatar(reactor.name, reactor.userId, size = 36.dp, avatarUrl = reactor.avatarUrl, accountId = accountId)
                            },
                            text = { Text(reactor.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            trailingIcon = { ReactionKey(reaction.key, accountId, 18.sp) },
                            // Their profile (Message, Mention, …).
                            onClick = {
                                showWho = false
                                openPerson?.open(reactor.userId, reactor.name, reactor.avatarUrl)
                            },
                        )
                    }
                }
            }
        }
    }
}
