package chat.estuary.privacy

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import chat.estuary.resources.Res
import chat.estuary.resources.action_cancel
import chat.estuary.resources.app_lock_locked_summary_passcode
import chat.estuary.resources.app_lock_locked_title
import chat.estuary.resources.app_lock_unlock
import chat.estuary.resources.app_name
import chat.estuary.resources.passcode_again
import chat.estuary.resources.passcode_change_title
import chat.estuary.resources.passcode_current
import chat.estuary.resources.passcode_label
import chat.estuary.resources.passcode_mismatch
import chat.estuary.resources.passcode_new
import chat.estuary.resources.passcode_remove
import chat.estuary.resources.passcode_remove_hint
import chat.estuary.resources.passcode_save
import chat.estuary.resources.passcode_set_text
import chat.estuary.resources.passcode_set_title
import chat.estuary.resources.passcode_too_short
import chat.estuary.resources.passcode_wait
import chat.estuary.resources.passcode_wrong
import chat.estuary.ui.common.SheetDialog
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/**
 * Shows [content] while [lock] is open, else the lock screen; and, over it, the passcode prompt
 * for a locked chat. Locked, [content] leaves the composition (as on Android): what it keeps with
 * `rememberSaveable` comes back on unlocking.
 */
@Composable
fun PasscodeLockHost(lock: PasscodeLock, content: @Composable () -> Unit) {
    val locked by lock.locked.collectAsState()
    val saved = rememberSaveableStateHolder()
    CompositionLocalProvider(LocalUserCheck provides lock) {
        if (locked) {
            PasscodeLockScreen(lock)
        } else {
            saved.SaveableStateProvider("app", content)
            val pending by lock.pending.collectAsState()
            pending?.let { check -> PasscodePrompt(lock, check.title) { passed -> lock.finishCheck(passed) } }
        }
    }
}

/**
 * A passcode field: hidden characters, Enter to [onDone]; [focus]: focused at once. [onEdit] is
 * called when the user changes it (not when the code does).
 */
@Composable
fun PasscodeField(
    state: TextFieldState,
    onEdit: () -> Unit,
    label: String,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
    error: String? = null,
    focus: Boolean = false,
) {
    val requester = remember { FocusRequester() }
    OutlinedSecureTextField(
        state = state,
        label = { Text(label) },
        isError = error != null,
        supportingText = error?.let { { Text(it) } },
        inputTransformation = { onEdit() },
        // Nothing of it shows, not even the last character typed.
        textObfuscationMode = TextObfuscationMode.Hidden,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
        onKeyboardAction = { onDone() },
        modifier = modifier.fillMaxWidth().focusRequester(requester),
    )
    if (focus) LaunchedEffect(Unit) { requester.requestFocus() }
}

/** The message for a try that failed, if it did. */
@Composable
private fun verdictText(verdict: PasscodeLock.Verdict?): String? = when (verdict) {
    PasscodeLock.Verdict.Wrong -> stringResource(Res.string.passcode_wrong)
    is PasscodeLock.Verdict.Wait -> stringResource(Res.string.passcode_wait, verdict.seconds)
    else -> null
}

@Composable
private fun PasscodeLockScreen(lock: PasscodeLock) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val passcode = remember { TextFieldState() }
    var verdict by remember { mutableStateOf<PasscodeLock.Verdict?>(null) }
    var busy by remember { mutableStateOf(false) }
    val unlock = {
        if (!busy && passcode.text.isNotEmpty()) {
            busy = true
            scope.launch {
                verdict = lock.unlock(passcode.text.toString())
                if (verdict != PasscodeLock.Verdict.Right) passcode.clearText()
                busy = false
            }
        }
    }
    Surface(Modifier.fillMaxSize(), color = colors.background) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.fillMaxSize().padding(32.dp),
        ) {
            Icon(Icons.Default.Lock, contentDescription = null, tint = colors.primary, modifier = Modifier.size(48.dp))
            Spacer(Modifier.height(16.dp))
            Text(
                stringResource(Res.string.app_lock_locked_title, stringResource(Res.string.app_name)),
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(Res.string.app_lock_locked_summary_passcode),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(24.dp))
            PasscodeField(
                state = passcode,
                onEdit = { verdict = null },
                label = stringResource(Res.string.passcode_label),
                onDone = unlock,
                error = verdictText(verdict),
                focus = true,
                modifier = Modifier.widthIn(max = 320.dp),
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = unlock, enabled = !busy && passcode.text.isNotEmpty()) { Text(stringResource(Res.string.app_lock_unlock)) }
        }
    }
}

/** Asks for the passcode, titled [title]; [onResult] says whether it was given. */
@Composable
fun PasscodePrompt(lock: PasscodeLock, title: String, onResult: (Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    val passcode = remember { TextFieldState() }
    var verdict by remember { mutableStateOf<PasscodeLock.Verdict?>(null) }
    var busy by remember { mutableStateOf(false) }
    val confirm = {
        if (!busy && passcode.text.isNotEmpty()) {
            busy = true
            scope.launch {
                val result = lock.verify(passcode.text.toString())
                busy = false
                if (result == PasscodeLock.Verdict.Right) {
                    onResult(true)
                } else {
                    verdict = result
                    passcode.clearText()
                }
            }
        }
    }
    SheetDialog(
        onDismissRequest = { onResult(false) },
        title = { Text(title) },
        text = {
            PasscodeField(
                state = passcode,
                onEdit = { verdict = null },
                label = stringResource(Res.string.passcode_label),
                onDone = confirm,
                error = verdictText(verdict),
                focus = true,
            )
        },
        confirmButton = { TextButton(onClick = confirm, enabled = !busy && passcode.text.isNotEmpty()) { Text(stringResource(Res.string.app_lock_unlock)) } },
        dismissButton = { TextButton(onClick = { onResult(false) }) { Text(stringResource(Res.string.action_cancel)) } },
    )
}

/**
 * Sets a passcode, or with [change] replaces it (asking for the current one first, and offering
 * to remove it). [onDone] says whether a passcode was set.
 */
@Composable
fun SetPasscodeDialog(lock: PasscodeLock, change: Boolean, onDone: (Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    val current = remember { TextFieldState() }
    val first = remember { TextFieldState() }
    val second = remember { TextFieldState() }
    var currentVerdict by remember { mutableStateOf<PasscodeLock.Verdict?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val tooShort = stringResource(Res.string.passcode_too_short, PasscodeLock.MIN_LENGTH)
    val mismatch = stringResource(Res.string.passcode_mismatch)
    var removing by remember { mutableStateOf(false) }
    val save = save@{
        if (busy) return@save
        error = when {
            first.text.length < PasscodeLock.MIN_LENGTH -> tooShort
            first.text.toString() != second.text.toString() -> mismatch
            else -> null
        }
        if (error != null || (change && current.text.isEmpty())) return@save
        busy = true
        scope.launch {
            if (change) {
                val verdict = lock.verify(current.text.toString())
                if (verdict != PasscodeLock.Verdict.Right) {
                    currentVerdict = verdict
                    current.clearText()
                    busy = false
                    return@launch
                }
            }
            lock.setPasscode(first.text.toString())
            busy = false
            onDone(true)
        }
    }
    SheetDialog(
        onDismissRequest = { onDone(false) },
        title = { Text(stringResource(if (change) Res.string.passcode_change_title else Res.string.passcode_set_title)) },
        text = {
            Column {
                if (!change) {
                    Text(stringResource(Res.string.passcode_set_text), style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(12.dp))
                } else {
                    PasscodeField(
                        state = current,
                        onEdit = { currentVerdict = null },
                        label = stringResource(Res.string.passcode_current),
                        onDone = save,
                        error = verdictText(currentVerdict),
                        focus = true,
                    )
                }
                PasscodeField(
                    state = first,
                    onEdit = { error = null },
                    label = stringResource(Res.string.passcode_new),
                    onDone = save,
                    focus = !change,
                )
                PasscodeField(
                    state = second,
                    onEdit = { error = null },
                    label = stringResource(Res.string.passcode_again),
                    onDone = save,
                    error = error,
                )
                if (change) {
                    TextButton(onClick = { removing = true }) {
                        Text(stringResource(Res.string.passcode_remove), color = MaterialTheme.colorScheme.error)
                    }
                    Text(
                        stringResource(Res.string.passcode_remove_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = save, enabled = !busy) { Text(stringResource(Res.string.passcode_save)) } },
        dismissButton = { TextButton(onClick = { onDone(false) }) { Text(stringResource(Res.string.action_cancel)) } },
    )
    if (removing) {
        // Only with the current passcode.
        PasscodePrompt(lock, stringResource(Res.string.passcode_remove)) { passed ->
            removing = false
            if (passed) {
                lock.removePasscode()
                onDone(false)
            }
        }
    }
}

