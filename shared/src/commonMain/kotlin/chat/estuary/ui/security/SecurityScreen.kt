package chat.estuary.ui.security

import androidx.compose.ui.platform.LocalUriHandler
import chat.estuary.ui.common.PasswordField
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import chat.estuary.app.LocalApp
import chat.estuary.app.AppServices
import chat.estuary.resources.*
import chat.estuary.ui.common.SheetDialog
import chat.estuary.core.IdentityResetAuth
import chat.estuary.core.IdentityReset
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import chat.estuary.core.CoreException
import chat.estuary.core.CoreHolder
import chat.estuary.core.DeviceVerification
import chat.estuary.core.MatrixSecurity
import chat.estuary.core.MatrixVerification
import chat.estuary.core.NetworkKind
import chat.estuary.core.RecoveryStatus
import chat.estuary.core.SecurityState
import chat.estuary.core.VerificationPhase
import chat.estuary.core.phaseFlow
import chat.estuary.core.stateFlow
import chat.estuary.core.userMessage
import chat.estuary.ui.common.AuthScaffold
import chat.estuary.ui.common.coreViewModel
import chat.estuary.ui.matrix.KeyFileSection
import chat.estuary.ui.matrix.SasVerificationPanel
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

data class SecurityUiState(
    /** `null` while loading. */
    val security: SecurityState? = null,
    val busy: Boolean = false,
    val error: String? = null,
    /** A recovery key just created: show it once. */
    val newRecoveryKey: String? = null,
    /** An emoji verification in progress and where it is. */
    val phase: VerificationPhase? = null,
    /** An identity reset waiting for the password or a browser approval. */
    val resetAuth: IdentityResetAuth? = null,
    /** That "reset" is the account's first set-up: nothing is being replaced. */
    val firstSetUp: Boolean = false,
)

class SecurityViewModel(
    holder: CoreHolder,
    accountId: String,
    private val app: AppServices,
) : ViewModel() {

    private val security = viewModelScope.async { holder.get().matrixSecurity(accountId) }
    private var verification: MatrixVerification? = null
    private var verificationJob: Job? = null

    private val _state = MutableStateFlow(SecurityUiState())
    val state: StateFlow<SecurityUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            try {
                security.await().stateFlow().collect { s -> _state.update { it.copy(security = s) } }
            } catch (e: CoreException) {
                _state.update { it.copy(error = e.userMessage()) }
            }
        }
        // A verification the user opened this screen for: a request from another session, or theirs
        // to verify one that signed in.
        viewModelScope.launch {
            app.pendingVerification.filterNotNull().collect { pending ->
                if (pending.first == accountId && app.pendingVerification.compareAndSet(pending, null)) {
                    follow(pending.second)
                    // "Start" was the answer to it (nothing happens for one asked from here).
                    accept()
                }
            }
        }
    }

    private fun follow(v: MatrixVerification) {
        verificationJob?.cancel()
        verification?.close()
        verification = v
        verificationJob = viewModelScope.launch {
            v.phaseFlow().collect { phase -> _state.update { it.copy(phase = phase) } }
        }
    }

    private fun run(action: suspend (MatrixSecurity) -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                action(security.await())
            } catch (e: CoreException) {
                _state.update { it.copy(error = e.userMessage()) }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    fun recover(key: String) = run { it.recover(key) }

    fun enableRecovery() = run { s -> s.enableRecovery().also { key -> _state.update { it.copy(newRecoveryKey = key) } } }

    fun resetRecoveryKey() = run { s -> s.resetRecoveryKey().also { key -> _state.update { it.copy(newRecoveryKey = key) } } }

    fun keySaved() = _state.update { it.copy(newRecoveryKey = null) }

    fun verifyWithOtherDevice() = run { follow(it.verifyWithOtherDevice()) }

    private var reset: IdentityReset? = null

    /** The new identity needs a recovery key straight away: without one, losing this device loses everything. */
    private suspend fun newKeyAfterReset(s: MatrixSecurity) {
        val key = s.enableRecovery()
        _state.update { it.copy(newRecoveryKey = key) }
    }

    /** Starts replacing the identity (after the user confirmed the warning), or making the first one. */
    fun startReset() = run { s ->
        _state.update { it.copy(firstSetUp = it.security?.verification == DeviceVerification.NO_IDENTITY) }
        val started = s.resetIdentity()
        val auth = started.auth()
        if (auth is IdentityResetAuth.Done) {
            started.close()
            newKeyAfterReset(s)
        } else {
            reset = started
            _state.update { it.copy(resetAuth = auth) }
        }
    }

    /** Finishes the reset with the password, or after the browser approval. */
    fun confirmReset(password: String?) {
        val r = reset ?: return
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                r.confirm(password)
                r.close()
                reset = null
                _state.update { it.copy(resetAuth = null) }
                newKeyAfterReset(security.await())
            } catch (e: CoreException) {
                _state.update { it.copy(error = e.userMessage()) }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    fun cancelReset() {
        val r = reset ?: return
        reset = null
        _state.update { it.copy(resetAuth = null, busy = false) }
        viewModelScope.launch {
            r.cancel()
            r.close()
        }
    }

    private fun onVerification(action: suspend (MatrixVerification) -> Unit) {
        val v = verification ?: return
        viewModelScope.launch {
            try {
                action(v)
            } catch (e: CoreException) {
                _state.update { it.copy(error = e.userMessage()) }
            }
        }
    }

    fun accept() = onVerification { it.accept() }
    fun confirm() = onVerification { it.confirm() }
    fun mismatch() = onVerification { it.mismatch() }

    /** Cancels a running verification, or closes a finished one. */
    fun closeVerification() {
        val v = verification
        val finished = _state.value.phase.let { it is VerificationPhase.Done || it is VerificationPhase.Cancelled }
        if (v != null && !finished) onVerification { it.cancel() }
        verificationJob?.cancel()
        _state.update { it.copy(phase = null) }
    }

    override fun onCleared() {
        reset?.close()
        verification?.close()
    }
}

/**
 * Verification and recovery of one Matrix account's device: verify it with the recovery key or
 * another session (emoji comparison), set up encryption for an account that never had it, set up
 * recovery, or change the recovery key. Also the way to the account's sessions ([onOpenSessions])
 * and to exporting or importing message keys. [afterSignIn]: the last step of signing in, with only
 * what makes this device ready, and "Not now".
 */
@Composable
fun SecurityScreen(
    accountId: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenSessions: () -> Unit = {},
    afterSignIn: Boolean = false,
) {
    val app = LocalApp.current
    val viewModel = coreViewModel(key = "security:$accountId") { SecurityViewModel(it, accountId, app) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val security = state.security
    val phase = state.phase
    val verified = security?.verification == DeviceVerification.VERIFIED

    val (title, subtitle) = when {
        state.newRecoveryKey != null -> stringResource(Res.string.security_key_title) to stringResource(Res.string.security_key_subtitle)
        phase != null -> stringResource(Res.string.security_verify_title) to null
        security == null -> stringResource(Res.string.security_title) to null
        verified -> stringResource(Res.string.security_verified_title) to stringResource(Res.string.security_verified_subtitle)
        security.verification == DeviceVerification.UNKNOWN -> stringResource(Res.string.security_title) to null
        security.verification == DeviceVerification.NO_IDENTITY ->
            stringResource(Res.string.security_set_up_title) to stringResource(Res.string.security_set_up_text)
        else -> stringResource(Res.string.security_verify_title) to stringResource(Res.string.security_verify_subtitle)
    }

    AuthScaffold(network = NetworkKind.MATRIX, title = title, subtitle = subtitle, onBack = onBack, modifier = modifier) {
        val newKey = state.newRecoveryKey
        when {
            newKey != null -> NewRecoveryKey(newKey, onSaved = viewModel::keySaved)
            phase != null -> Verification(phase, viewModel)
            state.resetAuth != null -> ResetAuth(state.resetAuth!!, state.firstSetUp, state.busy, viewModel)
            else -> {
                when (security?.verification) {
                    null, DeviceVerification.UNKNOWN -> {
                        CircularProgressIndicator()
                        Text(stringResource(Res.string.security_checking), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    DeviceVerification.VERIFIED -> {
                        // (After signing in, the title says it.)
                        if (!afterSignIn) StatusLine(ok = true, text = stringResource(Res.string.security_device_verified))
                        RecoverySection(security, state.busy, viewModel)
                    }
                    DeviceVerification.NO_IDENTITY ->
                        BusyButton(stringResource(Res.string.security_set_up_identity), state.busy, enabled = true, onClick = viewModel::startReset)
                    DeviceVerification.UNVERIFIED -> {
                        VerifyOptions(security, state.busy, viewModel)
                        ResetIdentityButton(state.busy, viewModel)
                    }
                }
                when {
                    !afterSignIn -> {
                        OutlinedButton(onClick = onOpenSessions, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(Res.string.matrix_sessions_title))
                        }
                        KeyFileSection(accountId)
                    }
                    verified -> Button(onClick = onBack, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                        Text(stringResource(Res.string.security_after_done))
                    }
                    else -> TextButton(onClick = onBack) { Text(stringResource(Res.string.security_not_now)) }
                }
            }
        }
        state.error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        }
    }
}

/** "Can't verify? Reset your identity", with a warning first. */
@Composable
private fun ResetIdentityButton(busy: Boolean, viewModel: SecurityViewModel) {
    var confirming by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { confirming = true }, enabled = !busy) {
        Text(stringResource(Res.string.security_reset_identity))
    }
    if (confirming) {
        SheetDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(Res.string.security_reset_title)) },
            text = { Text(stringResource(Res.string.security_reset_text)) },
            confirmButton = {
                TextButton(onClick = {
                    confirming = false
                    viewModel.startReset()
                }) {
                    Text(stringResource(Res.string.security_reset_confirm))
                }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text(stringResource(Res.string.action_cancel)) } },
        )
    }
}

/** The second step of a reset: the account password, or approving it in the browser. */
@Composable
private fun ResetAuth(auth: IdentityResetAuth, firstSetUp: Boolean, busy: Boolean, viewModel: SecurityViewModel) {
    val uriHandler = LocalUriHandler.current
    when (auth) {
        IdentityResetAuth.Password -> {
            var password by rememberSaveable { mutableStateOf("") }
            Text(stringResource(if (firstSetUp) Res.string.security_set_up_password else Res.string.security_reset_password), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
            PasswordField(
                value = password,
                onValueChange = { password = it },
                label = stringResource(Res.string.security_password),
                enabled = !busy,
                onDone = { if (password.isNotEmpty()) viewModel.confirmReset(password) },
                modifier = Modifier.fillMaxWidth(),
            )
            BusyButton(stringResource(if (firstSetUp) Res.string.security_continue else Res.string.security_reset_confirm), busy, enabled = password.isNotEmpty()) {
                viewModel.confirmReset(password)
            }
        }
        is IdentityResetAuth.Approve -> {
            Text(stringResource(if (firstSetUp) Res.string.security_set_up_approve else Res.string.security_reset_approve), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
            OutlinedButton(
                onClick = {
                    val _ = runCatching { uriHandler.openUri(auth.url) }
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text(stringResource(Res.string.security_reset_open_browser)) }
            BusyButton(stringResource(Res.string.security_reset_approved), busy, enabled = true) { viewModel.confirmReset(null) }
        }
        IdentityResetAuth.Done -> Unit
    }
    TextButton(onClick = viewModel::cancelReset) { Text(stringResource(Res.string.action_cancel)) }
}

@Composable
fun StatusLine(ok: Boolean, text: String) {
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        androidx.compose.foundation.layout.Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(16.dp),
        ) {
            Icon(
                if (ok) Icons.Default.CheckCircle else Icons.Default.Warning,
                contentDescription = null,
                tint = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
            androidx.compose.foundation.layout.Spacer(Modifier.width(12.dp))
            Text(text, style = MaterialTheme.typography.bodyLarge)
        }
    }
}

@Composable
private fun VerifyOptions(security: SecurityState, busy: Boolean, viewModel: SecurityViewModel) {
    var key by rememberSaveable { mutableStateOf("") }
    if (security.canVerifyWithOtherDevice) {
        Button(onClick = viewModel::verifyWithOtherDevice, enabled = !busy, modifier = Modifier.fillMaxWidth().height(52.dp)) {
            Text(stringResource(Res.string.security_use_other_device))
        }
        Text(
            stringResource(Res.string.security_or),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (security.recovery != RecoveryStatus.DISABLED) {
        OutlinedTextField(
            value = key,
            onValueChange = { key = it },
            label = { Text(stringResource(Res.string.security_recovery_key)) },
            supportingText = { Text(stringResource(Res.string.security_recovery_key_hint)) },
            singleLine = true,
            enabled = !busy,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { if (key.isNotBlank()) viewModel.recover(key) }),
            modifier = Modifier.fillMaxWidth(),
        )
        BusyButton(stringResource(Res.string.security_continue), busy, enabled = key.isNotBlank(), outlined = security.canVerifyWithOtherDevice) {
            viewModel.recover(key)
        }
    } else if (!security.canVerifyWithOtherDevice) {
        Text(
            stringResource(Res.string.security_no_way),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

/** Only on a verified device: setting up or changing recovery from another would store incomplete secrets. */
@Composable
private fun RecoverySection(security: SecurityState, busy: Boolean, viewModel: SecurityViewModel) {
    when (security.recovery) {
        RecoveryStatus.ENABLED -> {
            StatusLine(ok = true, text = stringResource(Res.string.security_recovery_on))
            BusyButton(stringResource(Res.string.security_change_key), busy, enabled = true, outlined = true, onClick = viewModel::resetRecoveryKey)
        }
        RecoveryStatus.DISABLED -> {
            StatusLine(ok = false, text = stringResource(Res.string.security_recovery_off))
            BusyButton(stringResource(Res.string.security_set_up_recovery), busy, enabled = true, onClick = viewModel::enableRecovery)
        }
        RecoveryStatus.INCOMPLETE -> {
            StatusLine(ok = false, text = stringResource(Res.string.security_recovery_incomplete))
            VerifyOptions(security.copy(canVerifyWithOtherDevice = false), busy, viewModel)
        }
        RecoveryStatus.UNKNOWN -> Unit
    }
}

@Composable
private fun BusyButton(text: String, busy: Boolean, enabled: Boolean, outlined: Boolean = false, onClick: () -> Unit) {
    val modifier = Modifier.fillMaxWidth().height(52.dp)
    val content: @Composable () -> Unit = {
        if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else Text(text)
    }
    if (outlined) {
        OutlinedButton(onClick = onClick, enabled = enabled && !busy, modifier = modifier) { content() }
    } else {
        Button(onClick = onClick, enabled = enabled && !busy, modifier = modifier) { content() }
    }
}

@Composable
private fun NewRecoveryKey(key: String, onSaved: () -> Unit) {
    val platform = LocalApp.current.platform
    val scope = rememberCoroutineScope()
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
        Text(
            key,
            style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace, letterSpacing = 1.sp),
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(20.dp),
        )
    }
    OutlinedButton(
        onClick = { platform.copyText(key, "Recovery key", sensitive = true) },
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(Res.string.share_copy)) }
    Button(onClick = onSaved, modifier = Modifier.fillMaxWidth().height(52.dp)) {
        Text(stringResource(Res.string.security_key_saved))
    }
}

@Composable
private fun Verification(phase: VerificationPhase, viewModel: SecurityViewModel) {
    SasVerificationPanel(
        phase = phase,
        otherName = null,
        onAccept = viewModel::accept,
        onConfirm = viewModel::confirm,
        onMismatch = viewModel::mismatch,
        onClose = viewModel::closeVerification,
    )
}
