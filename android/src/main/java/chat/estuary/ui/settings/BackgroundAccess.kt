package chat.estuary.ui.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import chat.estuary.resources.*
import chat.estuary.ui.common.SheetDialog
import android.Manifest
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import org.jetbrains.compose.resources.stringResource

/** Notifications are allowed (permission granted and not switched off). */
fun Context.notificationsAllowed(): Boolean =
    ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED &&
        NotificationManagerCompat.from(this).areNotificationsEnabled()

/** Exempt from battery optimisation: Android may restart the sync service from the background. */
fun Context.ignoresBatteryOptimizations(): Boolean =
    getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true

private fun Context.batteryExemptionIntent() =
    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:$packageName".toUri())

private fun Context.notificationSettingsIntent() =
    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)

/**
 * Calls may ring full screen (over the lock screen, like a phone call). Android 14 and later let
 * the user turn it off; earlier versions always allow it.
 */
fun Context.fullScreenCallsAllowed(): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
        getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == true

/**
 * Once the app has an account: asks for the notification permission, then for the battery
 * optimisation exemption (without it Android may stop the sync service for good), then for
 * full-screen notifications (calls ringing over the lock screen; a settings page, so it's
 * explained first). Each is asked once; Settings changes them later.
 */
@Composable
fun RequestBackgroundAccessOnce() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("ui", Context.MODE_PRIVATE) }
    var explainFullScreen by remember { mutableStateOf(false) }
    val askFullScreen = {
        if (!context.fullScreenCallsAllowed() && !prefs.getBoolean(KEY_ASKED_FULL_SCREEN, false)) {
            prefs.edit { putBoolean(KEY_ASKED_FULL_SCREEN, true) }
            explainFullScreen = true
        }
    }
    val fullScreen = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { }
    val battery = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { askFullScreen() }
    val askBattery = {
        if (!context.ignoresBatteryOptimizations() && !prefs.getBoolean(KEY_ASKED_BATTERY, false)) {
            prefs.edit { putBoolean(KEY_ASKED_BATTERY, true) }
            try {
                battery.launch(context.batteryExemptionIntent())
            } catch (_: ActivityNotFoundException) {
                askFullScreen()
            }
        } else {
            askFullScreen()
        }
    }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { askBattery() }
    LaunchedEffect(Unit) {
        if (!context.notificationsAllowed() && !prefs.getBoolean(KEY_ASKED_NOTIFICATIONS, false)) {
            prefs.edit { putBoolean(KEY_ASKED_NOTIFICATIONS, true) }
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            askBattery()
        }
    }
    if (explainFullScreen) {
        SheetDialog(
            onDismissRequest = { explainFullScreen = false },
            title = { Text(stringResource(Res.string.full_screen_calls_title)) },
            text = { Text(stringResource(Res.string.full_screen_calls_message)) },
            confirmButton = {
                TextButton(onClick = {
                    explainFullScreen = false
                    try {
                        fullScreen.launch(
                            Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, "package:${context.packageName}".toUri()),
                        )
                    } catch (_: ActivityNotFoundException) {
                    }
                }) { Text(stringResource(Res.string.full_screen_calls_allow)) }
            },
            dismissButton = {
                TextButton(onClick = { explainFullScreen = false }) { Text(stringResource(Res.string.full_screen_calls_later)) }
            },
        )
    }
}

/** Settings rows: notifications and battery optimisation, each opening the system setting. */
@Composable
fun BackgroundAccessRows() {
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    val notificationsOn = remember(refresh) { context.notificationsAllowed() }
    val unrestricted = remember(refresh) { context.ignoresBatteryOptimizations() }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { refresh++ }
    val open = { intent: Intent ->
        try {
            launcher.launch(intent)
        } catch (_: ActivityNotFoundException) {
        }
    }
    ListItem(
        supportingContent = {
            Text(stringResource(if (notificationsOn) Res.string.settings_notifications_on else Res.string.settings_notifications_off))
        },
        leadingContent = { Icon(Icons.Default.Notifications, contentDescription = null) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable { open(context.notificationSettingsIntent()) },
    ) {
        Text(stringResource(Res.string.settings_notifications))
    }
    ListItem(
        supportingContent = {
            Text(stringResource(if (unrestricted) Res.string.settings_battery_on else Res.string.settings_battery_off))
        },
        leadingContent = { Icon(Icons.Default.Settings, contentDescription = null) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable {
            open(
                if (unrestricted) {
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                } else {
                    context.batteryExemptionIntent()
                },
            )
        },
    ) {
        Text(stringResource(Res.string.settings_battery))
    }
}

private const val KEY_ASKED_NOTIFICATIONS = "asked_notifications"
private const val KEY_ASKED_BATTERY = "asked_battery"
private const val KEY_ASKED_FULL_SCREEN = "asked_full_screen"
