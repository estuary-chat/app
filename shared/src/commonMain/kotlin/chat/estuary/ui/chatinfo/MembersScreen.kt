package chat.estuary.ui.chatinfo

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import chat.estuary.resources.*
import chat.estuary.ui.common.MemberTag
import chat.estuary.ui.common.SheetDialog
import chat.estuary.ui.common.AppPopup
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardOptions
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.estuary.core.ChatDetails
import chat.estuary.core.ChatMember
import chat.estuary.core.ChatRef
import chat.estuary.core.ChatRole
import chat.estuary.core.MemberAction
import chat.estuary.core.MemberState
import chat.estuary.core.NetworkKind
import chat.estuary.ui.common.InitialsAvatar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** The parts of the list, in the order they show. */
private enum class MemberSection(val title: StringResource) {
    Requests(Res.string.ci_group_requests),
    Admins(Res.string.ci_group_admins),
    Members(Res.string.ci_group_members),
    Invited(Res.string.ci_group_invited),
    Banned(Res.string.ci_group_banned),
    ;

    companion object {
        fun of(member: ChatMember): MemberSection = when (member.state) {
            MemberState.REQUESTED -> Requests
            MemberState.JOINED -> if (member.role == ChatRole.MEMBER) Members else Admins
            MemberState.INVITED -> Invited
            MemberState.BANNED -> Banned
        }
    }
}

/** The [members] whose name or id has [query] in it (everyone if it's blank), by section. */
private fun memberSections(members: List<ChatMember>, query: String): Map<MemberSection, List<ChatMember>> =
    members
        .filter { query.isBlank() || it.name.contains(query, ignoreCase = true) || it.userId.contains(query, ignoreCase = true) }
        .groupBy { MemberSection.of(it) }

/** Everyone in the chat by role, with people asking to join; tap someone for what you may do. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MembersScreen(chat: ChatRef, onBack: () -> Unit, onInvite: () -> Unit, modifier: Modifier = Modifier) {
    val viewModel = chatInfoViewModel(chat)
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(viewModel) { viewModel.messages.collect { snackbar.showSnackbar(it) } }
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<ChatMember?>(null) }
    val details = state.details
    // A big room has thousands of members: searched off the main thread, once typing pauses.
    // Those already loaded are there from the first frame, so coming back keeps the place.
    val sections by produceState(remember { memberSections(state.members.orEmpty(), query) }, state.members, query) {
        if (query.isNotBlank()) delay(150)
        value = withContext(Dispatchers.Default) { memberSections(state.members.orEmpty(), query) }
    }
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.action_back)) } },
                title = { Text(stringResource(Res.string.ci_section_people)) },
                actions = {
                    if (details?.can?.invite == true) IconButton(onClick = onInvite) { Icon(Icons.Default.Add, stringResource(Res.string.ci_add_people)) }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        LazyColumn(Modifier.padding(padding)) {
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text(stringResource(Res.string.ci_search_members)) },
                    singleLine = true,
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            for (section in MemberSection.entries) {
                val list = sections[section] ?: continue
                item(key = "title-${section.name}") {
                    Text(
                        "${stringResource(section.title)} · ${list.size}",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 24.dp, top = 12.dp, bottom = 4.dp),
                    )
                }
                items(list, key = { "${section.name}-${it.userId}" }) { member ->
                    MemberRow(member, chat) { selected = member }
                }
            }
        }
    }
    val member = selected
    if (member != null && details != null) {
        val saved = stringResource(Res.string.ci_member_tag_saved)
        MemberSheet(
            member,
            details,
            chat,
            onDismiss = { selected = null },
            onSetLabel = { label ->
                selected = null
                viewModel.setOwnLabel(label, saved)
            },
        ) { action ->
            selected = null
            viewModel.member(member.userId, action)
        }
    }
}

@Composable
fun MemberRow(member: ChatMember, chat: ChatRef, onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        InitialsAvatar(member.name, member.userId, size = 44.dp, avatarUrl = member.avatarUrl, accountId = chat.accountId)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(member.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
            val id = shownId(member, chat.network)
            if (member.label != null || id != null) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 2.dp)) {
                    member.label?.let { MemberTag(it, member.userId, Modifier.padding(end = 6.dp)) }
                    id?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1) }
                }
            }
        }
        roleLabel(member.role, chat.network)?.let {
            Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                Text(it, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
            }
        }
    }
}

/** Sets or removes the user's tag in the group (WhatsApp keeps them to 30 characters). */
@Composable
private fun MemberTagDialog(current: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf(current) }
    SheetDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.ci_member_tag)) },
        text = {
            Column {
                Text(stringResource(Res.string.ci_member_tag_hint))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.take(MAX_MEMBER_TAG) },
                    singleLine = true,
                    supportingText = { Text("${text.length}/$MAX_MEMBER_TAG") },
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                )
            }
        },
        dismissButton = if (current.isNotEmpty()) {
            { TextButton(onClick = { onSave("") }) { Text(stringResource(Res.string.ci_member_tag_remove)) } }
        } else {
            null
        },
        confirmButton = {
            TextButton(enabled = text.isNotBlank() && text.trim() != current, onClick = { onSave(text.trim()) }) {
                Text(stringResource(Res.string.ci_member_tag_save))
            }
        },
    )
}

private const val MAX_MEMBER_TAG = 30

/**
 * The line under a member's name: their Matrix ID; on WhatsApp only a phone number, and only
 * when the name isn't already that number (WhatsApp IDs and the anonymous `@lid` ones mean
 * nothing to people).
 */
private fun shownId(member: ChatMember, network: NetworkKind): String? {
    if (network != NetworkKind.WHATS_APP) return member.userId
    // A member known by their anonymous id (`@lid`) has their number as their picture's id.
    val jid = listOfNotNull(member.userId, member.avatarUrl).firstOrNull { it.endsWith("@s.whatsapp.net") } ?: return null
    val number = jid.substringBefore('@').substringBefore(':')
    if (number.isEmpty() || !number.all { it.isDigit() }) return null
    val shown = "+$number"
    return shown.takeUnless { member.name.filter { it.isDigit() } == number }
}

@Composable
fun roleLabel(role: ChatRole, network: NetworkKind): String? = when (role) {
    ChatRole.OWNER -> stringResource(if (network == NetworkKind.WHATS_APP) Res.string.ci_role_owner_wa else Res.string.ci_role_owner)
    ChatRole.ADMIN -> stringResource(Res.string.ci_role_admin)
    ChatRole.MODERATOR -> stringResource(Res.string.ci_role_moderator)
    ChatRole.MEMBER -> null
}

/**
 * One member: their role as a choice (Admin, Moderator, Member or a custom power level; WhatsApp:
 * admin or member), shown to everyone but only changeable by those allowed, and what else the
 * user may do: remove (or cancel the invitation), ban, unban, answer a request to join.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MemberSheet(
    member: ChatMember,
    details: ChatDetails,
    chat: ChatRef,
    onDismiss: () -> Unit,
    onSetLabel: (String) -> Unit,
    onAction: (MemberAction) -> Unit,
) {
    val whatsApp = chat.network == NetworkKind.WHATS_APP
    // You can only act on people below you (Matrix power levels; WhatsApp: admins on members).
    val below = member.level < details.ownLevel
    val mayChangeRole = details.can.changeRoles && below
    var customLevel by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf<MemberAction?>(null) }
    var editingTag by remember { mutableStateOf(false) }
    if (editingTag) {
        MemberTagDialog(member.label.orEmpty(), onDismiss = { editingTag = false }) { label ->
            editingTag = false
            onSetLabel(label)
        }
    }
    AppPopup(onDismissRequest = onDismiss) {
        Column(Modifier.padding(bottom = 24.dp).verticalScroll(rememberScrollState())) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)) {
                InitialsAvatar(member.name, member.userId, size = 52.dp, avatarUrl = member.avatarUrl, accountId = chat.accountId)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(member.name, style = MaterialTheme.typography.titleMedium)
                    member.label?.let {
                        MemberTag(
                            it,
                            member.userId,
                            background = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.padding(vertical = 2.dp),
                        )
                    }
                    shownId(member, chat.network)?.let {
                        Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (!whatsApp) {
                        Text(stringResource(Res.string.ci_level, member.level), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            // WhatsApp member tags: the user's own, set here.
            if (whatsApp && member.isOwn && member.state == MemberState.JOINED) {
                InfoRow(
                    title = stringResource(Res.string.ci_member_tag),
                    subtitle = member.label ?: stringResource(Res.string.ci_member_tag_add),
                ) { editingTag = true }
            }
            when (member.state) {
                MemberState.REQUESTED -> if (details.can.kick || details.can.invite || details.can.changeGroupSettings) {
                    InfoRow(title = stringResource(Res.string.ci_approve)) { onAction(MemberAction.AnswerRequest(true)) }
                    InfoRow(title = stringResource(Res.string.ci_decline), danger = true) { onAction(MemberAction.AnswerRequest(false)) }
                }
                MemberState.BANNED -> if (details.can.ban && !whatsApp) {
                    InfoRow(title = stringResource(Res.string.ci_unban)) { onAction(MemberAction.Unban) }
                }
                else -> {
                    Text(
                        stringResource(Res.string.ci_role),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 24.dp, top = 12.dp, bottom = 4.dp),
                    )
                    if (whatsApp) {
                        val admin = member.role == ChatRole.ADMIN || member.role == ChatRole.OWNER
                        if (member.role == ChatRole.OWNER) {
                            RoleOption(stringResource(Res.string.ci_role_owner_wa), selected = true, enabled = false) {}
                        } else {
                            RoleOption(stringResource(Res.string.ci_role_admin), selected = admin, enabled = mayChangeRole && !admin) {
                                onAction(MemberAction.SetRole(ChatRole.ADMIN))
                            }
                        }
                        RoleOption(stringResource(Res.string.ci_role_member), selected = !admin, enabled = mayChangeRole && admin) {
                            onAction(MemberAction.SetRole(ChatRole.MEMBER))
                        }
                    } else {
                        val standard = listOf(
                            Triple(ChatRole.ADMIN, 100L, Res.string.ci_role_admin),
                            Triple(ChatRole.MODERATOR, 50L, Res.string.ci_role_moderator),
                            Triple(ChatRole.MEMBER, 0L, Res.string.ci_role_member),
                        )
                        for ((role, level, label) in standard) {
                            val current = member.level == level
                            RoleOption(
                                "${stringResource(label)} · $level",
                                selected = current,
                                enabled = mayChangeRole && !current && level <= details.ownLevel,
                            ) { onAction(MemberAction.SetRole(role)) }
                        }
                        val custom = standard.none { it.second == member.level }
                        RoleOption(
                            if (custom) "${stringResource(Res.string.ci_custom)} · ${member.level}" else stringResource(Res.string.ci_custom),
                            selected = custom,
                            enabled = mayChangeRole,
                        ) { customLevel = true }
                    }
                    if (!mayChangeRole) {
                        Text(
                            stringResource(if (!details.can.changeRoles) Res.string.ci_role_locked else Res.string.ci_role_locked_above),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                        )
                    }
                    if (details.can.kick && below) {
                        val invited = member.state == MemberState.INVITED
                        InfoRow(
                            title = stringResource(if (invited) Res.string.ci_cancel_invite else Res.string.ci_remove),
                            danger = true,
                        ) { if (invited) onAction(MemberAction.Kick(null)) else confirming = MemberAction.Kick(null) }
                    }
                    if (details.can.ban && below && !whatsApp) {
                        InfoRow(title = stringResource(Res.string.ci_ban), danger = true) { confirming = MemberAction.Ban(null) }
                    }
                }
            }
        }
    }
    if (customLevel) {
        var text by remember { mutableStateOf(member.level.toString()) }
        SheetDialog(
            onDismissRequest = { customLevel = false },
            title = { Text(stringResource(Res.string.ci_custom_level)) },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.filter { c -> c.isDigit() || c == '-' } },
                    label = { Text(stringResource(Res.string.ci_level_hint, details.ownLevel)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                )
            },
            confirmButton = {
                val level = text.toLongOrNull()
                TextButton(enabled = level != null && level <= details.ownLevel, onClick = {
                    customLevel = false
                    onAction(MemberAction.SetLevel(level!!))
                }) { Text(stringResource(Res.string.ci_save)) }
            },
            dismissButton = { TextButton(onClick = { customLevel = false }) { Text(stringResource(Res.string.action_cancel)) } },
        )
    }
    confirming?.let { action ->
        var reason by remember { mutableStateOf("") }
        val ban = action is MemberAction.Ban
        SheetDialog(
            onDismissRequest = { confirming = null },
            title = { Text(stringResource(if (ban) Res.string.ci_ban_title else Res.string.ci_remove_title, member.name)) },
            text = {
                if (!whatsApp) {
                    OutlinedTextField(
                        value = reason,
                        onValueChange = { reason = it },
                        label = { Text(stringResource(Res.string.ci_reason)) },
                        singleLine = true,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirming = null
                    val why = reason.trim().ifEmpty { null }
                    onAction(if (ban) MemberAction.Ban(why) else MemberAction.Kick(why))
                }) { Text(stringResource(if (ban) Res.string.ci_ban else Res.string.ci_remove), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirming = null }) { Text(stringResource(Res.string.action_cancel)) } },
        )
    }
}

@Composable
private fun RoleOption(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp),
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled || selected, modifier = Modifier.padding(12.dp))
        Text(
            label,
            style = MaterialTheme.typography.bodyLarge,
            color = if (enabled || selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
