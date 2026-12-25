package chat.estuary.ui.notices

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.estuary.app.LocalApp
import chat.estuary.core.Account
import chat.estuary.core.CoreException
import chat.estuary.core.NetworkKind
import chat.estuary.core.OtherDevice
import chat.estuary.core.SecurityState
import chat.estuary.core.stateFlow
import chat.estuary.core.userMessage
import chat.estuary.platform.toast
import chat.estuary.resources.*
import chat.estuary.security.DeviceNotices
import chat.estuary.updates.UpdateChecks
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/** Where the notices over the chat list lead. */
class NoticeActions(
    /** Verification of this device for a Matrix account (or of another one, once asked). */
    val openSecurity: (accountId: String) -> Unit = {},
    /** An account's sessions, asking to sign out the one with this device id. */
    val signOutDevice: (accountId: String, deviceId: String) -> Unit = { _, _ -> },
)

/** One thing at a time, the most pressing first. */
private sealed interface Notice {
    data class NewDevice(val account: Account, val device: OtherDevice) : Notice
    data class VerifyThis(val account: Account) : Notice
    data class Update(val version: String) : Notice
}

/**
 * What needs the user's attention, in a line over the chat list: a new sign-in to one of their
 * Matrix accounts ("was this you?"), this device waiting to be verified, a newer Estuary.
 */
@Composable
fun InboxNotices(accounts: List<Account>, actions: NoticeActions) {
    val app = LocalApp.current
    val notices = remember { DeviceNotices(app.preferences(DeviceNotices.STORE)) }
    val matrix = accounts.filter { it.network == NetworkKind.MATRIX }
    val ids = matrix.map { it.id }
    val security by remember(ids) {
        securityStates(ids) { id -> flow { emitAll(app.core.get().matrixSecurity(id).stateFlow()) } }
    }.collectAsStateWithLifecycle(initialValue = emptyMap())
    val newer = app.updates?.newer?.collectAsState()?.value
    // Counts the answers: what's left is worked out again.
    var answers by remember { mutableIntStateOf(0) }
    var shown by remember { mutableStateOf<Notice?>(null) }
    LaunchedEffect(security, matrix, newer, answers) {
        // Every account is looked at, so each one's devices are noted.
        val newDevices = matrix.flatMap { account ->
            security[account.id]?.let { notices.newDevices(account.id, it) }.orEmpty().map { Notice.NewDevice(account, it) }
        }
        shown = newDevices.firstOrNull()
            ?: matrix.firstOrNull { account -> security[account.id]?.let { notices.shouldRemind(account.id, it) } == true }?.let(Notice::VerifyThis)
            ?: newer?.let(Notice::Update)
    }
    val scope = rememberCoroutineScope()
    when (val notice = shown) {
        null -> Unit
        is Notice.NewDevice -> {
            val (account, device) = notice
            NoticeCard(
                Icons.Default.Warning,
                stringResource(Res.string.notice_new_device, device.name ?: device.deviceId, account.userId),
                urgent = true,
            ) {
                TextButton(onClick = {
                    notices.answered(account.id, device.deviceId)
                    answers++
                    actions.signOutDevice(account.id, device.deviceId)
                }) { Text(stringResource(Res.string.notice_new_device_no)) }
                TextButton(onClick = {
                    notices.answered(account.id, device.deviceId)
                    answers++
                    scope.launch {
                        try {
                            app.pendingVerification.value = account.id to app.core.get().matrixSecurity(account.id).verifyDevice(device.deviceId)
                            actions.openSecurity(account.id)
                        } catch (e: CoreException) {
                            app.platform.toast(e.userMessage(), long = true)
                        }
                    }
                }) { Text(stringResource(Res.string.notice_new_device_yes)) }
            }
        }
        is Notice.VerifyThis -> NoticeCard(
            Icons.Default.Lock,
            if (matrix.size > 1) {
                stringResource(Res.string.notice_verify_account, notice.account.userId)
            } else {
                stringResource(Res.string.notice_verify)
            },
        ) {
            TextButton(onClick = {
                notices.remindLater(notice.account.id)
                answers++
            }) { Text(stringResource(Res.string.notice_later)) }
            TextButton(onClick = { actions.openSecurity(notice.account.id) }) { Text(stringResource(Res.string.notice_verify_action)) }
        }
        is Notice.Update -> NoticeCard(Icons.Default.Info, stringResource(Res.string.update_available, notice.version)) {
            TextButton(onClick = { app.updates?.dismiss(notice.version) }) { Text(stringResource(Res.string.notice_later)) }
            TextButton(onClick = { app.platform.openInBrowser(UpdateChecks.DOWNLOAD_URL) }) { Text(stringResource(Res.string.update_download)) }
        }
    }
}

/** The state of each account in [ids], as far as it's known. */
private fun securityStates(ids: List<String>, of: (String) -> Flow<SecurityState>): Flow<Map<String, SecurityState>> {
    if (ids.isEmpty()) return flowOf(emptyMap())
    val states = ids.map { id ->
        of(id).map<SecurityState, Pair<String, SecurityState>?> { id to it }.catch { emit(null) }.onStart { emit(null) }
    }
    return combine(states) { all -> all.filterNotNull().toMap() }
}

@Composable
private fun NoticeCard(icon: ImageVector, text: String, urgent: Boolean = false, buttons: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        color = if (urgent) colors.errorContainer else colors.secondaryContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp)) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
                Text(text, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f).padding(start = 12.dp))
            }
            Row(modifier = Modifier.align(Alignment.End).padding(end = 4.dp)) { buttons() }
        }
    }
}
