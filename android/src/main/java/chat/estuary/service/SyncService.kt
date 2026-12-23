package chat.estuary.service

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import chat.estuary.EstuaryApplication
import chat.estuary.MainActivity
import chat.estuary.R
import chat.estuary.core.ConnectionState
import chat.estuary.core.CoreState
import chat.estuary.notifications.ChatNotifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.time.Duration

/**
 * The long-running `specialUse` foreground service that keeps the core's connections open
 * (Matrix sync and the WhatsApp socket) and posts message notifications. Estuary has no push
 * server, so without it nothing arrives while the app is closed: Android 15+ cuts the network of
 * background apps within seconds and freezes them.
 *
 * It runs while at least one account exists (or while WhatsApp linking holds it, see [keepAlive]).
 * The app starts it when opened, [BootReceiver] after a reboot or update, and Android restarts it
 * after killing the process (START_STICKY; needs the battery optimisation exemption that
 * onboarding asks for). It also tells the core to reconnect when the device changes networks.
 */
class SyncService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val app get() = application as EstuaryApplication

    private var releaseJob: Job? = null
    private var started = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification(Status.Connecting),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } catch (e: IllegalStateException) {
            // Android restarting the service in the background (after killing the app) without
            // the battery exemption: it may not run in the foreground then
            // (ForegroundServiceStartNotAllowedException), which used to crash the app. Opening
            // the app starts it again.
            Log.w(TAG, "cannot run in the foreground", e)
            if (!started) stopSelf()
            return START_NOT_STICKY
        } catch (e: SecurityException) {
            Log.w(TAG, "cannot run in the foreground", e)
            if (!started) stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_KEEP_ALIVE -> {
                releaseJob?.cancel()
                held.value = true
            }
            ACTION_RELEASE -> {
                releaseJob?.cancel()
                val delayMs = intent.getLongExtra(EXTRA_DELAY_MS, 0)
                releaseJob = scope.launch {
                    delay(delayMs)
                    held.value = false
                }
            }
        }
        if (!started) {
            started = true
            run()
        }
        return START_STICKY
    }

    private fun run() {
        app.messageNotifier.start(scope)
        // Status in the ongoing notification; stop once there is nothing to keep connected.
        scope.launch {
            combine(app.core.state, held) { state, held -> state to held }.collect { (state, held) ->
                when (state) {
                    is CoreState.Running -> {
                        if (state.accounts.isEmpty() && !held) {
                            stopSelf()
                            return@collect
                        }
                        update(status(state))
                    }
                    is CoreState.Failed -> update(Status.Problem)
                    CoreState.Starting -> update(Status.Connecting)
                }
            }
        }
        watchNetwork()
    }

    private fun status(state: CoreState.Running): Status {
        val connections = state.accounts.map { it.connection }
        return when {
            connections.isEmpty() -> Status.Connecting
            connections.any { it is ConnectionState.Error || it is ConnectionState.SignedOut } -> Status.Problem
            connections.all { it is ConnectionState.Connected } -> Status.Connected
            connections.any { it is ConnectionState.Offline } -> Status.Offline
            else -> Status.Connecting
        }
    }

    private var lastStatus: Status? = null

    private fun update(status: Status) {
        if (status == lastStatus) return
        lastStatus = status
        try {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification(status))
        } catch (_: SecurityException) {
            // Notifications are off; the service keeps running without a visible notification.
        }
    }

    /** Reconnects every account right away when the default network changes. */
    private fun watchNetwork() {
        val connectivity = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var current: Network? = null

            override fun onAvailable(network: Network) {
                val previous = current
                current = network
                // The first callback reports the network we already had.
                if (previous == null || previous == network) return
                scope.launch {
                    try {
                        app.core.get().reconnect()
                    } catch (e: Exception) {
                        Log.w(TAG, "cannot reconnect", e)
                    }
                }
            }
        }
        try {
            connectivity.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        } catch (e: RuntimeException) {
            Log.w(TAG, "cannot watch network changes", e)
        }
    }

    override fun onDestroy() {
        networkCallback?.let { callback ->
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback)
        }
        scope.cancel()
        super.onDestroy()
    }

    private enum class Status(val title: Int) {
        Connecting(R.string.service_connecting),
        Connected(R.string.service_connected),
        Offline(R.string.service_offline),
        Problem(R.string.service_problem),
    }

    private fun notification(status: Status) = NotificationCompat.Builder(this, ChatNotifier.CHANNEL_CONNECTION)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(getString(status.title))
        .setContentText(getString(R.string.service_text))
        .setOngoing(true)
        .setSilent(true)
        .setShowWhen(false)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .setContentIntent(
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            ),
        )
        .build()

    companion object {
        /** WhatsApp linking keeps the service up before the account exists (and [stop] off). */
        private val held = MutableStateFlow(false)

        private const val TAG = "SyncService"
        private const val NOTIFICATION_ID = 0x5e1
        private const val ACTION_START = "chat.estuary.action.START_SYNC"
        private const val ACTION_KEEP_ALIVE = "chat.estuary.action.KEEP_ALIVE"
        private const val ACTION_RELEASE = "chat.estuary.action.RELEASE"
        private const val EXTRA_DELAY_MS = "chat.estuary.extra.DELAY_MS"

        /** Starts the service (if not running). Allowed from the foreground, at boot, and with the battery exemption. */
        fun start(context: Context) = send(context, ACTION_START)

        /** Stops it: push brings the messages now (Matrix only, push working). */
        fun stop(context: Context) {
            if (held.value) return
            val _ = runCatching { context.stopService(Intent(context, SyncService::class.java)) }
        }

        /** Keeps the service up even without accounts, until [release] (WhatsApp linking). */
        fun keepAlive(context: Context) = send(context, ACTION_KEEP_ALIVE)

        /** Ends [keepAlive] after [delay] (e.g. to let a history import finish). */
        fun release(context: Context, delay: Duration = Duration.ZERO) {
            context.startServiceSafely(
                Intent(context, SyncService::class.java)
                    .setAction(ACTION_RELEASE)
                    .putExtra(EXTRA_DELAY_MS, delay.inWholeMilliseconds.coerceAtLeast(0)),
            )
        }

        private fun send(context: Context, action: String) =
            context.startServiceSafely(Intent(context, SyncService::class.java).setAction(action))

        private fun Context.startServiceSafely(intent: Intent) {
            try {
                ContextCompat.startForegroundService(this, intent)
            } catch (e: IllegalStateException) {
                // Not allowed from the background (ForegroundServiceStartNotAllowedException).
                Log.w(TAG, "cannot start the foreground service", e)
            }
        }
    }
}
