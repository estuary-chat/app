package chat.estuary.ui.security

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import chat.estuary.app.LocalApp
import chat.estuary.resources.*
import chat.estuary.ui.common.SheetDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import chat.estuary.core.MatrixVerification
import chat.estuary.core.VerificationPhase
import chat.estuary.core.phaseFlow
import chat.estuary.core.verificationRequests
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/**
 * Asks whether to verify when another of the user's Matrix sessions requests it, or another
 * person does; [onOpen] shows the verification screen for that account (and person: their user
 * ID, `null` for the user's own sessions).
 */
@Composable
fun IncomingVerificationPrompt(onOpen: (accountId: String, otherUserId: String?) -> Unit) {
    val app = LocalApp.current
    var request by remember { mutableStateOf<Pair<String, MatrixVerification>?>(null) }
    LaunchedEffect(app) {
        app.core.get().verificationRequests().collect { request = it }
    }
    val current = request ?: return
    val other = remember(current) { current.second.otherUserId() }
    val device = remember(current) { current.second.askingDevice() }
    // Answered on another device, taken back or timed out: nothing to ask any more.
    LaunchedEffect(current) {
        current.second.phaseFlow().first { it is VerificationPhase.Done || it is VerificationPhase.Cancelled }
        if (request === current) request = null
        current.second.close()
    }
    SheetDialog(
        onDismissRequest = {},
        title = { Text(stringResource(Res.string.security_request_title)) },
        text = {
            Text(
                when {
                    other != null -> stringResource(Res.string.matrix_request_user_body, other)
                    device != null -> stringResource(Res.string.security_request_device, device)
                    else -> stringResource(Res.string.security_request_body)
                },
            )
        },
        confirmButton = {
            TextButton(onClick = {
                app.pendingVerification.value = current
                request = null
                onOpen(current.first, other)
            }) { Text(stringResource(Res.string.security_start)) }
        },
        dismissButton = {
            TextButton(onClick = {
                request = null
                app.appScope.launch {
                    // So the other side doesn't keep waiting.
                    val _ = runCatching { current.second.cancel() }
                    current.second.close()
                }
            }) { Text(stringResource(Res.string.action_cancel)) }
        },
    )
}
