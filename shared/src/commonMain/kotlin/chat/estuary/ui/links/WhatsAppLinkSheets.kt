package chat.estuary.ui.links

import chat.estuary.ui.timeline.MessageText
import chat.estuary.app.LocalApp
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import chat.estuary.resources.*
import chat.estuary.ui.common.AppPopup
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.estuary.core.Account
import chat.estuary.core.NetworkKind
import chat.estuary.core.WhatsAppInvite
import chat.estuary.core.userMessage
import chat.estuary.links.DeepLinks
import chat.estuary.links.LinkPrompt
import chat.estuary.prefs.WhatsAppCallOption
import chat.estuary.prefs.whatsAppCallsInEstuary
import chat.estuary.ui.common.SheetDialog
import androidx.compose.material3.Icon
import org.jetbrains.compose.resources.painterResource
import chat.estuary.notifications.ChatTarget
import chat.estuary.ui.common.AccountAvatar
import chat.estuary.ui.common.InitialsAvatar
import chat.estuary.ui.common.accountName
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** The questions WhatsApp links ask ([DeepLinks.prompt]): which account, and whether to join a group. */
@Composable
fun LinkPrompts() {
    val prompt by DeepLinks.prompt.collectAsStateWithLifecycle()
    when (val current = prompt) {
        is LinkPrompt.PickAccount -> AccountSheet(current)
        is LinkPrompt.Invite -> InviteSheet(current)
        is LinkPrompt.StickerPack -> chat.estuary.ui.timeline.AddStickerPackSheet(
            current.accountId,
            current.link,
            onDismiss = { DeepLinks.dismissPrompt(current) },
        )
        is LinkPrompt.Channel -> {
            val app = LocalApp.current
            chat.estuary.ui.channels.ChannelLinkSheet(
                current.accountId,
                current.link,
                onDismiss = { DeepLinks.dismissPrompt(current) },
                onOpenChat = { chat, name -> app.requestOpenChat(ChatTarget(chat, name, isDirect = false)) },
            )
        }
        is LinkPrompt.CallLink -> CallLinkSheet(current)
        null -> Unit
    }
}

/**
 * A WhatsApp call link: joined in Estuary when WhatsApp calls are made here, else opened in
 * WhatsApp.
 */
@Composable
private fun CallLinkSheet(prompt: LinkPrompt.CallLink) {
    val app = LocalApp.current
    val prefs by app.prefs.prefs.collectAsStateWithLifecycle()
    val here = prefs.whatsAppCallsInEstuary &&
        app.calls.whatsAppOptions.any { it == WhatsAppCallOption.Voice || it == WhatsAppCallOption.Video }
    val name = stringResource(Res.string.call_link_name)
    SheetDialog(
        onDismissRequest = { DeepLinks.dismissPrompt(prompt) },
        icon = { Icon(painterResource(if (prompt.video) Res.drawable.ic_videocam else Res.drawable.ic_call), null) },
        title = { Text(stringResource(Res.string.call_link_join_title)) },
        text = {
            Text(
                stringResource(
                    when {
                        !here -> Res.string.call_link_calls_off
                        prompt.video -> Res.string.call_link_join_video
                        else -> Res.string.call_link_join_voice
                    },
                ),
            )
        },
        confirmButton = {
            TextButton(onClick = {
                DeepLinks.dismissPrompt(prompt)
                if (here) {
                    app.calls.joinWhatsAppLink(prompt.accountId, prompt.link, name, video = false)
                } else {
                    app.platform.openInBrowser(prompt.raw)
                }
            }) { Text(stringResource(if (here) Res.string.call_join else Res.string.call_link_open)) }
        },
        dismissButton = {
            TextButton(onClick = { DeepLinks.dismissPrompt(prompt) }) { Text(stringResource(Res.string.action_cancel)) }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AccountSheet(prompt: LinkPrompt.PickAccount) {
    val app = LocalApp.current
    AppPopup(onDismissRequest = { DeepLinks.dismissPrompt(prompt) }, scrollable = true) {
        Column(Modifier.padding(bottom = 16.dp).navigationBarsPadding()) {
            Text(
                stringResource(
                    if (prompt.network == NetworkKind.MATRIX) Res.string.link_pick_matrix_account else Res.string.wa_link_pick_account,
                ),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            Text(
                prompt.raw,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 24.dp).padding(bottom = 8.dp),
            )
            prompt.accounts.forEach { account ->
                AccountRow(account) {
                    DeepLinks.dismissPrompt(prompt)
                    app.appScope.launch {
                        val whatsApp = prompt.whatsApp
                        if (whatsApp != null) {
                            DeepLinks.openWhatsApp(app, whatsApp, prompt.raw, account.id)
                        } else {
                            DeepLinks.openMatrix(app, prompt.raw, account.id)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AccountRow(account: Account, onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 12.dp),
    ) {
        val name = accountName(account)
        AccountAvatar(account, size = 40.dp)
        Spacer(Modifier.width(16.dp))
        Column {
            Text(name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (name != account.userId) {
                Text(account.userId, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** What a group invite's sheet shows while it loads, once loaded, or when the link fails. */
private sealed interface InviteState {
    data object Loading : InviteState
    data class Loaded(val invite: WhatsAppInvite) : InviteState
    data class Failed(val message: String) : InviteState
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InviteSheet(prompt: LinkPrompt.Invite) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var state by remember(prompt) { mutableStateOf<InviteState>(InviteState.Loading) }
    var joining by remember(prompt) { mutableStateOf(false) }
    LaunchedEffect(prompt) {
        state = try {
            InviteState.Loaded(app.core.get().whatsappInvitePreview(prompt.accountId, prompt.link))
        } catch (e: Exception) {
            InviteState.Failed(e.userMessage())
        }
    }
    val dismiss = { DeepLinks.dismissPrompt(prompt) }
    AppPopup(onDismissRequest = dismiss) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 16.dp)
                .navigationBarsPadding(),
        ) {
            when (val current = state) {
                InviteState.Loading -> {
                    CircularProgressIndicator(Modifier.padding(32.dp))
                }
                is InviteState.Failed -> {
                    Text(stringResource(Res.string.wa_invite_title), style = MaterialTheme.typography.titleLarge)
                    Spacer(Modifier.height(8.dp))
                    Text(current.message, color = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.height(16.dp))
                    TextButton(onClick = {
                        dismiss()
                        app.platform.openInBrowser(prompt.link)
                    }) { Text(stringResource(Res.string.wa_link_open_browser)) }
                }
                is InviteState.Loaded -> {
                    val invite = current.invite
                    InitialsAvatar(name = invite.name, id = prompt.link, size = 72.dp, network = NetworkKind.WHATS_APP)
                    Spacer(Modifier.height(12.dp))
                    Text(invite.name, style = MaterialTheme.typography.headlineSmall)
                    val kind = stringResource(if (invite.isCommunity) Res.string.wa_invite_community else Res.string.wa_invite_group)
                    val members = invite.memberCount?.toInt()
                    Text(
                        if (members != null) {
                            pluralStringResource(Res.plurals.wa_invite_kind_members, members, kind, members)
                        } else {
                            kind
                        },
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    invite.description?.let {
                        Spacer(Modifier.height(12.dp))
                        MessageText(it, html = null, style = MaterialTheme.typography.bodyMedium, maxLines = 8)
                    }
                    if (invite.needsApproval && invite.joined == null) {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            stringResource(Res.string.wa_invite_approval),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(20.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
                        val joined = invite.joined
                        Button(
                            enabled = !joining,
                            onClick = {
                                if (joined != null) {
                                    dismiss()
                                    app.requestOpenChat(ChatTarget(joined, invite.name, isDirect = false))
                                } else {
                                    joining = true
                                    scope.launch {
                                        DeepLinks.joinInvite(app, prompt.accountId, prompt.link)
                                        dismiss()
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                stringResource(
                                    when {
                                        joined != null -> Res.string.wa_invite_open
                                        invite.needsApproval -> Res.string.wa_invite_ask
                                        else -> Res.string.wa_invite_join
                                    },
                                ),
                            )
                        }
                        TextButton(onClick = dismiss, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(Res.string.action_cancel))
                        }
                    }
                }
            }
        }
    }
}
