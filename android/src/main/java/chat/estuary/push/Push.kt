package chat.estuary.push

import android.content.Context
import android.os.Build
import android.util.Log
import chat.estuary.EstuaryApplication
import chat.estuary.core.Account
import chat.estuary.core.CoreState
import chat.estuary.core.EstuaryCore
import chat.estuary.core.IncomingMessage
import chat.estuary.core.IncomingMessageListener
import chat.estuary.core.NetworkKind
import chat.estuary.core.PushTarget
import chat.estuary.prefs.PushDelivery
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailabilityLight
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.unifiedpush.android.connector.UnifiedPush
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume

/**
 * Push for Matrix: the homeserver asks a push gateway to wake the phone (with only room and event
 * ids), and the app then fetches the message itself and notifies as usual. Through Google's
 * Firebase (the default, via Estuary's gateway on estuary.devs.surf) or a UnifiedPush distributor
 * the user installed (ntfy and others, via its own Matrix gateway). With push working and no
 * WhatsApp account, the always-on background connection isn't needed; WhatsApp has no push for
 * linked devices, so with a WhatsApp account it stays.
 */
object Push {
    /** The push gateway's names for the app (Sygnal's app ids). */
    const val APP_FIREBASE = "chat.estuary"
    const val APP_UNIFIED_PUSH = "chat.estuary.up"
    private val APP_IDS = listOf(APP_FIREBASE, APP_UNIFIED_PUSH)

    /** Estuary's push gateway, which holds the Firebase key. */
    private const val FIREBASE_GATEWAY = "https://estuary.devs.surf/_matrix/push/v1/notify"

    /** UnifiedPush's public Matrix gateway, for distributors without one of their own. */
    private const val UNIFIED_PUSH_GATEWAY = "https://matrix.gateway.unifiedpush.org/_matrix/push/v1/notify"

    /** How long a push keeps the app up for the message to arrive and be notified. */
    private const val DELIVERY_WAIT_MS = 15_000L

    private const val KEY_FIREBASE_TOKEN = "firebase_token"
    private const val KEY_ENDPOINT = "unified_push_endpoint"
    private const val KEY_GATEWAY = "unified_push_gateway"

    private val _ready = MutableStateFlow(false)

    /** Push works now (a token or endpoint is registered): the background connection can rest. */
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    // "push…" settings belong to this phone: they're left out of backups.
    private fun stored(context: Context) = context.getSharedPreferences("push", Context.MODE_PRIVATE)

    /** Firebase is set up in this build (google-services.json) and Google Play services are here. */
    fun firebaseAvailable(context: Context): Boolean =
        FirebaseApp.getApps(context).isNotEmpty() &&
            GoogleApiAvailabilityLight.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS

    /** The UnifiedPush distributors installed (package names). */
    fun distributors(context: Context): List<String> = runCatching { UnifiedPush.getDistributors(context) }.getOrDefault(emptyList())

    /** Whether the always-on connection is needed: WhatsApp, or Matrix without working push. */
    fun connectionNeeded(accounts: List<Account>): Boolean = when {
        accounts.any { it.network == NetworkKind.WHATS_APP } -> true
        accounts.none { it.network == NetworkKind.MATRIX } -> accounts.isNotEmpty()
        else -> !ready.value
    }

    /**
     * Brings push in line with the preference: gets a Firebase token or a UnifiedPush endpoint
     * (that one arrives later, in [onNewEndpoint]), then tells every Matrix account's server.
     */
    suspend fun sync(app: EstuaryApplication) = syncing.withLock { syncNow(app) }

    private val syncing = Mutex()

    private suspend fun syncNow(app: EstuaryApplication) {
        val delivery = app.prefs.current.pushDelivery
        val store = stored(app)
        val target = when (delivery) {
            PushDelivery.Firebase -> {
                unregisterUnifiedPush(app)
                firebaseToken(app)?.let { PushTarget(APP_FIREBASE, it, FIREBASE_GATEWAY, deviceName()) }
            }
            PushDelivery.UnifiedPush -> {
                dropFirebaseToken(app)
                registerUnifiedPush(app)
                val endpoint = store.getString(KEY_ENDPOINT, null)
                val gateway = store.getString(KEY_GATEWAY, null)
                if (endpoint != null && gateway != null) PushTarget(APP_UNIFIED_PUSH, endpoint, gateway, deviceName()) else null
            }
            PushDelivery.Connection -> {
                unregisterUnifiedPush(app)
                dropFirebaseToken(app)
                null
            }
        }
        val core = app.core.get()
        val accounts = app.core.state.first { it !is CoreState.Starting }
        val matrix = (accounts as? CoreState.Running)?.accounts.orEmpty().filter { it.network == NetworkKind.MATRIX }
        var registered = target != null && matrix.isNotEmpty()
        for (account in matrix) {
            try {
                core.setPush(account.id, target, APP_IDS)
            } catch (e: Exception) {
                registered = false
                Log.w(TAG, "cannot set up push for a Matrix account", e)
            }
        }
        _ready.value = registered
    }

    /** Firebase gave a new token: register it (the old one stops working). */
    fun onNewFirebaseToken(app: EstuaryApplication, token: String) {
        stored(app).edit().putString(KEY_FIREBASE_TOKEN, token).apply()
        app.appScope.launchSync(app)
    }

    /** The distributor gave an endpoint: find its Matrix gateway, then register it. */
    fun onNewEndpoint(app: EstuaryApplication, endpoint: String) {
        app.appScope.launchSync(app) {
            val gateway = matrixGateway(endpoint)
            stored(app).edit().putString(KEY_ENDPOINT, endpoint).putString(KEY_GATEWAY, gateway).apply()
        }
    }

    /** The distributor went away (uninstalled, or it unregistered us). */
    fun onUnifiedPushLost(app: EstuaryApplication) {
        stored(app).edit().remove(KEY_ENDPOINT).remove(KEY_GATEWAY).apply()
        app.appScope.launchSync(app)
    }

    /**
     * A push came: the app is up (the core starts with it, and sync brings the message), so wait
     * a little for the message to be notified before letting the system put the app away.
     */
    suspend fun awaitDelivery(app: EstuaryApplication, eventId: String?) {
        withTimeoutOrNull(DELIVERY_WAIT_MS) {
            val core = app.core.get()
            if (eventId != null) {
                core.incoming().first { it.eventId == eventId }
            } else {
                kotlinx.coroutines.delay(DELIVERY_WAIT_MS)
            }
        }
    }

    private fun CoroutineScope.launchSync(app: EstuaryApplication, before: suspend () -> Unit = {}) = launch {
        val _ = runCatching { before() }
        runCatching { sync(app) }.onFailure { Log.w(TAG, "cannot set up push", it) }
    }

    private suspend fun firebaseToken(app: EstuaryApplication): String? {
        if (!firebaseAvailable(app)) return null
        val messaging = FirebaseMessaging.getInstance()
        messaging.isAutoInitEnabled = true
        val token = suspendCancellableCoroutine { continuation ->
            messaging.token.addOnCompleteListener { task ->
                continuation.resume(if (task.isSuccessful) task.result else null)
            }
        }
        token?.let { stored(app).edit().putString(KEY_FIREBASE_TOKEN, it).apply() }
        return token ?: stored(app).getString(KEY_FIREBASE_TOKEN, null)
    }

    private fun dropFirebaseToken(app: EstuaryApplication) {
        if (stored(app).getString(KEY_FIREBASE_TOKEN, null) == null) return
        stored(app).edit().remove(KEY_FIREBASE_TOKEN).apply()
        if (FirebaseApp.getApps(app).isEmpty()) return
        val _ = runCatching {
            FirebaseMessaging.getInstance().isAutoInitEnabled = false
            FirebaseMessaging.getInstance().deleteToken()
        }
    }

    private fun registerUnifiedPush(app: EstuaryApplication) {
        runCatching {
            val chosen = UnifiedPush.getAckDistributor(app)
                ?: distributors(app).firstOrNull()?.also { UnifiedPush.saveDistributor(app, it) }
                ?: return
            Log.i(TAG, "using UnifiedPush distributor $chosen")
            UnifiedPush.register(app, messageForDistributor = "Estuary")
        }.onFailure { Log.w(TAG, "cannot register with UnifiedPush", it) }
    }

    private fun unregisterUnifiedPush(app: EstuaryApplication) {
        if (stored(app).getString(KEY_ENDPOINT, null) == null && UnifiedPush.getAckDistributor(app) == null) return
        stored(app).edit().remove(KEY_ENDPOINT).remove(KEY_GATEWAY).apply()
        val _ = runCatching { UnifiedPush.unregister(app) }
    }

    /**
     * The Matrix gateway for a UnifiedPush endpoint: the distributor's own server says if it has
     * one (`{"unifiedpush":{"gateway":"matrix"}}`); otherwise UnifiedPush's public one.
     */
    private suspend fun matrixGateway(endpoint: String): String = withContext(Dispatchers.IO) {
        runCatching {
            val url = URL(endpoint)
            val own = URL(url.protocol, url.host, url.port, "/_matrix/push/v1/notify")
            val connection = own.openConnection() as HttpURLConnection
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            try {
                val body = connection.inputStream.use { it.readBytes().decodeToString() }
                val gateway = JSONObject(body).optJSONObject("unifiedpush")?.optString("gateway")
                if (gateway == "matrix") own.toString() else null
            } finally {
                connection.disconnect()
            }
        }.getOrNull() ?: UNIFIED_PUSH_GATEWAY
    }

    private fun deviceName() = "Estuary on ${Build.MODEL}"

    private const val TAG = "Push"
}

/** Messages to notify, from every account (for a push to wait on). */
private fun EstuaryCore.incoming(): Flow<IncomingMessage> = callbackFlow {
    val handle = subscribeIncoming(object : IncomingMessageListener {
        override fun onMessage(message: IncomingMessage) {
            trySend(message)
        }
    })
    awaitClose { handle.cancel(); handle.close() }
}
