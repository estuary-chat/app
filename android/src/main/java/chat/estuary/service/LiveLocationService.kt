package chat.estuary.service

import chat.estuary.sharedString
import chat.estuary.resources.*
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.IBinder
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import chat.estuary.EstuaryApplication
import chat.estuary.R
import chat.estuary.core.ChatRef
import chat.estuary.core.CoreException
import chat.estuary.core.NetworkKind
import chat.estuary.core.userMessage
import chat.estuary.ui.common.formatTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Shares the user's live location in Matrix rooms while it runs: follows the platform's location
 * service and sends each new place (at most every 10 s), stopping when the chosen time is up or
 * the user stops it (from the chat or the notification). A foreground service, so it keeps going
 * with the app in the background (started while the app is open, as Android requires).
 */
class LiveLocationService : Service() {

    companion object {
        private const val ACTION_START = "chat.estuary.action.LIVE_LOCATION_START"
        private const val ACTION_STOP = "chat.estuary.action.LIVE_LOCATION_STOP"
        private const val ACTION_STOP_ALL = "chat.estuary.action.LIVE_LOCATION_STOP_ALL"
        private const val EXTRA_ACCOUNT = "account"
        private const val EXTRA_NETWORK = "network"
        private const val EXTRA_CHAT = "chat"
        private const val EXTRA_DURATION = "duration"
        private const val CHANNEL = "live_location"
        private const val NOTIFICATION_ID = 4711
        private const val MIN_INTERVAL_MS = 10_000L
        private const val TAG = "LiveLocation"

        private val _active = MutableStateFlow<Map<ChatRef, Long>>(emptyMap())

        /** Chats the user's live location is shared in, and until when (Unix ms). */
        val active: StateFlow<Map<ChatRef, Long>> = _active.asStateFlow()

        private fun intent(context: Context, action: String, chat: ChatRef?) =
            Intent(context, LiveLocationService::class.java).setAction(action).apply {
                chat?.let {
                    putExtra(EXTRA_ACCOUNT, it.accountId)
                    putExtra(EXTRA_NETWORK, it.network.name)
                    putExtra(EXTRA_CHAT, it.id)
                }
            }

        fun start(context: Context, chat: ChatRef, durationMs: Long) {
            ContextCompat.startForegroundService(context, intent(context, ACTION_START, chat).putExtra(EXTRA_DURATION, durationMs))
        }

        fun stop(context: Context, chat: ChatRef) {
            context.startService(intent(context, ACTION_STOP, chat))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val timers = HashMap<ChatRef, Job>()
    private var listener: LocationListener? = null
    private var lastSentMs = 0L
    private var pending: Location? = null
    private var flush: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val chat = chatOf(intent) ?: return START_NOT_STICKY
                val duration = intent.getLongExtra(EXTRA_DURATION, 15 * 60_000L)
                begin(chat, duration)
            }
            ACTION_STOP -> chatOf(intent)?.let { end(it) }
            ACTION_STOP_ALL -> _active.value.keys.forEach { end(it) }
        }
        if (_active.value.isEmpty() && intent?.action != ACTION_START) stopSelf()
        return START_NOT_STICKY
    }

    private fun chatOf(intent: Intent): ChatRef? {
        val account = intent.getStringExtra(EXTRA_ACCOUNT) ?: return null
        val id = intent.getStringExtra(EXTRA_CHAT) ?: return null
        val network = intent.getStringExtra(EXTRA_NETWORK)?.let { n -> NetworkKind.entries.firstOrNull { it.name == n } } ?: return null
        return ChatRef(account, network, id)
    }

    private fun begin(chat: ChatRef, durationMs: Long) {
        val until = System.currentTimeMillis() + durationMs
        _active.update { it + (chat to until) }
        showNotification()
        val app = application as EstuaryApplication
        scope.launch {
            try {
                app.core.get().startLiveLocation(chat, durationMs.toULong(), null)
            } catch (e: CoreException) {
                Toast.makeText(this@LiveLocationService, e.userMessage(), Toast.LENGTH_LONG).show()
                _active.update { it - chat }
                finishIfIdle()
                return@launch
            }
            follow()
            lastSentMs = 0L
            lastLocation()?.let { send(it) }
        }
        timers.remove(chat)?.cancel()
        timers[chat] = scope.launch {
            delay(durationMs)
            end(chat)
        }
    }

    private fun end(chat: ChatRef) {
        if (chat !in _active.value) return
        _active.update { it - chat }
        timers.remove(chat)?.cancel()
        val app = application as EstuaryApplication
        scope.launch {
            val _ = runCatching { app.core.get().stopLiveLocation(chat) }
            finishIfIdle()
        }
        if (_active.value.isNotEmpty()) showNotification()
    }

    private fun finishIfIdle() {
        if (_active.value.isNotEmpty()) return
        listener?.let { getSystemService(LocationManager::class.java)?.removeUpdates(it) }
        listener = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    @SuppressLint("MissingPermission") // Granted before sharing starts.
    private fun follow() {
        if (listener != null) return
        val manager = getSystemService(LocationManager::class.java) ?: return
        val provider = listOf(LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .firstOrNull { manager.hasProvider(it) && manager.isProviderEnabled(it) } ?: return
        val follower = LocationListener { send(it) }
        listener = follower
        val _ = runCatching { manager.requestLocationUpdates(provider, MIN_INTERVAL_MS, 10f, follower, mainLooper) }
    }

    @SuppressLint("MissingPermission")
    private fun lastLocation(): Location? {
        val manager = getSystemService(LocationManager::class.java) ?: return null
        return listOf(LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .filter { manager.hasProvider(it) }
            .mapNotNull { runCatching { manager.getLastKnownLocation(it) }.getOrNull() }
            .maxByOrNull { it.time }
    }

    /**
     * Sends [location], or, within 10 s of the last one sent, the newest place once the 10 s are up
     * (a phone that stops moving gets no other update, so its last place must not be dropped).
     */
    private fun send(location: Location) {
        pending = location
        if (flush?.isActive == true) return
        val wait = (lastSentMs + MIN_INTERVAL_MS - System.currentTimeMillis()).coerceAtLeast(0L)
        val app = application as EstuaryApplication
        flush = scope.launch {
            delay(wait)
            val place = pending ?: return@launch
            pending = null
            lastSentMs = System.currentTimeMillis()
            val core = app.core.get()
            _active.value.keys.forEach { chat ->
                runCatching { core.updateLiveLocation(chat, place.latitude, place.longitude) }
                    .onFailure { Log.w(TAG, "cannot send a live location update: ${it.javaClass.simpleName}") }
            }
        }
    }

    private fun showNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.live_location_channel), NotificationManager.IMPORTANCE_LOW),
        )
        val until = _active.value.values.maxOrNull()
        val stopAll = PendingIntent.getService(
            this,
            0,
            intent(this, ACTION_STOP_ALL, null),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.live_location_sharing))
            .setContentText(until?.let { getString(R.string.live_location_until, formatTime(it.toULong())) })
            .setOngoing(true)
            .addAction(0, sharedString(Res.string.live_location_stop), stopAll)
            .build()
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } catch (_: RuntimeException) {
            // Not allowed now (from the background, or the location permission was taken back):
            // sharing stops rather than crashing the app.
            _active.value.keys.forEach { end(it) }
        }
    }

    override fun onDestroy() {
        listener?.let { getSystemService(LocationManager::class.java)?.removeUpdates(it) }
        scope.cancel()
        super.onDestroy()
    }
}
