package chat.estuary.ui.channels

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.estuary.ui.timeline.MessageText
import chat.estuary.app.LocalApp
import chat.estuary.core.ChannelDetails
import chat.estuary.core.ChatRef
import chat.estuary.core.NetworkKind
import chat.estuary.core.userMessage
import chat.estuary.platform.toast
import chat.estuary.resources.Res
import chat.estuary.resources.action_back
import chat.estuary.resources.action_cancel
import chat.estuary.resources.channel_follow
import chat.estuary.resources.channel_followers
import chat.estuary.resources.channel_mute
import chat.estuary.resources.channel_open
import chat.estuary.resources.channel_read_only
import chat.estuary.resources.channel_share_link
import chat.estuary.resources.channel_title
import chat.estuary.resources.channel_turn_on
import chat.estuary.resources.channel_turn_on_action
import chat.estuary.resources.channel_unfollow
import chat.estuary.resources.channel_unfollow_confirm
import chat.estuary.resources.channel_unmute
import chat.estuary.resources.channel_verified
import chat.estuary.ui.common.AppPopup
import chat.estuary.ui.common.InitialsAvatar
import chat.estuary.ui.common.SheetDialog
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/** Whether this chat is a WhatsApp channel (its posts are read-only). */
fun ChatRef.isWhatsAppChannel(): Boolean =
    network == NetworkKind.WHATS_APP && id.endsWith("@newsletter")

/** A count as WhatsApp shows it: 950, 1.2K, 3.4M. */
fun compactCount(count: ULong): String {
    val n = count.toDouble()
    fun short(value: Double, unit: String): String {
        val rounded = kotlin.math.round(value * 10) / 10
        val text = if (rounded >= 100 || rounded % 1.0 == 0.0) rounded.toLong().toString() else rounded.toString()
        return text + unit
    }
    return when {
        n >= 1e9 -> short(n / 1e9, "B")
        n >= 1e6 -> short(n / 1e6, "M")
        n >= 1e3 -> short(n / 1e3, "K")
        else -> count.toString()
    }
}

/** In place of the composer in a channel: only its admins post; it can be muted here. */
@Composable
fun ChannelBar(chat: ChatRef, muted: Boolean) {
    val app = LocalApp.current
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.navigationBarsPadding().padding(start = 20.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        ) {
            Text(
                stringResource(Res.string.channel_read_only),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = {
                app.appScope.launch {
                    runCatching { app.core.get().setMuted(chat, !muted) }
                        .onFailure { app.platform.toast(it.userMessage(), long = true) }
                }
            }) {
                Text(stringResource(if (muted) Res.string.channel_unmute else Res.string.channel_mute))
            }
        }
    }
}

/** A channel's name, picture, followers and verification. */
@Composable
private fun ChannelHeader(channel: ChannelDetails) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
        InitialsAvatar(channel.name, channel.id, size = 96.dp, avatarUrl = channel.avatarUrl, accountId = channel.accountId)
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 12.dp)) {
            Text(channel.name, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
            if (channel.verified) {
                Icon(
                    Icons.Default.CheckCircle,
                    stringResource(Res.string.channel_verified),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 6.dp).size(20.dp),
                )
            }
        }
        Text(
            stringResource(Res.string.channel_followers, compactCount(channel.followers)),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

/**
 * Where a WhatsApp channel link (`https://whatsapp.com/channel/…`) leads: the channel, and
 * Follow (or Open, if followed already). [onOpenChat] opens its chat.
 */
@Composable
fun ChannelLinkSheet(
    accountId: String,
    link: String,
    onDismiss: () -> Unit,
    onOpenChat: (ChatRef, String) -> Unit,
) {
    val app = LocalApp.current
    val prefs by app.prefs.prefs.collectAsStateWithLifecycle()
    var channel by remember { mutableStateOf<ChannelDetails?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var following by remember { mutableStateOf(false) }
    LaunchedEffect(accountId, link) {
        runCatching { app.core.get().whatsappChannelPreview(accountId, link) }
            .onSuccess { channel = it }
            .onFailure { error = it.userMessage() }
    }
    AppPopup(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 24.dp)) {
            Text(stringResource(Res.string.channel_title), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            val shown = channel
            when {
                error != null -> Text(error.orEmpty(), modifier = Modifier.padding(vertical = 16.dp))
                shown == null -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                else -> {
                    Box(Modifier.padding(vertical = 16.dp)) { ChannelHeader(shown) }
                    shown.description?.takeIf { it.isNotBlank() }?.let { description ->
                        MessageText(
                            description,
                            html = null,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 6,
                            modifier = Modifier.padding(bottom = 16.dp),
                        )
                    }
                    if (!prefs.whatsAppChannels) {
                        Text(stringResource(Res.string.channel_turn_on), style = MaterialTheme.typography.bodyMedium)
                        FilledTonalButton(
                            onClick = { app.prefs.update { it.copy(whatsAppChannels = true) } },
                            modifier = Modifier.align(Alignment.End).padding(top = 8.dp),
                        ) { Text(stringResource(Res.string.channel_turn_on_action)) }
                    } else if (shown.following) {
                        Button(
                            onClick = {
                                onDismiss()
                                onOpenChat(ChatRef(accountId, NetworkKind.WHATS_APP, shown.id), shown.name)
                            },
                            modifier = Modifier.align(Alignment.End),
                        ) { Text(stringResource(Res.string.channel_open)) }
                    } else {
                        Button(
                            enabled = !following,
                            onClick = {
                                following = true
                                app.appScope.launch {
                                    runCatching { app.core.get().whatsappFollowChannel(accountId, shown.id) }
                                        .onSuccess { chat ->
                                            onDismiss()
                                            onOpenChat(chat, shown.name)
                                        }
                                        .onFailure {
                                            following = false
                                            app.platform.toast(it.userMessage(), long = true)
                                        }
                                }
                            },
                            modifier = Modifier.align(Alignment.End),
                        ) {
                            if (following) {
                                CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                            } else {
                                Text(stringResource(Res.string.channel_follow))
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * A followed channel's info (in place of a chat's): its picture, name, followers and description,
 * muting, its link, and unfollowing ([onLeft] once it's gone).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChannelInfoScreen(chat: ChatRef, onBack: () -> Unit, onLeft: () -> Unit, modifier: Modifier = Modifier) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var channel by remember { mutableStateOf<ChannelDetails?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var muted by remember { mutableStateOf<Boolean?>(null) }
    var confirmUnfollow by remember { mutableStateOf(false) }
    LaunchedEffect(chat) {
        runCatching { app.core.get().whatsappChannelDetails(chat) }
            .onSuccess { channel = it }
            .onFailure { error = it.userMessage() }
        muted = runCatching { app.core.get().isMuted(chat) }.getOrNull()
    }
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.action_back)) }
                },
            )
        },
    ) { padding ->
        val shown = channel
        Column(
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 8.dp),
        ) {
            when {
                error != null && shown == null -> Text(error.orEmpty())
                shown == null -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                else -> {
                    ChannelHeader(shown)
                    shown.description?.takeIf { it.isNotBlank() }?.let { description ->
                        SelectionContainer { MessageText(description, html = null, style = MaterialTheme.typography.bodyLarge) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), modifier = Modifier.fillMaxWidth()) {
                        muted?.let { isMuted ->
                            OutlinedButton(onClick = {
                                scope.launch {
                                    runCatching { app.core.get().setMuted(chat, !isMuted) }
                                        .onSuccess { muted = !isMuted }
                                        .onFailure { app.platform.toast(it.userMessage(), long = true) }
                                }
                            }) { Text(stringResource(if (isMuted) Res.string.channel_unmute else Res.string.channel_mute)) }
                        }
                        shown.link?.let { link ->
                            OutlinedButton(onClick = { app.platform.shareText(link) }) {
                                Icon(Icons.Default.Share, null, Modifier.size(18.dp).padding(end = 4.dp))
                                Text(stringResource(Res.string.channel_share_link))
                            }
                        }
                    }
                    TextButton(
                        onClick = { confirmUnfollow = true },
                        modifier = Modifier.align(Alignment.CenterHorizontally),
                    ) { Text(stringResource(Res.string.channel_unfollow), color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }
    val shown = channel
    if (confirmUnfollow && shown != null) {
        SheetDialog(
            onDismissRequest = { confirmUnfollow = false },
            title = { Text(stringResource(Res.string.channel_unfollow)) },
            text = { Text(stringResource(Res.string.channel_unfollow_confirm, shown.name)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmUnfollow = false
                    app.appScope.launch {
                        runCatching { app.core.get().whatsappUnfollowChannel(chat) }
                            .onSuccess { onLeft() }
                            .onFailure { app.platform.toast(it.userMessage(), long = true) }
                    }
                }) { Text(stringResource(Res.string.channel_unfollow), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmUnfollow = false }) { Text(stringResource(Res.string.action_cancel)) }
            },
        )
    }
}
