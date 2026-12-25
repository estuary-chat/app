package chat.estuary.ui.chatinfo

import chat.estuary.platform.rememberMediaPicker
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import chat.estuary.app.LocalApp
import org.jetbrains.compose.resources.getString
import chat.estuary.platform.toast
import chat.estuary.core.HistoryShare
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import chat.estuary.core.ChatRef
import chat.estuary.core.CoreException
import chat.estuary.core.HistoryVisibility
import chat.estuary.core.NetworkKind
import chat.estuary.core.OwnProfile
import chat.estuary.core.PersonResult
import chat.estuary.core.userMessage
import chat.estuary.resources.*
import chat.estuary.ui.common.InitialsAvatar
import chat.estuary.ui.media.forgetAvatar
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/**
 * Invite people: type a few letters, pick from the suggestions (the server's user directory and
 * your contacts), picked people show as chips; Matrix IDs and phone numbers typed in full can be
 * picked too.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InviteScreen(chat: ChatRef, onDone: () -> Unit, modifier: Modifier = Modifier) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var sending by remember { mutableStateOf(false) }
    val picked = remember { mutableStateListOf<PersonResult>() }
    // WhatsApp groups: share the group's recent messages with the people added.
    val canShareHistory = chat.network == NetworkKind.WHATS_APP && chat.id.endsWith("@g.us")
    var shareHistory by remember { mutableStateOf(false) }
    // Matrix: encrypted rooms whose members may read all of the history. Inviting shares the
    // keys to the earlier messages with the people invited (MSC4268, done by the SDK).
    var sharesKeys by remember { mutableStateOf(false) }
    if (chat.network == NetworkKind.MATRIX) {
        LaunchedEffect(chat) {
            sharesKeys = try {
                val details = app.core.get().chatDetails(chat)
                details.isEncrypted && details.historyVisibility.let {
                    it == null || it == HistoryVisibility.SHARED || it == HistoryVisibility.WORLD_READABLE
                }
            } catch (_: CoreException) {
                false
            }
        }
    }
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onDone) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.action_back)) } },
                title = { Text(stringResource(Res.string.ci_add_people)) },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            Button(
                enabled = picked.isNotEmpty() && !sending,
                onClick = {
                    sending = true
                    scope.launch {
                        try {
                            if (canShareHistory && shareHistory) {
                                val note = when (app.core.get().inviteSharingHistory(chat, picked.map { it.address })) {
                                    HistoryShare.SHARED -> Res.string.ci_share_history_done
                                    HistoryShare.NOT_ALLOWED -> Res.string.ci_share_history_not_allowed
                                    HistoryShare.NOTHING -> Res.string.ci_share_history_nothing
                                    HistoryShare.NOT_SENT -> Res.string.ci_share_history_not_sent
                                }
                                app.platform.toast(note, long = true)
                            } else {
                                app.core.get().invite(chat, picked.map { it.address })
                            }
                            onDone()
                        } catch (e: CoreException) {
                            snackbar.showSnackbar(e.userMessage())
                        } finally {
                            sending = false
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth().padding(16.dp).height(52.dp),
            ) {
                if (sending) CircularProgressIndicator(Modifier.padding(4.dp)) else Text(stringResource(Res.string.ci_invite_n, picked.size))
            }
        },
    ) { padding ->
        androidx.compose.foundation.layout.Column(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
            if (canShareHistory) {
                androidx.compose.material3.ListItem(
                    supportingContent = { Text(stringResource(Res.string.ci_share_history_hint)) },
                    trailingContent = {
                        androidx.compose.material3.Switch(checked = shareHistory, onCheckedChange = { shareHistory = it })
                    },
                    modifier = Modifier.clickable { shareHistory = !shareHistory },
                ) {
                    Text(stringResource(Res.string.ci_share_history))
                }
            }
            if (sharesKeys) {
                Text(
                    stringResource(Res.string.ci_invite_shares_history),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                )
            }
            PeoplePicker(
                accountId = chat.accountId,
                network = chat.network,
                picked = picked,
            )
        }
    }
}

/**
 * Picking people to invite: type a few letters, pick from the suggestions (the server's user
 * directory and your contacts, on [accountId]'s network); picked people show as chips, and Matrix
 * IDs and phone numbers typed in full can be picked too. Not a lazy list, so it fits inside a
 * scrolling form (the suggestions are few).
 */
@Composable
fun PeoplePicker(
    accountId: String,
    network: NetworkKind,
    picked: MutableList<PersonResult>,
    modifier: Modifier = Modifier,
) {
    val app = LocalApp.current
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<PersonResult>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    LaunchedEffect(query, accountId) {
        val q = query.trim()
        if (q.length < 2) {
            results = emptyList()
            return@LaunchedEffect
        }
        delay(250)
        searching = true
        results = try {
            app.core.get().searchPeople(q).filter { it.accountId == accountId }
        } catch (_: CoreException) {
            emptyList()
        }
        searching = false
    }
    // A full address typed in, offered even if the search doesn't know it.
    val typed = query.trim().let { q ->
        val looksRight = when (network) {
            NetworkKind.MATRIX -> Regex("^@[^:\\s]+:[^\\s]+$").matches(q)
            NetworkKind.WHATS_APP -> q.count(Char::isDigit) >= 8 && q.all { it.isDigit() || it in "+ -()" }
        }
        if (looksRight && results.none { it.address == q }) PersonResult(accountId, network, q, null, null) else null
    }
    Column(modifier) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = {
                Text(stringResource(if (network == NetworkKind.MATRIX) Res.string.ci_invite_hint_matrix else Res.string.ci_invite_hint_wa))
            },
            singleLine = true,
            shape = RoundedCornerShape(24.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        )
        if (picked.isNotEmpty()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            ) {
                picked.forEach { person ->
                    InputChip(
                        selected = true,
                        onClick = { picked.remove(person) },
                        label = { Text(person.displayName ?: person.address) },
                        trailingIcon = { Icon(Icons.Default.Close, null) },
                    )
                }
            }
        }
        if (searching) {
            Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        }
        (listOfNotNull(typed) + results).forEach { person ->
            key(person.address) {
                val chosen = picked.any { it.address == person.address }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { if (chosen) picked.removeAll { it.address == person.address } else picked.add(person) }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    InitialsAvatar(person.displayName ?: person.address, person.address, size = 44.dp, avatarUrl = person.avatarUrl, accountId = accountId)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(person.displayName ?: person.address, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
                        if (person.displayName != null) {
                            Text(person.address, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                    }
                    Checkbox(checked = chosen, onCheckedChange = null)
                }
            }
        }
    }
}

/** The user's own name, picture and (WhatsApp) About on one account. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfileScreen(accountId: String, network: NetworkKind, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var profile by remember { mutableStateOf<OwnProfile?>(null) }
    var name by remember { mutableStateOf("") }
    var about by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val reload: suspend () -> Unit = {
        try {
            val p = app.core.get().ownProfile(accountId)
            profile = p
            name = p.name.orEmpty()
            about = p.about.orEmpty()
        } catch (e: CoreException) {
            snackbar.showSnackbar(e.userMessage())
        }
    }
    LaunchedEffect(accountId) { reload() }
    fun save(name: String?, avatar: String?, about: String?) {
        busy = true
        scope.launch {
            try {
                app.core.get().setOwnProfile(accountId, name, avatar, about)
                // A WhatsApp picture keeps its address when it changes: drop the cached one.
                if (avatar != null) profile?.avatarUrl?.let { forgetAvatar(app, accountId, it) }
                snackbar.showSnackbar(getString(Res.string.profile_saved))
                reload()
                if (avatar != null) profile?.avatarUrl?.let { forgetAvatar(app, accountId, it) }
            } catch (e: CoreException) {
                snackbar.showSnackbar(e.userMessage())
            } finally {
                busy = false
            }
        }
    }
    val mediaTools = LocalApp.current.mediaTools
    val pick = rememberMediaPicker { uris ->
        scope.launch {
            val path = runCatching { mediaTools.squarePicture(uris.first()) }.getOrNull() ?: return@launch
            save(null, path, null)
        }
    }
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.action_back)) } },
                title = { Text(stringResource(Res.string.profile_title)) },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(padding).padding(16.dp).fillMaxWidth(),
        ) {
            val p = profile
            Box(Modifier.clickable(enabled = !busy && !app.platform.mouseAndKeyboard) { pick() }) {
                InitialsAvatar(
                    p?.name ?: accountId, accountId, size = 112.dp, avatarUrl = p?.avatarUrl, accountId = accountId,
                    onClick = { if (!busy) pick() },
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(enabled = !busy, onClick = { pick() }) {
                    Text(stringResource(Res.string.profile_change_photo))
                }
                if (p?.avatarUrl != null) {
                    TextButton(enabled = !busy, onClick = { save(null, "", null) }) { Text(stringResource(Res.string.profile_remove_photo)) }
                }
            }
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(Res.string.profile_name)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = about,
                onValueChange = { about = it },
                label = { Text(stringResource(if (network == NetworkKind.WHATS_APP) Res.string.profile_about else Res.string.profile_status)) },
                supportingText = if (network == NetworkKind.MATRIX) {
                    { Text(stringResource(Res.string.profile_status_hint)) }
                } else {
                    null
                },
                modifier = Modifier.fillMaxWidth(),
            )
            // WhatsApp: the username and its key, set in the phone app (linked devices can't).
            p?.username?.let { username ->
                androidx.compose.material3.ListItem(
                    overlineContent = { Text(stringResource(Res.string.profile_username)) },
                    supportingContent = {
                        Text(
                            p.usernameKey?.let { stringResource(Res.string.profile_username_key, it) }
                                ?: stringResource(Res.string.profile_username_hint),
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    androidx.compose.foundation.text.selection.SelectionContainer { Text("@$username") }
                }
            }
            Button(
                enabled = !busy && name.isNotBlank(),
                onClick = {
                    save(
                        name.takeIf { it != p?.name.orEmpty() },
                        null,
                        if (about != p?.about.orEmpty()) about else null,
                    )
                },
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text(stringResource(Res.string.ci_save)) }
        }
    }
}
