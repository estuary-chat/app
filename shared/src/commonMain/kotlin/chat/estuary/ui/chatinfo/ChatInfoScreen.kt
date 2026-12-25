package chat.estuary.ui.chatinfo

import chat.estuary.widgets.WidgetsInfoSection
import chat.estuary.widgets.widgetRequests
import chat.estuary.platform.epochMillis
import chat.estuary.platform.localDayTimeText
import chat.estuary.platform.rememberMediaPicker
import chat.estuary.ui.timeline.MessageText
import chat.estuary.ui.channels.ChannelInfoScreen
import chat.estuary.ui.channels.isWhatsAppChannel
import chat.estuary.notifications.ChatWindowResult
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.painterResource
import chat.estuary.platform.toast
import chat.estuary.app.LocalApp
import chat.estuary.resources.*
import chat.estuary.ui.common.SheetDialog
import chat.estuary.ui.settings.RoomPackPopup

import chat.estuary.notifications.ChatTarget
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.estuary.core.ChatChange
import chat.estuary.core.ChatDetails
import chat.estuary.core.ChatRef
import chat.estuary.core.MemberState
import chat.estuary.core.NetworkKind
import chat.estuary.core.NotificationLevel
import chat.estuary.ui.common.InitialsAvatar
import chat.estuary.ui.common.coreViewModel
import chat.estuary.ui.matrix.LeaveSpaceDialog
import chat.estuary.ui.matrix.PeerVerificationRow
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** What the chat info screen can open. */
interface ChatInfoNavigation {
    fun members(chat: ChatRef)
    fun permissions(chat: ChatRef)
    fun access(chat: ChatRef)
    fun invite(chat: ChatRef)
    /** A space's (community's) rooms. */
    fun rooms(chat: ChatRef) {}
    /** A new room (group) in a space (community). */
    fun createIn(chat: ChatRef) {}
    /** Media, links and docs. */
    fun gallery(chat: ChatRef) {}
    /** The chat's downloaded files, to clear them. */
    fun storage(chat: ChatRef, title: String) {}
    fun starred(chat: ChatRef) {}
    /** Matrix: the room's threads. */
    fun threads(chat: ChatRef) {}
    /** Matrix: verify [userId], the other person of a direct chat. */
    fun verifyUser(accountId: String, userId: String, name: String) {}
    fun back()
    /** After leaving: back to the chat list. */
    fun left()
    /** The chat now floats as a bubble: close it here too. */
    fun bubbled() = left()
}

@Composable
fun chatInfoViewModel(chat: ChatRef) = coreViewModel(key = "chatinfo:${chat.accountId}:${chat.id}") { ChatInfoViewModel(it, chat) }

/**
 * Chat info, one layout for both networks (WhatsApp's group info and Element X's room details):
 * picture, name and description; quick actions; notifications; people; settings (only what the
 * user's role allows); and at the bottom block / report / leave.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatInfoScreen(chat: ChatRef, nav: ChatInfoNavigation, modifier: Modifier = Modifier) {
    // A WhatsApp channel has an info of its own (no members, settings or media of a chat).
    if (chat.isWhatsAppChannel()) {
        ChannelInfoScreen(chat, onBack = nav::back, onLeft = nav::left, modifier = modifier)
        return
    }
    val platform = LocalApp.current.platform
    val viewModel = chatInfoViewModel(chat)
    val state by viewModel.state.collectAsStateWithLifecycle()
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(viewModel) { viewModel.messages.collect { snackbar.showSnackbar(it) } }
    LaunchedEffect(state.left) { if (state.left) nav.left() }
    val details = state.details
    var editing by remember { mutableStateOf(false) }
    var choosing by remember { mutableStateOf<Choice?>(null) }
    var confirm by remember { mutableStateOf<Confirm?>(null) }
    val reportedText = stringResource(Res.string.ci_reported)
    var showPack by remember { mutableStateOf(false) }
    if (showPack) RoomPackPopup(chat) { showPack = false }
    var exporting by remember { mutableStateOf(false) }
    if (exporting) state.details?.let { ExportChatSheet(chat, it.name) { exporting = false } }
    var leavingSpace by remember { mutableStateOf(false) }
    val bubbleHint = stringResource(Res.string.bubble_needs_approval)
    val pickAvatar = rememberMediaPicker { uris ->
        viewModel.changeAvatar(app.mediaTools, uris.first())
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = nav::back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.action_back)) } },
                title = {
                    Text(
                        stringResource(
                            when {
                                details == null -> Res.string.ci_title
                                details.isSpace && chat.network == NetworkKind.WHATS_APP -> Res.string.ci_title_community
                                details.isSpace -> Res.string.ci_title_space
                                details.isDirect -> Res.string.ci_title_contact
                                else -> Res.string.ci_title_group
                            },
                        ),
                    )
                },
                actions = {
                    if (details != null && (details.can.rename || details.can.changeTopic)) {
                        IconButton(onClick = { editing = true }) { Icon(Icons.Default.Edit, stringResource(Res.string.ci_edit)) }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        if (details == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                if (state.error != null) Text(state.error!!, textAlign = TextAlign.Center) else CircularProgressIndicator()
            }
            return@Scaffold
        }
        val whatsApp = chat.network == NetworkKind.WHATS_APP
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp), modifier = Modifier.padding(padding)) {
            item {
                Header(
                    details,
                    onChangeAvatar = if (details.can.changeAvatar) {
                        { pickAvatar() }
                    } else {
                        null
                    },
                    // A picture set on the chat goes; a direct chat shows the other person's again.
                    onRemoveAvatar = if (details.can.changeAvatar && details.hasOwnAvatar) {
                        { viewModel.change(ChatChange.RemoveAvatar) }
                    } else {
                        null
                    },
                    onEditTopic = if (details.can.changeTopic && !details.isDirect) {
                        { editing = true }
                    } else {
                        null
                    },
                )
            }
            item {
                QuickActions(
                    details = details,
                    onMute = {
                        val muted = details.notifications == NotificationLevel.MUTE
                        viewModel.change(ChatChange.Notifications(if (muted) NotificationLevel.ALL else NotificationLevel.MUTE))
                    },
                    onInvite = { nav.invite(chat) },
                    onShare = {
                        scope.launch {
                            viewModel.inviteLink(false)?.let { link ->
                                app.platform.shareText(link)
                            }
                        }
                    },
                )
            }
            if (!details.isSpace) {
                item {
                    Card(stringResource(Res.string.ci_section_notifications)) {
                        InfoRow(
                            Icons.Default.Notifications,
                            stringResource(Res.string.ci_notifications),
                            details.mutedUntilMs?.let { until ->
                                stringResource(Res.string.ci_muted_until, localDayTimeText(until))
                            } ?: notificationLabel(details.notifications),
                        ) { choosing = Choice.Notifications }
                        // The chat as a floating bubble (Android conversation bubbles).
                        if (app.chatWindows.available) InfoRow(
                            painterIcon = Res.drawable.ic_open_bubble,
                            title = stringResource(Res.string.timeline_open_bubble),
                            subtitle = stringResource(Res.string.ci_bubble_hint),
                        ) {
                            scope.launch {
                                val target = ChatTarget(chat, details.name, details.isDirect)
                                when (app.chatWindows.open(target, details.avatarUrl)) {
                                    ChatWindowResult.Shown -> nav.bubbled()
                                    // Long: it's for when the user comes back from Android's settings.
                                    ChatWindowResult.NeedsApproval -> snackbar.showSnackbar(bubbleHint, duration = SnackbarDuration.Long)
                                    ChatWindowResult.Blocked -> Unit
                                }
                            }
                        }
                    }
                }
            }
            val peer = details.peerId
            if (details.isDirect && !whatsApp && peer != null) {
                item {
                    Card(null) {
                        PeerVerificationRow(chat.accountId, peer) { nav.verifyUser(chat.accountId, peer, details.name) }
                    }
                }
            }
            // Matrix rooms' widgets: each opens in the chat.
            if (!details.isSpace && !whatsApp) {
                item {
                    WidgetsInfoSection(
                        chat,
                        onRequest = { request ->
                            widgetRequests.value = request
                            nav.back()
                        },
                        card = { title, content -> Card(title) { content() } },
                    )
                }
            }
            if (details.isSpace) {
                item {
                    Card(stringResource(if (whatsApp) Res.string.space_groups else Res.string.space_rooms)) {
                        InfoRow(
                            Icons.AutoMirrored.Filled.List,
                            stringResource(if (whatsApp) Res.string.space_manage_groups else Res.string.space_manage_rooms),
                        ) { nav.rooms(chat) }
                        if (details.can.manageRooms) {
                            InfoRow(Icons.Default.Add, stringResource(if (whatsApp) Res.string.space_new_group else Res.string.space_new_room)) {
                                nav.createIn(chat)
                            }
                        }
                    }
                }
            }
            if (!details.isDirect) {
                item {
                    Card(stringResource(Res.string.ci_section_people)) {
                        val requests = state.members.orEmpty().count { it.state == MemberState.REQUESTED }
                        InfoRow(
                            Icons.Default.Person,
                            pluralStringResource(Res.plurals.ci_members, details.memberCount.toInt(), details.memberCount.toInt()),
                            if (requests > 0) pluralStringResource(Res.plurals.ci_requests, requests, requests) else null,
                        ) { nav.members(chat) }
                        if (details.can.invite) {
                            InfoRow(Icons.Default.Add, stringResource(Res.string.ci_add_people)) { nav.invite(chat) }
                        }
                        if (!whatsApp || details.can.changeGroupSettings || details.can.invite) {
                            InfoRow(Icons.Default.Share, stringResource(Res.string.ci_invite_link)) {
                                scope.launch {
                                    viewModel.inviteLink(false)?.let { link ->
                                        platform.copyText(link, "link")
                                        platform.toast(Res.string.ci_link_copied, link, long = true)
                                    }
                                }
                            }
                        }
                        if (whatsApp && details.can.changeGroupSettings) {
                            InfoRow(Icons.Default.Warning, stringResource(Res.string.ci_reset_link), stringResource(Res.string.ci_reset_link_hint)) {
                                confirm = Confirm.ResetLink
                            }
                        }
                    }
                }
            }
            if (!details.isSpace) {
                item {
                    Card(null) {
                        InfoRow(painterIcon = Res.drawable.ic_image, title = stringResource(Res.string.gallery_title)) { nav.gallery(chat) }
                        InfoRow(painterIcon = Res.drawable.ic_storage, title = stringResource(Res.string.storage_chat_row)) { nav.storage(chat, details.name) }
                        InfoRow(painterIcon = Res.drawable.ic_file, title = stringResource(Res.string.export_title)) { exporting = true }
                        InfoRow(Icons.Default.Star, stringResource(Res.string.starred_title)) { nav.starred(chat) }
                        if (!whatsApp && !details.isDirect) {
                            InfoRow(painterIcon = Res.drawable.ic_thread, title = stringResource(Res.string.threads_title)) { nav.threads(chat) }
                        }
                        if (!whatsApp) {
                            // The room's custom emoji and stickers: use them everywhere, or add to them.
                            InfoRow(painterIcon = Res.drawable.ic_sticker, title = stringResource(Res.string.packs_room)) { showPack = true }
                        }
                    }
                }
            }
            if (!details.isDirect) {
                item {
                    if (whatsApp) {
                        // The admins' switches have a screen of their own (as on WhatsApp).
                        Card(stringResource(Res.string.ci_section_group_settings)) {
                            InfoRow(Icons.Default.Lock, stringResource(Res.string.ci_group_permissions), stringResource(Res.string.ci_group_permissions_hint)) {
                                nav.permissions(chat)
                            }
                            if (!details.isSpace) {
                                InfoRow(
                                    painterIcon = Res.drawable.ic_history,
                                    title = stringResource(Res.string.ci_disappearing),
                                    subtitle = disappearingLabel(details.disappearingSeconds ?: 0u),
                                    enabled = details.can.changeGroupSettings && !state.busy,
                                    onClick = { choosing = Choice.Disappearing },
                                )
                            }
                        }
                    } else {
                        Card(stringResource(Res.string.ci_section_settings)) {
                            InfoRow(Icons.Default.Lock, stringResource(Res.string.ci_permissions), stringResource(Res.string.ci_permissions_hint)) { nav.permissions(chat) }
                            InfoRow(Icons.Default.Share, stringResource(Res.string.ci_access), stringResource(Res.string.ci_access_hint)) { nav.access(chat) }
                            if (!details.isSpace) {
                                InfoRow(
                                    Icons.Default.Lock,
                                    stringResource(Res.string.ci_encryption),
                                    stringResource(if (details.isEncrypted) Res.string.ci_encryption_on else Res.string.ci_encryption_off),
                                ) { if (!details.isEncrypted && details.can.enableEncryption) confirm = Confirm.Encrypt }
                            }
                        }
                    }
                }
            } else if (!whatsApp) {
                item {
                    Card(stringResource(Res.string.ci_section_settings)) {
                        InfoRow(
                            Icons.Default.Lock,
                            stringResource(Res.string.ci_encryption),
                            stringResource(if (details.isEncrypted) Res.string.ci_encryption_on else Res.string.ci_encryption_off),
                        ) { if (!details.isEncrypted && details.can.enableEncryption) confirm = Confirm.Encrypt }
                    }
                }
            }
            // A WhatsApp one-to-one chat's own disappearing-messages timer (groups have it above).
            if (whatsApp && details.isDirect) {
                item {
                    Card(null) {
                        InfoRow(
                            painterIcon = Res.drawable.ic_history,
                            title = stringResource(Res.string.ci_disappearing),
                            subtitle = disappearingLabel(details.disappearingSeconds ?: 0u),
                            enabled = !state.busy,
                            onClick = { choosing = Choice.Disappearing },
                        )
                    }
                }
            }
            item {
                Card(null) {
                    // WhatsApp: clear or delete the chat, here and on the phone, once the user
                    // turned that on (Preferences; off while Estuary is in testing).
                    val syncDeletes = app.prefs.prefs.collectAsStateWithLifecycle().value.whatsAppSyncDeletes
                    if (whatsApp && !details.isSpace && syncDeletes) {
                        InfoRow(Icons.Default.Delete, stringResource(Res.string.ci_clear_chat), danger = true) { confirm = Confirm.Clear }
                        InfoRow(Icons.Default.Delete, stringResource(Res.string.ci_delete_chat), danger = true) { confirm = Confirm.DeleteChat }
                    }
                    val peer = details.peerId
                    if (peer != null) {
                        val blocked = details.peerBlocked == true
                        InfoRow(Icons.Default.Warning, stringResource(if (blocked) Res.string.ci_unblock else Res.string.ci_block), danger = !blocked) {
                            if (blocked) viewModel.block(peer, false) else confirm = Confirm.Block
                        }
                    }
                    if (!whatsApp) {
                        InfoRow(Icons.Default.Warning, stringResource(Res.string.ci_report), danger = true) { confirm = Confirm.Report }
                    }
                    if (!details.isDirect || !whatsApp) {
                        val leave = when {
                            !details.isSpace -> Res.string.ci_leave
                            whatsApp -> Res.string.space_leave_community
                            else -> Res.string.space_leave
                        }
                        InfoRow(Icons.Default.Star, stringResource(leave), danger = true) {
                            // A Matrix space can be left with the rooms in it.
                            if (details.isSpace && !whatsApp) leavingSpace = true else confirm = Confirm.Leave
                        }
                    }
                }
            }
        }
    }

    // Dialogs.
    if (leavingSpace && details != null) {
        LeaveSpaceDialog(chat, details.name, onDismiss = { leavingSpace = false }) {
            leavingSpace = false
            nav.left()
        }
    }
    if (editing && details != null) {
        EditDialog(details, onDismiss = { editing = false }) { name, topic ->
            editing = false
            if (name != details.name && details.can.rename) viewModel.change(ChatChange.Name(name))
            if (topic != details.topic.orEmpty() && details.can.changeTopic) viewModel.change(ChatChange.Topic(topic))
        }
    }
    when (choosing) {
        // WhatsApp: muted for a while, as its own app offers.
        Choice.Notifications -> if (chat.network == NetworkKind.WHATS_APP) details?.let { d ->
            val hour = 3_600_000L
            val lengths = listOf(8 * hour, 7 * 24 * hour)
            ChoiceDialog(
                title = stringResource(Res.string.ci_notifications),
                options = listOf(
                    notificationLabel(NotificationLevel.ALL),
                    stringResource(Res.string.ci_mute_8h),
                    stringResource(Res.string.ci_mute_week),
                    stringResource(Res.string.ci_mute_always),
                ),
                selected = when {
                    d.notifications == NotificationLevel.ALL -> 0
                    d.mutedUntilMs == null -> 3
                    else -> -1
                },
                onDismiss = { choosing = null },
            ) { i ->
                choosing = null
                when (i) {
                    0 -> viewModel.change(ChatChange.Notifications(NotificationLevel.ALL))
                    3 -> viewModel.change(ChatChange.MuteUntil(null))
                    else -> viewModel.change(ChatChange.MuteUntil(epochMillis() + lengths[i - 1]))
                }
            }
        } else details?.let { d ->
            val levels = buildList {
                add(NotificationLevel.ALL)
                if (chat.network == NetworkKind.MATRIX) add(NotificationLevel.MENTIONS_AND_KEYWORDS)
                add(NotificationLevel.MUTE)
            }
            ChoiceDialog(
                title = stringResource(Res.string.ci_notifications),
                options = levels.map { notificationLabel(it) },
                selected = levels.indexOf(d.notifications),
                onDismiss = { choosing = null },
            ) { i ->
                choosing = null
                viewModel.change(ChatChange.Notifications(levels[i]))
            }
        }
        Choice.Disappearing -> details?.let { d ->
            val values = listOf(0u, 86_400u, 604_800u, 7_776_000u)
            ChoiceDialog(
                title = stringResource(Res.string.ci_disappearing),
                options = listOf(
                    stringResource(Res.string.ci_disappearing_off),
                    stringResource(Res.string.ci_disappearing_24h),
                    stringResource(Res.string.ci_disappearing_7d),
                    stringResource(Res.string.ci_disappearing_90d),
                ),
                selected = values.indexOf(d.disappearingSeconds ?: 0u),
                onDismiss = { choosing = null },
            ) { i ->
                choosing = null
                viewModel.change(ChatChange.Disappearing(values[i]))
            }
        }
        null -> Unit
    }
    confirm?.let { what ->
        var reason by remember { mutableStateOf("") }
        val clearedText = stringResource(Res.string.ci_cleared)
        SheetDialog(
            onDismissRequest = { confirm = null },
            title = { Text(stringResource(what.title)) },
            text = {
                Column {
                    Text(stringResource(what.text))
                    if (what == Confirm.Report) {
                        OutlinedTextField(
                            value = reason,
                            onValueChange = { reason = it },
                            label = { Text(stringResource(Res.string.ci_report_reason)) },
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    when (what) {
                        Confirm.Leave -> viewModel.leave()
                        Confirm.Clear -> viewModel.clearChat(false, clearedText)
                        Confirm.DeleteChat -> viewModel.clearChat(true, clearedText)
                        Confirm.Block -> details?.peerId?.let { viewModel.block(it, true) }
                        Confirm.Report -> viewModel.report(reason, reportedText)
                        Confirm.Encrypt -> viewModel.change(ChatChange.EnableEncryption)
                        Confirm.ResetLink -> scope.launch { viewModel.inviteLink(true) }
                    }
                }) { Text(stringResource(what.action), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(stringResource(Res.string.action_cancel)) } },
        )
    }
}

private enum class Choice { Notifications, Disappearing }

private enum class Confirm(val title: StringResource, val text: StringResource, val action: StringResource) {
    Leave(Res.string.ci_leave_title, Res.string.ci_leave_text, Res.string.ci_leave),
    Block(Res.string.ci_block_title, Res.string.ci_block_text, Res.string.ci_block),
    Report(Res.string.ci_report_title, Res.string.ci_report_text, Res.string.ci_report),
    Encrypt(Res.string.ci_encrypt_title, Res.string.ci_encrypt_text, Res.string.ci_encrypt),
    ResetLink(Res.string.ci_reset_link, Res.string.ci_reset_link_text, Res.string.ci_reset_link),
    Clear(Res.string.ci_clear_title, Res.string.ci_clear_text, Res.string.ci_clear),
    DeleteChat(Res.string.ci_delete_title, Res.string.ci_delete_text, Res.string.ci_delete),
}

@Composable
private fun Header(
    details: ChatDetails,
    onChangeAvatar: (() -> Unit)?,
    onEditTopic: (() -> Unit)? = null,
    onRemoveAvatar: (() -> Unit)? = null,
) {
    val desktop = LocalApp.current.platform.mouseAndKeyboard
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth().padding(16.dp)) {
        Box(Modifier.clip(RoundedCornerShape(50)).let { if (!desktop && onChangeAvatar != null) it.clickable(onClick = onChangeAvatar) else it }) {
            InitialsAvatar(
                details.name,
                details.chat.id,
                size = 104.dp,
                network = details.chat.network,
                avatarUrl = details.avatarUrl,
                accountId = details.chat.accountId,
                onClick = onChangeAvatar,
            )
        }
        if ((desktop && onChangeAvatar != null) || onRemoveAvatar != null) {
            Row(horizontalArrangement = Arrangement.Center) {
                if (desktop && onChangeAvatar != null) {
                    TextButton(onClick = onChangeAvatar) { Text(stringResource(Res.string.profile_change_photo)) }
                }
                onRemoveAvatar?.let { remove ->
                    TextButton(onClick = remove) {
                        Text(stringResource(if (details.isDirect) Res.string.ci_avatar_theirs else Res.string.profile_remove_photo))
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(details.name, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
        val subtitle = when {
            details.isDirect -> details.peerId
            else -> pluralStringResource(Res.plurals.ci_members, details.memberCount.toInt(), details.memberCount.toInt())
        }
        if (subtitle != null) {
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        details.canonicalAlias?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
        }
        details.peerUsername?.let {
            Text("@$it", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
        }
        details.topic?.let { topic ->
            var expanded by remember { mutableStateOf(false) }
            // Its links open, and can be held; a tap elsewhere shows all of it.
            Box(Modifier.padding(top = 8.dp).clickable { expanded = !expanded }) {
                MessageText(
                    topic,
                    html = null,
                    style = MaterialTheme.typography.bodyMedium.copy(textAlign = TextAlign.Center),
                    maxLines = if (expanded) Int.MAX_VALUE else 3,
                )
            }
        }
        if (details.topic == null && onEditTopic != null) {
            TextButton(onClick = onEditTopic, modifier = Modifier.padding(top = 4.dp)) {
                Text(stringResource(if (details.chat.network == NetworkKind.WHATS_APP) Res.string.ci_add_description else Res.string.ci_add_topic))
            }
        }
    }
}

@Composable
private fun QuickActions(details: ChatDetails, onMute: () -> Unit, onInvite: () -> Unit, onShare: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally), modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        val muted = details.notifications == NotificationLevel.MUTE
        if (!details.isSpace) QuickAction(Icons.Default.Notifications, stringResource(if (muted) Res.string.ci_unmute else Res.string.ci_mute), onMute)
        if (!details.isDirect && details.can.invite) QuickAction(Icons.Default.Add, stringResource(Res.string.ci_add), onInvite)
        if (!details.isDirect) QuickAction(Icons.Default.Share, stringResource(Res.string.ci_share), onShare)
    }
}

@Composable
private fun QuickAction(icon: ImageVector, label: String, onClick: () -> Unit) {
    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, onClick = onClick) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
            Text(label, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 4.dp))
        }
    }
}

/** A WhatsApp group's (or community's) permissions: who may edit it, send, add people; approval. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun WhatsAppPermissionsScreen(chat: ChatRef, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val viewModel = chatInfoViewModel(chat)
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { androidx.compose.material3.SnackbarHostState() }
    LaunchedEffect(viewModel) { viewModel.messages.collect { snackbar.showSnackbar(it) } }
    androidx.compose.material3.Scaffold(
        modifier = modifier,
        topBar = {
            androidx.compose.material3.TopAppBar(
                navigationIcon = {
                    androidx.compose.material3.IconButton(onClick = onBack) {
                        Icon(androidx.compose.material.icons.Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.action_back))
                    }
                },
                title = { Text(stringResource(Res.string.ci_group_permissions)) },
            )
        },
        snackbarHost = { androidx.compose.material3.SnackbarHost(snackbar) },
    ) { padding ->
        val details = state.details
        if (details == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { androidx.compose.material3.CircularProgressIndicator() }
            return@Scaffold
        }
        Column(Modifier.padding(padding).verticalScroll(androidx.compose.foundation.rememberScrollState())) {
            WhatsAppSettings(details, enabled = details.can.changeGroupSettings && !state.busy, viewModel)
        }
    }
}

@Composable
private fun WhatsAppSettings(details: ChatDetails, enabled: Boolean, viewModel: ChatInfoViewModel) {
    Card(null) {
        SwitchRow(stringResource(Res.string.ci_only_admins_edit), stringResource(Res.string.ci_only_admins_edit_hint), details.onlyAdminsEditInfo == true, enabled) {
            viewModel.change(ChatChange.OnlyAdminsEditInfo(it))
        }
        if (!details.isSpace) {
            SwitchRow(stringResource(Res.string.ci_only_admins_send), stringResource(Res.string.ci_only_admins_send_hint), details.onlyAdminsSend == true, enabled) {
                viewModel.change(ChatChange.OnlyAdminsSend(it))
            }
        }
        SwitchRow(stringResource(Res.string.ci_only_admins_add), stringResource(Res.string.ci_only_admins_add_hint), details.onlyAdminsAdd == true, enabled) {
            viewModel.change(ChatChange.OnlyAdminsAdd(it))
        }
        SwitchRow(stringResource(Res.string.ci_approval), stringResource(Res.string.ci_approval_hint), details.approvalRequired == true, enabled) {
            viewModel.change(ChatChange.ApprovalRequired(it))
        }
        details.onlyAdminsShareLink?.let { on ->
            SwitchRow(stringResource(Res.string.ci_only_admins_link), stringResource(Res.string.ci_only_admins_link_hint), on, enabled) {
                viewModel.change(ChatChange.OnlyAdminsShareLink(it))
            }
        }
        if (!details.isSpace) {
            details.historyForNewMembers?.let { on ->
                SwitchRow(stringResource(Res.string.ci_history_new), stringResource(Res.string.ci_history_new_hint), on, enabled) {
                    viewModel.change(ChatChange.HistoryForNewMembers(it))
                }
            }
            details.restrictForwarded?.let { on ->
                SwitchRow(stringResource(Res.string.ci_restrict_forwarded), stringResource(Res.string.ci_restrict_forwarded_hint), on, enabled) {
                    viewModel.change(ChatChange.RestrictForwarded(it))
                }
            }
            details.adminReports?.let { on ->
                SwitchRow(stringResource(Res.string.ci_admin_reports), stringResource(Res.string.ci_admin_reports_hint), on, enabled) {
                    viewModel.change(ChatChange.AdminReports(it))
                }
            }
        }
        if (!enabled) {
            Text(
                stringResource(Res.string.ci_admins_only),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun disappearingLabel(seconds: UInt): String = stringResource(
    when {
        seconds == 0u -> Res.string.ci_disappearing_off
        seconds <= 86_400u -> Res.string.ci_disappearing_24h
        seconds <= 604_800u -> Res.string.ci_disappearing_7d
        else -> Res.string.ci_disappearing_90d
    },
)

@Composable
fun notificationLabel(level: NotificationLevel): String = stringResource(
    when (level) {
        NotificationLevel.ALL -> Res.string.ci_notify_all
        NotificationLevel.MENTIONS_AND_KEYWORDS -> Res.string.ci_notify_mentions
        NotificationLevel.MUTE -> Res.string.ci_notify_mute
    },
)

// --- Building blocks, shared by the chat info screens ------------------------------------------

@Composable
fun Card(title: String?, content: @Composable () -> Unit) {
    Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
        if (title != null) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 12.dp, bottom = 6.dp, top = 8.dp),
            )
        }
        Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
            Column { content() }
        }
    }
}

@Composable
fun InfoRow(
    icon: ImageVector? = null,
    title: String,
    subtitle: String? = null,
    danger: Boolean = false,
    enabled: Boolean = true,
    painterIcon: DrawableResource? = null,
    onClick: (() -> Unit)? = null,
) {
    val color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    ListItem(
        supportingContent = subtitle?.let { { Text(it) } },
        leadingContent = when {
            icon != null -> { { Icon(icon, null, tint = if (danger) color else MaterialTheme.colorScheme.onSurfaceVariant) } }
            painterIcon != null -> { { Icon(painterResource(painterIcon), null, tint = MaterialTheme.colorScheme.onSurfaceVariant) } }
            else -> null
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = if (onClick != null && enabled) Modifier.clickable(onClick = onClick) else Modifier,
    ) {
        Text(title, color = if (enabled) color else color.copy(alpha = 0.5f))
    }
}

@Composable
fun SwitchRow(title: String, subtitle: String?, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    ListItem(
        supportingContent = subtitle?.let { { Text(it) } },
        trailingContent = { Switch(checked = checked, onCheckedChange = onChange, enabled = enabled) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(enabled = enabled) { onChange(!checked) },
    ) {
        Text(title)
    }
}

@Composable
fun ChoiceDialog(title: String, options: List<String>, selected: Int, onDismiss: () -> Unit, onPick: (Int) -> Unit) {
    SheetDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                options.forEachIndexed { i, label ->
                    androidx.compose.foundation.layout.Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { onPick(i) }.padding(vertical = 4.dp),
                    ) {
                        RadioButton(selected = i == selected, onClick = { onPick(i) })
                        Text(label, modifier = Modifier.padding(start = 8.dp))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.action_cancel)) } },
    )
}

@Composable
private fun EditDialog(details: ChatDetails, onDismiss: () -> Unit, onSave: (String, String) -> Unit) {
    var name by remember { mutableStateOf(details.name) }
    var topic by remember { mutableStateOf(details.topic.orEmpty()) }
    SheetDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.ci_edit)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(Res.string.ci_name)) },
                    singleLine = true,
                    enabled = details.can.rename,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = topic,
                    onValueChange = { topic = it },
                    label = { Text(stringResource(if (details.chat.network == NetworkKind.WHATS_APP) Res.string.ci_description else Res.string.ci_topic)) },
                    enabled = details.can.changeTopic,
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onSave(name.trim(), topic.trim()) }, enabled = name.isNotBlank()) { Text(stringResource(Res.string.ci_save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.action_cancel)) } },
    )
}
