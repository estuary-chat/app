package chat.estuary.ui.chatinfo

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import org.jetbrains.compose.resources.StringResource
import chat.estuary.platform.toast
import chat.estuary.app.LocalApp
import chat.estuary.resources.*
import chat.estuary.ui.common.SheetDialog
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.material3.Switch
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.estuary.core.ChatChange
import chat.estuary.core.ChatDetails
import chat.estuary.core.ChatRef
import chat.estuary.core.HistoryVisibility
import chat.estuary.core.JoinRule
import chat.estuary.core.PowerLevels
import chat.estuary.core.ServerAcl
import chat.estuary.core.spacesFlow
import kotlinx.coroutines.flow.first
import org.jetbrains.compose.resources.stringResource

// ---------------------------------------------------------------------------------------------
// Chat permissions (power levels)
// ---------------------------------------------------------------------------------------------

private enum class Kind { Field, Message, State }

private data class Permission(val key: String, val label: StringResource, val kind: Kind)

/** The actions whose required level can be set, grouped like other Matrix clients do. */
private val PERMISSION_SECTIONS: List<Pair<StringResource, List<Permission>>> = listOf(
    Res.string.perm_section_users to listOf(Permission("users_default", Res.string.perm_users_default, Kind.Field)),
    Res.string.perm_section_messages to listOf(
        Permission("m.room.message", Res.string.perm_send_messages, Kind.Message),
        Permission("m.sticker", Res.string.perm_send_stickers, Kind.Message),
        Permission("m.reaction", Res.string.perm_send_reactions, Kind.Message),
        Permission("org.matrix.msc3381.poll.start", Res.string.perm_start_polls, Kind.Message),
        Permission("org.matrix.msc3381.poll.response", Res.string.perm_vote_polls, Kind.Message),
        Permission("org.matrix.msc3381.poll.end", Res.string.perm_end_polls, Kind.Message),
        Permission("notifications.room", Res.string.perm_ping_room, Kind.Field),
        Permission("m.room.pinned_events", Res.string.perm_pin, Kind.State),
        Permission("events_default", Res.string.perm_other_messages, Kind.Field),
    ),
    Res.string.perm_section_calls to listOf(Permission("org.matrix.msc3401.call.member", Res.string.perm_calls, Kind.State)),
    Res.string.perm_section_moderation to listOf(
        Permission("invite", Res.string.perm_invite, Kind.Field),
        Permission("kick", Res.string.perm_kick, Kind.Field),
        Permission("ban", Res.string.perm_ban, Kind.Field),
        Permission("redact", Res.string.perm_redact, Kind.Field),
        Permission("m.room.redaction", Res.string.perm_redact_own, Kind.Message),
    ),
    Res.string.perm_section_details to listOf(
        Permission("m.room.avatar", Res.string.perm_avatar, Kind.State),
        Permission("m.room.name", Res.string.perm_name, Kind.State),
        Permission("m.room.topic", Res.string.perm_topic, Kind.State),
    ),
    Res.string.perm_section_settings to listOf(
        Permission("im.vector.modular.widgets", Res.string.perm_widgets, Kind.State),
        Permission("im.ponies.room_emotes", Res.string.perm_emotes, Kind.State),
        Permission("m.room.history_visibility", Res.string.perm_history, Kind.State),
        Permission("m.room.encryption", Res.string.perm_encryption, Kind.State),
        Permission("m.room.power_levels", Res.string.perm_permissions, Kind.State),
        Permission("m.room.canonical_alias", Res.string.perm_aliases, Kind.State),
        Permission("m.room.join_rules", Res.string.perm_join_rules, Kind.State),
        Permission("m.room.server_acl", Res.string.perm_server_acl, Kind.State),
        Permission("m.room.tombstone", Res.string.perm_upgrade, Kind.State),
        Permission("state_default", Res.string.perm_other_settings, Kind.Field),
    ),
)

private fun PowerLevels.effective(p: Permission): Long = when (p.key) {
    "users_default" -> usersDefault
    "events_default" -> eventsDefault
    "state_default" -> stateDefault
    "invite" -> invite
    "kick" -> kick
    "ban" -> ban
    "redact" -> redact
    "notifications.room" -> roomNotification
    else -> events.firstOrNull { it.key == p.key }?.level ?: if (p.kind == Kind.State) stateDefault else eventsDefault
}

@Composable
private fun levelLabel(level: Long): String = when (level) {
    100L -> stringResource(Res.string.perm_level_admin, level)
    50L -> stringResource(Res.string.perm_level_moderator, level)
    0L -> stringResource(Res.string.perm_level_user, level)
    else -> stringResource(Res.string.perm_level_custom, level)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PermissionsScreen(chat: ChatRef, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val viewModel = chatInfoViewModel(chat)
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(viewModel) { viewModel.messages.collect { snackbar.showSnackbar(it) } }
    var custom by remember { mutableStateOf<Permission?>(null) }
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.action_back)) } },
                title = { Text(stringResource(Res.string.ci_permissions)) },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        val details = state.details
        val levels = details?.powerLevels
        if (details == null || levels == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return@Scaffold
        }
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp), modifier = Modifier.padding(padding)) {
            item {
                Surface(shape = RoundedCornerShape(24.dp), color = androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(16.dp)) {
                        Icon(Icons.Default.Info, null, modifier = Modifier.padding(end = 12.dp))
                        Text(stringResource(Res.string.perm_intro), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            for ((section, permissions) in PERMISSION_SECTIONS) {
                item(key = "s$section") {
                    Card(stringResource(section)) {
                        permissions.forEach { p ->
                            val level = levels.effective(p)
                            // You can't change what you couldn't do, nor set more than your own level.
                            val editable = details.can.changeRoles && level <= details.ownLevel && !state.busy
                            LevelRow(stringResource(p.label), level, editable, details.ownLevel,
                                onPick = { viewModel.change(ChatChange.PowerRequirement(p.key, it)) },
                                onCustom = { custom = p })
                        }
                    }
                }
            }
        }
    }
    custom?.let { p ->
        val details = state.details ?: return@let
        var text by remember { mutableStateOf(details.powerLevels?.effective(p)?.toString().orEmpty()) }
        SheetDialog(
            onDismissRequest = { custom = null },
            title = { Text(stringResource(p.label)) },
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
                    custom = null
                    viewModel.change(ChatChange.PowerRequirement(p.key, level!!))
                }) { Text(stringResource(Res.string.ci_save)) }
            },
            dismissButton = { TextButton(onClick = { custom = null }) { Text(stringResource(Res.string.action_cancel)) } },
        )
    }
}

@Composable
private fun LevelRow(title: String, level: Long, editable: Boolean, ownLevel: Long, onPick: (Long) -> Unit, onCustom: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Box {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = when {
                    level >= 100 -> colors.tertiaryContainer
                    level >= 50 -> colors.secondaryContainer
                    else -> colors.surfaceContainerHighest
                },
                onClick = { if (editable) open = true },
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp)) {
                    Text(levelLabel(level), style = MaterialTheme.typography.labelLarge)
                    Icon(Icons.Default.ArrowDropDown, null, tint = if (editable) colors.onSurface else colors.outline)
                }
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                listOf(0L, 50L, 100L).filter { it <= ownLevel }.forEach { value ->
                    DropdownMenuItem(text = { Text(levelLabel(value)) }, onClick = {
                        open = false
                        if (value != level) onPick(value)
                    })
                }
                DropdownMenuItem(text = { Text(stringResource(Res.string.perm_custom)) }, onClick = {
                    open = false
                    onCustom()
                })
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Access and visibility
// ---------------------------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccessScreen(chat: ChatRef, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val platform = LocalApp.current.platform
    val viewModel = chatInfoViewModel(chat)
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val app = LocalApp.current
    LaunchedEffect(viewModel) { viewModel.messages.collect { snackbar.showSnackbar(it) } }
    var editAlias by remember { mutableStateOf(false) }
    var editAcl by remember { mutableStateOf(false) }
    var upgrading by remember { mutableStateOf(false) }
    // Spaces this room is in: offered for "members of the space may join".
    val parents by produceState(emptyList<Pair<String, String>>(), chat) {
        value = runCatching {
            app.core.get().spacesFlow().first()
                .filter { s -> s.space.accountId == chat.accountId && chat.id in s.chatIds }
                .map { it.space.id to it.name }
        }.getOrDefault(emptyList())
    }
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.action_back)) } },
                title = { Text(stringResource(Res.string.ci_access)) },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        val details = state.details
        if (details == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return@Scaffold
        }
        val busy = state.busy
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp), modifier = Modifier.padding(padding)) {
            item {
                Card(stringResource(Res.string.access_history)) {
                    listOf(
                        HistoryVisibility.INVITED to Res.string.access_history_invited,
                        HistoryVisibility.JOINED to Res.string.access_history_joined,
                        HistoryVisibility.SHARED to Res.string.access_history_shared,
                        HistoryVisibility.WORLD_READABLE to Res.string.access_history_everyone,
                    ).forEach { (value, label) ->
                        RadioRow(stringResource(label), details.historyVisibility == value, details.can.changeHistory && !busy) {
                            viewModel.change(ChatChange.HistoryVisibility(value))
                        }
                    }
                }
            }
            item {
                Card(stringResource(Res.string.access_join)) {
                    val rule = details.joinRule
                    val enabled = details.can.changeJoinRule && !busy
                    RadioRow(stringResource(Res.string.access_join_public), rule is JoinRule.Public, enabled) { viewModel.change(ChatChange.JoinRule(JoinRule.Public)) }
                    RadioRow(stringResource(Res.string.access_join_knock), rule is JoinRule.Knock, enabled) { viewModel.change(ChatChange.JoinRule(JoinRule.Knock)) }
                    RadioRow(stringResource(Res.string.access_join_invite), rule is JoinRule.Invite || rule == null, enabled) { viewModel.change(ChatChange.JoinRule(JoinRule.Invite)) }
                    val ruleSpaces = when (rule) {
                        is JoinRule.Restricted -> rule.spaces
                        is JoinRule.KnockRestricted -> rule.spaces
                        else -> emptyList()
                    }
                    val spaces = (parents + ruleSpaces.filter { id -> parents.none { it.first == id } }.map { it to it }).distinctBy { it.first }
                    spaces.forEach { (id, name) ->
                        RadioRow(stringResource(Res.string.access_join_space, name), rule is JoinRule.Restricted && id in rule.spaces, enabled) {
                            viewModel.change(ChatChange.JoinRule(JoinRule.Restricted(listOf(id))))
                        }
                        RadioRow(stringResource(Res.string.access_join_space_knock, name), rule is JoinRule.KnockRestricted && id in rule.spaces, enabled) {
                            viewModel.change(ChatChange.JoinRule(JoinRule.KnockRestricted(listOf(id))))
                        }
                    }
                }
            }
            item {
                Card(stringResource(Res.string.access_more)) {
                    SwitchRow(stringResource(Res.string.access_guests), stringResource(Res.string.access_guests_hint), details.guestAccess == true, details.can.changeGuestAccess && !busy) {
                        viewModel.change(ChatChange.GuestAccess(it))
                    }
                    SwitchRow(stringResource(Res.string.access_directory), stringResource(Res.string.access_directory_hint), details.inDirectory == true, details.can.changeAliases && details.inDirectory != null && !busy) {
                        viewModel.change(ChatChange.Directory(it))
                    }
                    InfoRow(
                        title = stringResource(Res.string.access_address),
                        subtitle = details.canonicalAlias ?: stringResource(Res.string.access_address_none),
                        enabled = details.can.changeAliases,
                    ) { editAlias = true }
                    if (details.altAliases.isNotEmpty()) {
                        InfoRow(title = stringResource(Res.string.access_other_addresses), subtitle = details.altAliases.joinToString("\n"))
                    }
                    InfoRow(
                        title = stringResource(Res.string.access_acl),
                        subtitle = stringResource(Res.string.access_acl_hint),
                        enabled = details.can.changeServerAcl,
                    ) { editAcl = true }
                }
            }
            item {
                Card(null) {
                    InfoRow(title = stringResource(Res.string.access_room_id), subtitle = details.chat.id) {
                        platform.copyText(details.chat.id, "room")
                        platform.toast(Res.string.message_copied)
                    }
                    InfoRow(
                        title = stringResource(Res.string.access_version),
                        subtitle = details.roomVersion ?: "?",
                        enabled = details.can.upgrade,
                    ) { upgrading = true }
                }
            }
        }
    }
    val details = state.details
    if (editAlias && details != null) {
        TextDialog(stringResource(Res.string.access_address), details.canonicalAlias.orEmpty(), stringResource(Res.string.access_address_hint), onDismiss = { editAlias = false }) {
            editAlias = false
            viewModel.change(ChatChange.CanonicalAlias(it.ifBlank { null }))
        }
    }
    if (upgrading && details != null) {
        TextDialog(stringResource(Res.string.access_upgrade), "12", stringResource(Res.string.access_upgrade_hint), onDismiss = { upgrading = false }) {
            upgrading = false
            viewModel.change(ChatChange.Upgrade(it))
        }
    }
    if (editAcl && details != null) {
        AclDialog(details, onDismiss = { editAcl = false }) {
            editAcl = false
            viewModel.change(ChatChange.ServerAcl(it))
        }
    }
}

@Composable
private fun RadioRow(title: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().clickable(enabled = enabled && !selected, onClick = onClick).padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = 12.dp))
    }
}

@Composable
private fun TextDialog(title: String, initial: String, hint: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    SheetDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(value = text, onValueChange = { text = it }, label = { Text(hint) }, singleLine = true) },
        confirmButton = { TextButton(onClick = { onSave(text.trim()) }) { Text(stringResource(Res.string.ci_save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.action_cancel)) } },
    )
}

@Composable
private fun AclDialog(details: ChatDetails, onDismiss: () -> Unit, onSave: (ServerAcl) -> Unit) {
    val acl = details.serverAcl
    var allow by remember { mutableStateOf(acl?.allow?.joinToString("\n") ?: "*") }
    var deny by remember { mutableStateOf(acl?.deny?.joinToString("\n").orEmpty()) }
    var ip by remember { mutableStateOf(acl?.allowIpLiterals ?: false) }
    SheetDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.access_acl)) },
        text = {
            Column {
                OutlinedTextField(value = allow, onValueChange = { allow = it }, label = { Text(stringResource(Res.string.access_acl_allow)) }, minLines = 2)
                OutlinedTextField(value = deny, onValueChange = { deny = it }, label = { Text(stringResource(Res.string.access_acl_deny)) }, minLines = 2, modifier = Modifier.padding(top = 8.dp))
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                    Text(stringResource(Res.string.access_acl_ip), modifier = Modifier.weight(1f))
                    Switch(checked = ip, onCheckedChange = { ip = it })
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                fun lines(s: String) = s.split('\n', ',').map { it.trim() }.filter { it.isNotEmpty() }
                onSave(ServerAcl(lines(allow), lines(deny), ip))
            }) { Text(stringResource(Res.string.ci_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.action_cancel)) } },
    )
}
