package chat.estuary.ui.matrix

import androidx.compose.runtime.getValue
import chat.estuary.app.AppRequests
import chat.estuary.app.LocalApp
import chat.estuary.ui.common.PasswordField
import androidx.compose.runtime.setValue
import chat.estuary.resources.*
import chat.estuary.ui.common.SheetDialog
import chat.estuary.platform.localRelativeTimeText
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import chat.estuary.core.CoreException
import chat.estuary.core.CoreHolder
import chat.estuary.core.MatrixSessionInfo
import chat.estuary.core.MatrixSessionList
import chat.estuary.core.userMessage
import chat.estuary.ui.chatinfo.Card
import chat.estuary.ui.common.coreViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

data class SessionsState(
    /** `null` while loading. */
    val list: MatrixSessionList? = null,
    val busy: Boolean = false,
    val error: String? = null,
)

/** The sessions (devices) of Matrix account [accountId]. */
class SessionsViewModel(
    private val holder: CoreHolder,
    private val accountId: String,
    private val requests: AppRequests,
) : ViewModel() {
    private val _state = MutableStateFlow(SessionsState())
    val state: StateFlow<SessionsState> = _state.asStateFlow()

    private val _messages = Channel<String>(Channel.BUFFERED)
    val messages: Flow<String> = _messages.receiveAsFlow()

    private val _openUrls = Channel<String>(Channel.BUFFERED)

    private val _verifying = Channel<Unit>(Channel.CONFLATED)

    /** A session was asked to verify: the verification screen follows it ([AppRequests.pendingVerification]). */
    val verifying: Flow<Unit> = _verifying.receiveAsFlow()

    /** Account pages to open in the browser (signing out an OAuth account's session). */
    val openUrls: Flow<String> = _openUrls.receiveAsFlow()

    fun reload() {
        viewModelScope.launch {
            try {
                val list = holder.get().matrixSessions(accountId)
                _state.update { it.copy(list = list, error = null) }
            } catch (e: CoreException) {
                _state.update { it.copy(error = e.userMessage()) }
            }
        }
    }

    private fun act(done: String?, block: suspend () -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                block()
                done?.let { _messages.send(it) }
            } catch (e: CoreException) {
                _messages.send(e.userMessage())
            } finally {
                _state.update { it.copy(busy = false) }
                reload()
            }
        }
    }

    /** Asks the session [deviceId] to compare emojis with this one, which is verified. */
    fun verify(deviceId: String) = act(null) {
        requests.pendingVerification.value = accountId to holder.get().matrixSecurity(accountId).verifyDevice(deviceId)
        _verifying.send(Unit)
    }

    fun rename(deviceId: String, name: String, done: String) =
        act(done) { holder.get().matrixRenameSession(accountId, deviceId, name) }

    /** Password accounts: signs out [deviceIds], confirmed with [password]. */
    fun signOut(deviceIds: List<String>, password: String, done: String) =
        act(done) { holder.get().matrixSignOutSessions(accountId, deviceIds, password.ifEmpty { null }) }

    /** OAuth accounts: opens the server's page that signs out [deviceId]. */
    fun signOutInBrowser(deviceId: String) = act(null) {
        _openUrls.send(holder.get().matrixSessionEndUrl(accountId, deviceId))
    }
}

/**
 * The account's sessions: name, verification and when and where each was last seen, this one
 * first. Sessions can be renamed; others signed out (with the password, or on the server's
 * account page in the browser for OAuth accounts), and unverified ones verified from this one
 * ([onVerify] shows that). [signOut]: a session to ask about signing out straight away.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionsScreen(
    accountId: String,
    onBack: () -> Unit,
    onVerify: () -> Unit,
    modifier: Modifier = Modifier,
    signOut: String? = null,
) {
    val app = LocalApp.current
    val viewModel = coreViewModel(key = "sessions:$accountId") { SessionsViewModel(it, accountId, app) }
    val renamedText = stringResource(Res.string.matrix_session_renamed)
    val signedOutText = stringResource(Res.string.matrix_session_signed_out)
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val uriHandler = LocalUriHandler.current
    LaunchedEffect(viewModel) { viewModel.messages.collect { snackbar.showSnackbar(it) } }
    LaunchedEffect(viewModel) {
        viewModel.openUrls.collect { url ->
            try {
                uriHandler.openUri(url)
            } catch (e: IllegalArgumentException) {
                snackbar.showSnackbar(e.message ?: url)
            }
        }
    }
    // Back from the browser (or elsewhere): the list may have changed.
    LifecycleResumeEffect(viewModel) {
        viewModel.reload()
        onPauseOrDispose {}
    }
    var renaming by remember { mutableStateOf<MatrixSessionInfo?>(null) }
    var signingOut by remember { mutableStateOf<List<MatrixSessionInfo>?>(null) }
    val list = state.list
    val verify by rememberUpdatedState(onVerify)
    LaunchedEffect(viewModel) { viewModel.verifying.collect { verify() } }
    var askedToSignOut by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(list) {
        if (signOut == null || list == null || askedToSignOut) return@LaunchedEffect
        askedToSignOut = true
        signingOut = list.sessions.filter { it.deviceId == signOut && !it.isCurrent }.ifEmpty { null }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.matrix_sessions_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.action_back)) }
                },
                actions = {
                    IconButton(onClick = viewModel::reload, enabled = !state.busy) {
                        Icon(Icons.Default.Refresh, contentDescription = null)
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        if (list == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                val error = state.error
                if (error != null) Text(error, textAlign = TextAlign.Center, modifier = Modifier.padding(24.dp)) else CircularProgressIndicator()
            }
            return@Scaffold
        }
        val current = list.sessions.filter { it.isCurrent }
        val others = list.sessions.filterNot { it.isCurrent }
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp), modifier = Modifier.padding(padding)) {
            item {
                Text(
                    stringResource(Res.string.matrix_sessions_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                )
            }
            if (current.isNotEmpty()) {
                item {
                    Card(stringResource(Res.string.matrix_sessions_current)) {
                        current.forEach { session ->
                            SessionRow(session, busy = state.busy, onRename = { renaming = session }, onSignOut = null)
                        }
                    }
                }
            }
            item {
                Card(stringResource(Res.string.matrix_sessions_others)) {
                    if (others.isEmpty()) {
                        Text(
                            stringResource(Res.string.matrix_sessions_none),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                    others.forEach { session ->
                        SessionRow(
                            session,
                            busy = state.busy,
                            onRename = { renaming = session },
                            onSignOut = { signingOut = listOf(session) },
                            onVerify = { viewModel.verify(session.deviceId) }
                                .takeIf { session.verified == false && current.any { it.verified == true } },
                        )
                    }
                }
            }
            if (!list.usesOauth && others.size > 1) {
                item {
                    TextButton(
                        onClick = { signingOut = others },
                        enabled = !state.busy,
                        modifier = Modifier.padding(horizontal = 12.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ExitToApp, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(Res.string.matrix_sessions_sign_out_all), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            list.manageUrl?.let { url ->
                item {
                    TextButton(
                        onClick = {
                            try {
                                uriHandler.openUri(url)
                            } catch (_: IllegalArgumentException) {
                            }
                        },
                        modifier = Modifier.padding(horizontal = 12.dp),
                    ) { Text(stringResource(Res.string.matrix_sessions_manage)) }
                }
            }
        }
    }

    renaming?.let { session ->
        RenameDialog(session, onDismiss = { renaming = null }) { name ->
            renaming = null
            viewModel.rename(session.deviceId, name, renamedText)
        }
    }
    signingOut?.let { sessions ->
        SignOutDialog(
            sessions = sessions,
            usesOauth = list?.usesOauth == true,
            onDismiss = { signingOut = null },
            onPassword = { password ->
                signingOut = null
                viewModel.signOut(sessions.map { it.deviceId }, password, signedOutText)
            },
            onBrowser = {
                signingOut = null
                sessions.firstOrNull()?.let { viewModel.signOutInBrowser(it.deviceId) }
            },
        )
    }
}

@Composable
private fun SessionRow(
    session: MatrixSessionInfo,
    busy: Boolean,
    onRename: () -> Unit,
    onSignOut: (() -> Unit)?,
    onVerify: (() -> Unit)? = null,
) {
    var menu by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val (icon, tint, status) = when (session.verified) {
        true -> Triple(Icons.Default.CheckCircle, colors.primary, stringResource(Res.string.matrix_session_verified))
        false -> Triple(Icons.Default.Warning, colors.error, stringResource(Res.string.matrix_session_not_verified))
        null -> Triple(Icons.Default.Info, colors.onSurfaceVariant, stringResource(Res.string.matrix_session_no_keys))
    }
    ListItem(
        leadingContent = { Icon(icon, contentDescription = null, tint = tint) },
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(status, color = tint, style = MaterialTheme.typography.bodySmall)
                lastSeen(session)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                Text(
                    stringResource(Res.string.matrix_session_details, session.deviceId),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
            }
        },
        trailingContent = {
            Box {
                IconButton(onClick = { menu = true }, enabled = !busy) { Icon(Icons.Default.MoreVert, contentDescription = null) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    if (onVerify != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(Res.string.matrix_session_verify)) },
                            leadingIcon = { Icon(Icons.Default.CheckCircle, contentDescription = null) },
                            onClick = {
                                menu = false
                                onVerify()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(Res.string.matrix_session_rename)) },
                        leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                        onClick = {
                            menu = false
                            onRename()
                        },
                    )
                    if (onSignOut != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(Res.string.matrix_session_sign_out), color = colors.error) },
                            leadingIcon = { Icon(Icons.AutoMirrored.Filled.ExitToApp, contentDescription = null, tint = colors.error) },
                            onClick = {
                                menu = false
                                onSignOut()
                            },
                        )
                    }
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    ) { Text(session.name ?: stringResource(Res.string.matrix_session_unnamed)) }
}

/** "Last seen 5 minutes ago · 203.0.113.7", from what the server says. */
@Composable
private fun lastSeen(session: MatrixSessionInfo): String? {
    val time = session.lastSeenMs?.toLong()?.let(::localRelativeTimeText)
    val where = session.lastSeenIp
    val seen = when {
        time != null && where != null -> stringResource(Res.string.matrix_session_seen_at, time, where)
        else -> time ?: where
    }
    return seen?.let { stringResource(Res.string.matrix_session_last_seen, it) }
}

@Composable
private fun RenameDialog(session: MatrixSessionInfo, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var name by remember { mutableStateOf(session.name.orEmpty()) }
    SheetDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.matrix_session_rename_title)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(Res.string.matrix_session_name)) },
                supportingText = { Text(stringResource(Res.string.matrix_session_name_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = { onSave(name.trim()) }, enabled = name.isNotBlank()) {
                Text(stringResource(Res.string.matrix_session_save))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.action_cancel)) } },
    )
}

/** Confirms signing out: the password for password accounts, the account page for OAuth ones. */
@Composable
private fun SignOutDialog(
    sessions: List<MatrixSessionInfo>,
    usesOauth: Boolean,
    onDismiss: () -> Unit,
    onPassword: (String) -> Unit,
    onBrowser: () -> Unit,
) {
    var password by remember { mutableStateOf("") }
    val single = sessions.singleOrNull()
    SheetDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (single != null) {
                    stringResource(Res.string.matrix_session_sign_out_title, single.name ?: single.deviceId)
                } else {
                    stringResource(Res.string.matrix_session_sign_out_all_title)
                },
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(Res.string.matrix_session_sign_out_text))
                if (usesOauth) {
                    Text(stringResource(Res.string.matrix_session_browser_text))
                } else {
                    Text(stringResource(Res.string.matrix_session_password_text))
                    PasswordField(
                        value = password,
                        onValueChange = { password = it },
                        label = stringResource(Res.string.matrix_session_password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            if (usesOauth) {
                TextButton(onClick = onBrowser) { Text(stringResource(Res.string.matrix_session_open_browser)) }
            } else {
                TextButton(onClick = { onPassword(password) }, enabled = password.isNotEmpty()) {
                    Text(stringResource(Res.string.matrix_session_sign_out), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.action_cancel)) } },
    )
}
