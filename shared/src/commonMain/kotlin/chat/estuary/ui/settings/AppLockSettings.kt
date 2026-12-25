package chat.estuary.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import chat.estuary.prefs.AppPrefs
import chat.estuary.prefs.AppPrefsStore
import chat.estuary.privacy.PasscodeLock
import chat.estuary.privacy.SetPasscodeDialog
import chat.estuary.resources.Res
import chat.estuary.resources.prefs_app_lock
import chat.estuary.resources.prefs_app_lock_delay
import chat.estuary.resources.prefs_app_lock_delay_summary
import chat.estuary.resources.prefs_app_lock_summary_passcode
import chat.estuary.resources.prefs_delay_1
import chat.estuary.resources.prefs_delay_30
import chat.estuary.resources.prefs_delay_5
import chat.estuary.resources.prefs_delay_now
import chat.estuary.resources.prefs_passcode
import chat.estuary.resources.prefs_passcode_summary_off
import chat.estuary.resources.prefs_passcode_summary_on
import org.jetbrains.compose.resources.stringResource
import kotlin.math.abs

/** How long the app may be out of sight before it locks again, in seconds. */
private val LOCK_DELAYS = listOf(0, 60, 300, 1800)

/** Settings › Privacy: "Lock after" (Android and the desktop). */
@Composable
fun AppLockDelayRow(prefs: AppPrefs, store: AppPrefsStore) {
    ChoiceRow(
        title = stringResource(Res.string.prefs_app_lock_delay),
        summary = stringResource(Res.string.prefs_app_lock_delay_summary),
        options = LOCK_DELAYS,
        // A delay stored by an older or newer version shows as the nearest choice.
        selected = LOCK_DELAYS.minBy { abs(it - prefs.appLockDelaySeconds) },
        label = { seconds ->
            when (seconds) {
                0 -> stringResource(Res.string.prefs_delay_now)
                60 -> stringResource(Res.string.prefs_delay_1)
                300 -> stringResource(Res.string.prefs_delay_5)
                else -> stringResource(Res.string.prefs_delay_30)
            }
        },
        onSelect = { seconds -> store.update { it.copy(appLockDelaySeconds = seconds) } },
    )
}

/**
 * Settings › Privacy where the lock is a passcode of Estuary's own (the desktop): the passcode
 * (for the app lock and locked chats), the app lock, and when it locks again.
 */
@Composable
fun PasscodeLockRows(lock: PasscodeLock, prefs: AppPrefs, store: AppPrefsStore) {
    val passcodeSet by lock.passcodeSet.collectAsState()
    // Setting a passcode, then (when it came from the switch) turning the lock on.
    var setting by rememberSaveable { mutableStateOf<SetPasscode?>(null) }

    ListItem(
        supportingContent = {
            Text(stringResource(if (passcodeSet) Res.string.prefs_passcode_summary_on else Res.string.prefs_passcode_summary_off))
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable { setting = if (passcodeSet) SetPasscode.Change else SetPasscode.New },
    ) { Text(stringResource(Res.string.prefs_passcode)) }
    SwitchRow(
        title = stringResource(Res.string.prefs_app_lock),
        summary = stringResource(Res.string.prefs_app_lock_summary_passcode),
        checked = prefs.appLock && passcodeSet,
        onChange = { on ->
            when {
                !on -> lock.disable()
                passcodeSet -> lock.enable()
                else -> setting = SetPasscode.ThenLock
            }
        },
    )
    if (prefs.appLock && passcodeSet) AppLockDelayRow(prefs, store)
    setting?.let { kind ->
        SetPasscodeDialog(lock, change = kind == SetPasscode.Change) { set ->
            setting = null
            if (set && kind == SetPasscode.ThenLock) lock.enable()
        }
    }
}

private enum class SetPasscode { New, Change, ThenLock }
