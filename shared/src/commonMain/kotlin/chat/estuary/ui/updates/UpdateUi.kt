package chat.estuary.ui.updates

import androidx.compose.foundation.clickable
import androidx.compose.material3.Button
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import chat.estuary.app.LocalApp
import chat.estuary.core.CoreException
import chat.estuary.core.userMessage
import chat.estuary.platform.toast
import chat.estuary.resources.*
import chat.estuary.ui.common.SheetDialog
import chat.estuary.ui.settings.SwitchRow
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/**
 * Asks once whether Estuary may look for newer versions (after installing it, and after updating
 * to the first version that can), and looks while the app is in front if it may.
 */
@Composable
fun UpdatePrompt() {
    val app = LocalApp.current
    val updates = app.updates ?: return
    val lifecycle = LocalLifecycleOwner.current
    LaunchedEffect(updates, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { updates.run() }
    }
    val choice by updates.choice.collectAsState()
    if (choice != null) return
    // An answer, not a dismissal: it isn't asked again.
    SheetDialog(
        onDismissRequest = { updates.choose(false) },
        title = { Text(stringResource(Res.string.update_ask_title)) },
        text = { Text(stringResource(Res.string.update_ask_text)) },
        dismissButton = { TextButton(onClick = { updates.choose(false) }) { Text(stringResource(Res.string.update_ask_no)) } },
        confirmButton = { Button(onClick = { updates.choose(true) }) { Text(stringResource(Res.string.update_ask_yes)) } },
    )
}

/** Settings › About: whether to look for newer versions, and looking now. */
@Composable
fun AboutUpdates() {
    val app = LocalApp.current
    val updates = app.updates ?: return
    val scope = rememberCoroutineScope()
    val choice by updates.choice.collectAsState()
    var checking by remember { mutableStateOf(false) }
    // Found by "Check now" (the notice over the chat list has its own).
    var found by remember { mutableStateOf<String?>(null) }
    SwitchRow(
        title = stringResource(Res.string.update_setting),
        summary = stringResource(Res.string.update_setting_summary),
        checked = choice == true,
        onChange = updates::choose,
    )
    ListItem(
        modifier = Modifier.clickable(enabled = !checking) {
            checking = true
            scope.launch {
                try {
                    found = updates.checkNow()
                    if (found == null) app.platform.toast(Res.string.update_none)
                } catch (e: CoreException) {
                    app.platform.toast(Res.string.update_failed, e.userMessage(), long = true)
                } finally {
                    checking = false
                }
            }
        },
    ) { Text(stringResource(if (checking) Res.string.update_checking else Res.string.update_check_now)) }
    found?.let { version ->
        SheetDialog(
            onDismissRequest = { found = null },
            title = { Text(stringResource(Res.string.update_available, version)) },
            text = { Text(stringResource(Res.string.update_available_text)) },
            dismissButton = { TextButton(onClick = { found = null }) { Text(stringResource(Res.string.notice_later)) } },
            confirmButton = {
                Button(onClick = {
                    found = null
                    app.platform.openInBrowser(chat.estuary.updates.UpdateChecks.DOWNLOAD_URL)
                }) { Text(stringResource(Res.string.update_download)) }
            },
        )
    }
}
