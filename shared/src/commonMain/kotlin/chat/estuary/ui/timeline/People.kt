package chat.estuary.ui.timeline

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import chat.estuary.platform.toast
import chat.estuary.app.LocalApp
import chat.estuary.resources.*
import chat.estuary.ui.common.SheetDialog
import chat.estuary.ui.common.AppPopup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import chat.estuary.core.ChatRef
import chat.estuary.core.ChatSummary
import chat.estuary.core.CoreException
import chat.estuary.core.NetworkKind
import chat.estuary.core.UserInfo
import chat.estuary.core.UserTrust
import chat.estuary.core.userMessage
import chat.estuary.notifications.ChatTarget
import chat.estuary.ui.chatinfo.roleLabel
import chat.estuary.ui.common.InitialsAvatar
import chat.estuary.ui.matrix.TrustBadge
import chat.estuary.ui.matrix.needsAction
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/**
 * A chat member's profile: picture, name, ID or number, About / status and their role here, with
 * Message (their direct chat), Mention, Copy ID and Block. Matrix: also whether they are
 * verified, and [onVerify] (when given) to verify them.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UserProfileSheet(
    chat: ChatRef,
    userId: String,
    name: String?,
    avatarUrl: String?,
    onDismiss: () -> Unit,
    onMention: (() -> Unit)? = null,
    onVerify: (() -> Unit)? = null,
) {
    val platform = LocalApp.current.platform
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var info by remember { mutableStateOf<UserInfo?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var confirmBlock by remember { mutableStateOf(false) }
    // WhatsApp: naming them in the contacts, and the chat's security code.
    var savingContact by remember { mutableStateOf(false) }
    var securityCode by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(userId, reload) {
        info = try {
            app.core.get().userInfo(chat, userId)
        } catch (_: CoreException) {
            null
        }
    }
    val shownName = info?.name ?: name ?: userId
    val whatsApp = chat.network == NetworkKind.WHATS_APP
    var trust by remember { mutableStateOf<UserTrust?>(null) }
    LaunchedEffect(userId) {
        if (whatsApp) return@LaunchedEffect
        trust = try {
            app.core.get().matrixUserTrust(chat.accountId, userId)
        } catch (_: CoreException) {
            null
        }
    }
    // Groups (WhatsApp) or rooms (Matrix) both are in.
    var common by remember { mutableStateOf<List<ChatSummary>>(emptyList()) }
    LaunchedEffect(userId) {
        common = try {
            app.core.get().commonChats(chat.accountId, userId)
        } catch (_: CoreException) {
            emptyList()
        }
    }
    val toast = { text: String -> platform.toast(text) }
    AppPopup(onDismissRequest = onDismiss) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 32.dp),
        ) {
            InitialsAvatar(shownName, userId, size = 96.dp, avatarUrl = info?.avatarUrl ?: avatarUrl, accountId = chat.accountId)
            Text(shownName, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
            val address = if (whatsApp) info?.phone else userId
            address?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            info?.username?.let {
                Text("@$it", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            }
            trust?.takeIf { it != UserTrust.YOURSELF }?.let { TrustBadge(it) }
            info?.role?.let { role -> roleLabel(role, chat.network) }?.let { label ->
                val level = info?.level?.takeIf { !whatsApp }
                Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                    Text(
                        if (level != null) "$label · $level" else label,
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
            }
            info?.about?.let {
                MessageText(
                    it,
                    html = null,
                    style = MaterialTheme.typography.bodyMedium.copy(textAlign = TextAlign.Center),
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            // A WhatsApp business: what its profile says.
            info?.business?.let { business ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            business.category ?: stringResource(Res.string.profile_business),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        listOfNotNull(business.description, business.address, business.website, business.email).forEach {
                            Text(it, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 12.dp),
            ) {
                FilledTonalButton(onClick = {
                    scope.launch {
                        try {
                            val direct = app.core.get().openDirectChat(chat.accountId, userId)
                            onDismiss()
                            app.requestOpenChat(ChatTarget(direct.chat, direct.name, direct.isDirect))
                        } catch (e: CoreException) {
                            toast(e.userMessage())
                        }
                    }
                }) { Text(stringResource(Res.string.contact_message)) }
                if (onMention != null) {
                    OutlinedButton(onClick = {
                        onMention()
                        onDismiss()
                    }) { Text(stringResource(Res.string.profile_mention)) }
                }
                if (onVerify != null && trust?.needsAction == true) {
                    OutlinedButton(onClick = {
                        onDismiss()
                        onVerify()
                    }) { Text(stringResource(Res.string.matrix_verify)) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = {
                    val id = address ?: userId
                    platform.copyText(id, "id")
                    platform.toast(Res.string.profile_copied)
                }) { Text(stringResource(if (whatsApp) Res.string.profile_copy_number else Res.string.profile_copy_id)) }
                // Not for the user's own profile, and (saving) only with their number known.
                if (whatsApp && info != null && info?.phone != null && trust != UserTrust.YOURSELF) {
                    TextButton(onClick = { savingContact = true }) {
                        Text(stringResource(if (info?.isContact == true) Res.string.profile_rename_contact else Res.string.profile_save_contact))
                    }
                }
                val blocked = info?.isBlocked == true
                TextButton(onClick = {
                    if (blocked) {
                        scope.launch {
                            val _ = runCatching { app.core.get().block(chat.accountId, userId, false) }
                            reload++
                        }
                    } else {
                        confirmBlock = true
                    }
                }) {
                    Text(
                        stringResource(if (blocked) Res.string.ci_unblock else Res.string.ci_block),
                        color = if (blocked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    )
                }
            }
            if (whatsApp && info != null) {
                TextButton(onClick = {
                    scope.launch {
                        try {
                            securityCode = app.core.get().whatsappSecurityCode(chat.accountId, userId)
                        } catch (e: CoreException) {
                            toast(e.userMessage())
                        }
                    }
                }) { Text(stringResource(Res.string.profile_security_code)) }
            }
            if (common.isNotEmpty()) {
                Text(
                    stringResource(if (whatsApp) Res.string.profile_common_groups else Res.string.profile_common_rooms, common.size),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                )
                // A short list of its own that scrolls, so the popup stays a popup.
                androidx.compose.foundation.lazy.LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 232.dp),
                ) {
                    items(common, key = { it.chat.id }) { group ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    onDismiss()
                                    app.requestOpenChat(ChatTarget(group.chat, group.name, group.isDirect))
                                }
                                .padding(vertical = 6.dp),
                        ) {
                            InitialsAvatar(group.name, group.chat.id, size = 36.dp, avatarUrl = group.avatarUrl, accountId = chat.accountId)
                            Text(
                                group.name,
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                modifier = Modifier.padding(start = 12.dp),
                            )
                        }
                    }
                }
            }
        }
    }
    if (savingContact) {
        var contactName by remember { mutableStateOf(info?.name ?: name.orEmpty()) }
        SheetDialog(
            onDismissRequest = { savingContact = false },
            title = { Text(stringResource(if (info?.isContact == true) Res.string.profile_rename_contact else Res.string.profile_save_contact)) },
            text = {
                androidx.compose.material3.OutlinedTextField(
                    value = contactName,
                    onValueChange = { contactName = it },
                    label = { Text(stringResource(Res.string.profile_contact_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(enabled = contactName.isNotBlank(), onClick = {
                    savingContact = false
                    scope.launch {
                        try {
                            app.core.get().whatsappSaveContact(chat.accountId, userId, contactName.trim())
                            platform.toast(Res.string.profile_contact_saved)
                            reload++
                        } catch (e: CoreException) {
                            toast(e.userMessage())
                        }
                    }
                }) { Text(stringResource(Res.string.action_save)) }
            },
            dismissButton = { TextButton(onClick = { savingContact = false }) { Text(stringResource(Res.string.action_cancel)) } },
        )
    }
    securityCode?.let { code ->
        SheetDialog(
            onDismissRequest = { securityCode = null },
            title = { Text(stringResource(Res.string.security_code_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    // Twelve groups of five, four to a line, as WhatsApp shows them.
                    Text(
                        code.split(' ').chunked(4).joinToString("\n") { it.joinToString("   ") },
                        style = MaterialTheme.typography.titleMedium,
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(stringResource(Res.string.security_code_text, shownName), style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmButton = { TextButton(onClick = { securityCode = null }) { Text(stringResource(Res.string.action_done)) } },
        )
    }
    if (confirmBlock) {
        SheetDialog(
            onDismissRequest = { confirmBlock = false },
            title = { Text(stringResource(Res.string.profile_block_title, shownName)) },
            text = { Text(stringResource(Res.string.ci_block_text)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmBlock = false
                    scope.launch {
                        try {
                            app.core.get().block(chat.accountId, userId, true)
                            reload++
                        } catch (e: CoreException) {
                            toast(e.userMessage())
                        }
                    }
                }) { Text(stringResource(Res.string.ci_block), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmBlock = false }) { Text(stringResource(Res.string.action_cancel)) } },
        )
    }
}
