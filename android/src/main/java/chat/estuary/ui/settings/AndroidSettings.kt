package chat.estuary.ui.settings

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.estuary.EstuaryApplication
import chat.estuary.prefs.AppPrefs
import chat.estuary.prefs.AppPrefsStore
import chat.estuary.prefs.PushDelivery
import chat.estuary.privacy.LocalLockPrompt
import chat.estuary.push.Push
import chat.estuary.resources.Res
import chat.estuary.resources.*
import chat.estuary.ui.common.SheetDialog
import org.jetbrains.compose.resources.stringResource

/** Android's own settings: battery and notification access, push, full-screen calls, app lock. */
class AndroidSettings(private val app: EstuaryApplication) : PlatformSettings {

    /** Notifications, battery and full-screen calls, asked for once. */
    @Composable
    override fun StartupPrompts() = RequestBackgroundAccessOnce()

    @Composable
    override fun BackgroundSection() {
        SectionTitle(stringResource(Res.string.settings_background))
        SettingsCard { BackgroundAccessRows() }
    }

    /** How Matrix messages arrive while Estuary isn't open: Firebase, UnifiedPush or the connection. */
    @Composable
    override fun PushRow(prefs: AppPrefs, store: AppPrefsStore) {
        val context = LocalContext.current
        val firebase = remember { Push.firebaseAvailable(context) }
        val unifiedPush = remember { Push.distributors(context).isNotEmpty() }
        val options = PushDelivery.entries.filter {
            when (it) {
                PushDelivery.Firebase -> firebase
                PushDelivery.UnifiedPush -> unifiedPush
                PushDelivery.Connection -> true
            }
        }
        val effective = prefs.pushDelivery.takeIf { it in options } ?: PushDelivery.Connection
        ChoiceRow(
            title = stringResource(Res.string.prefs_push),
            summary = stringResource(
                when (effective) {
                    PushDelivery.Firebase -> Res.string.prefs_push_summary_firebase
                    PushDelivery.UnifiedPush -> Res.string.prefs_push_summary_unified
                    PushDelivery.Connection ->
                        if (effective == prefs.pushDelivery) Res.string.prefs_push_summary_connection else Res.string.prefs_push_summary_unavailable
                },
            ),
            options = options,
            selected = effective,
            label = {
                stringResource(
                    when (it) {
                        PushDelivery.Firebase -> Res.string.prefs_push_firebase
                        PushDelivery.UnifiedPush -> Res.string.prefs_push_unified
                        PushDelivery.Connection -> Res.string.prefs_push_connection
                    },
                )
            },
            onSelect = { choice -> store.update { it.copy(pushDelivery = choice) } },
        )
    }

    /**
     * Android 14+ lets an app ring full screen only with "full screen notifications" allowed, which it
     * may not grant an app installed outside Google Play: a row to allow it while it isn't.
     */
    @Composable
    override fun FullScreenCallsRow() {
        val context = LocalContext.current
        // Android 14's check: calling it on Android 12 or 13 crashed this screen (where full-screen
        // calls are always allowed anyway).
        var allowed by remember { mutableStateOf(context.fullScreenCallsAllowed()) }
        androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
            allowed = context.fullScreenCallsAllowed()
        }
        if (allowed) return
        ListItem(
            headlineContent = { Text(stringResource(Res.string.prefs_calls_full_screen)) },
            supportingContent = { Text(stringResource(Res.string.prefs_calls_full_screen_summary)) },
            modifier = Modifier.clickable {
                val _ = runCatching {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                            android.net.Uri.parse("package:" + context.packageName),
                        ),
                    )
                }
            },
        )
    }

    /**
     * The app lock. Turning it on asks for the fingerprint, face or screen lock once (so it can't
     * lock out someone who can't unlock), and explains instead when the phone has no screen lock.
     */
    @Composable
    override fun AppLockRows(prefs: AppPrefs, store: AppPrefsStore) {
        val context = LocalContext.current
        val lock = app.appLock
        val prompt = LocalLockPrompt.current
        val promptError = prompt?.error?.collectAsStateWithLifecycle()?.value
        var explainNoScreenLock by rememberSaveable { mutableStateOf(false) }
        // A failed attempt to turn the lock on is shown here only while this screen is open.
        DisposableEffect(prompt) { onDispose { prompt?.clearError() } }

        SwitchRow(
            title = stringResource(Res.string.prefs_app_lock),
            summary = stringResource(Res.string.prefs_app_lock_summary),
            checked = prefs.appLock,
            enabled = prompt != null,
            onChange = { on ->
                when {
                    !on -> lock.disable()
                    !lock.isDeviceSecure() -> explainNoScreenLock = true
                    else -> prompt?.authenticate(enable = true)
                }
            },
        )
        if (!prefs.appLock && promptError != null) {
            Text(
                promptError,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
            )
        }
        if (prefs.appLock) AppLockDelayRow(prefs, store)

        if (explainNoScreenLock) {
            SheetDialog(
                onDismissRequest = { explainNoScreenLock = false },
                title = { Text(stringResource(Res.string.app_lock_no_screen_lock_title)) },
                text = { Text(stringResource(Res.string.app_lock_no_screen_lock_message)) },
                confirmButton = {
                    TextButton(onClick = {
                        explainNoScreenLock = false
                        val _ = runCatching { context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
                    }) { Text(stringResource(Res.string.app_lock_open_settings)) }
                },
                dismissButton = {
                    TextButton(onClick = { explainNoScreenLock = false }) { Text(stringResource(Res.string.action_cancel)) }
                },
            )
        }
    }
}
