package chat.estuary.scheduled

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import chat.estuary.EstuaryApplication
import kotlinx.coroutines.launch

/**
 * Scheduled messages' [Wakeups] on Android: an alarm, exact when the user lets the app set exact
 * alarms (else Android may hold it a while). It wakes [ScheduledSendReceiver].
 */
class AlarmWakeups(private val context: Context) : Wakeups {
    private val alarms get() = context.getSystemService(AlarmManager::class.java)

    override fun set(atMs: Long?) {
        val alarms = alarms ?: return
        val wake = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, ScheduledSendReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        when {
            atMs == null -> alarms.cancel(wake)
            exact -> alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, wake)
            else -> alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, wake)
        }
    }

    override val exact: Boolean get() = alarms?.canScheduleExactAlarms() == true

    override fun requestExact() {
        val _ = runCatching {
            context.startActivity(
                Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, android.net.Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}

/** The alarm for scheduled messages: sends what's due. */
class ScheduledSendReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as EstuaryApplication
        val pending = goAsync()
        app.appScope.launch {
            try {
                app.scheduled.sendDue()
            } finally {
                pending.finish()
            }
        }
    }
}
