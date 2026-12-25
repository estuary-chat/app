package chat.estuary.push

import android.content.Context
import android.os.Build
import android.util.Log
import chat.estuary.EstuaryApplication
import chat.estuary.core.Account
import chat.estuary.core.CoreState
import chat.estuary.core.NetworkKind
import chat.estuary.core.PushTarget
import chat.estuary.core.incomingMessages
import chat.estuary.prefs.PushDelivery
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailabilityLight
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.unifiedpush.android.connector.UnifiedPush
import java.net.HttpURLConnection
import java.net.URL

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

    /** Estuary's push gateway, which holds the Firebase key. */
    private const val FIREBASE_GATEWAY = "https://estuary.devs.surf/_matrix/push/v1/notify"

    /** UnifiedPush's public Matrix gateway, for distributors without one of their own. */
    private const val UNIFIED_PUSH_GATEWAY = "https://matrix.gateway.unifiedpush.org/_matrix/push/v1/notify"

    /** This installation's Firebase id, once Firebase said it's registered. */
    private const val KEY_FIREBASE_ID = "firebase_id"

    /** Until 0.9.0: the registration token, which Firebase replaced with that id. */
    private const val KEY_OLD_TOKEN = "firebase_token"
    private const val KEY_ENDPOINT = "unified_push_endpoint"
    private const val KEY_GATEWAY = "unified_push_gateway"

    /**
     * Every push address of this phone that a homeserver may still have: a new one replaces these.
     * An account's servers list all its phones' addresses, without saying whose is whose.
     */
    private const val KEY_REGISTERED = "registered_addresses"

    private val _ready = MutableStateFlow(false)

    /** Push works now (an id or endpoint is registered): the background connection can rest. */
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
     * Brings push in line with the preference: asks for a Firebase id or a UnifiedPush endpoint
     * (the first time they arrive later, in [onFirebaseRegistered] and [onNewEndpoint]), then tells
     * every Matrix account's server.
     */
    suspend fun sync(app: EstuaryApplication) = syncing.withLock { syncNow(app) }

    private val syncing = Mutex()

    private suspend fun syncNow(app: EstuaryApplication) {
        val delivery = app.prefs.current.pushDelivery
        val store = stored(app)
        val before = store.getStringSet(KEY_REGISTERED, null).orEmpty() +
            listOfNotNull(store.getString(KEY_OLD_TOKEN, null), store.getString(KEY_FIREBASE_ID, null), store.getString(KEY_ENDPOINT, null))
        val target = when (delivery) {
            PushDelivery.Firebase -> {
                unregisterUnifiedPush(app)
                registerFirebase(app)?.let { PushTarget(APP_FIREBASE, it, FIREBASE_GATEWAY, deviceName()) }
            }
            PushDelivery.UnifiedPush -> {
                unregisterFirebase(app)
                registerUnifiedPush(app)
                val endpoint = store.getString(KEY_ENDPOINT, null)
                val gateway = store.getString(KEY_GATEWAY, null)
                if (endpoint != null && gateway != null) PushTarget(APP_UNIFIED_PUSH, endpoint, gateway, deviceName()) else null
            }
            PushDelivery.Connection -> {
                unregisterUnifiedPush(app)
                unregisterFirebase(app)
                null
            }
        }
        // Noted before the servers hear of it, so it's found again whatever happens next.
        val known = before + listOfNotNull(target?.pushkey)
        store.edit().putStringSet(KEY_REGISTERED, known).remove(KEY_OLD_TOKEN).apply()
        if (target == null && delivery != PushDelivery.Connection) {
            // Its address is still to come: until then what's registered stays.
            _ready.value = false
            return
        }
        val core = app.core.get()
        val accounts = app.core.state.first { it !is CoreState.Starting } as? CoreState.Running
        val matrix = accounts?.accounts.orEmpty().filter { it.network == NetworkKind.MATRIX }
        var told = accounts != null
        for (account in matrix) {
            try {
                core.setPush(account.id, target, (known - setOfNotNull(target?.pushkey)).toList())
            } catch (e: Exception) {
                told = false
                Log.w(TAG, "cannot set up push for a Matrix account", e)
            }
        }
        if (told) store.edit().putStringSet(KEY_REGISTERED, setOfNotNull(target?.pushkey)).apply()
        val registered = told && target != null && matrix.isNotEmpty()
        _ready.value = registered
    }

    /**
     * Firebase registered this installation: the servers hear of its id. It says so again at every
     * start, mostly with nothing new.
     */
    fun onFirebaseRegistered(app: EstuaryApplication, installationId: String) {
        val store = stored(app)
        if (store.getString(KEY_FIREBASE_ID, null) == installationId && ready.value) return
        store.edit().putString(KEY_FIREBASE_ID, installationId).apply()
        app.appScope.launchSync(app)
    }

    /** In the system's log, to see that push works: a sync could bring the same message. */
    fun logArrival(from: String) {
        Log.i(TAG, "a push arrived through $from")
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

    /** The latest messages to notify, from every account: sync may bring one before its push. */
    private val arrived = RecentIds(limit = 100)

    /** Keeps [arrived] while the app runs. Once, with the app. */
    fun follow(app: EstuaryApplication) {
        app.appScope.launch {
            // Without a core (the app says so) nothing arrives.
            val core = runCatching { app.core.get() }.getOrNull() ?: return@launch
            core.incomingMessages().collect { arrived.add(it.eventId) }
        }
    }

    /**
     * A push came: the app is up (the core starts with it, and sync brings the message), so wait
     * a little for the message to be notified before letting the system put the app away; not at
     * all for one that came already.
     */
    suspend fun awaitDelivery(app: EstuaryApplication, eventId: String?) {
        val wait = deliveryWaitMs(eventId, coreRunning = app.core.state.value is CoreState.Running)
        withTimeoutOrNull(wait) {
            if (eventId != null) arrived.await(eventId) else delay(wait)
        }
    }

    private fun CoroutineScope.launchSync(app: EstuaryApplication, before: suspend () -> Unit = {}) = launch {
        val _ = runCatching { before() }
        runCatching { sync(app) }.onFailure { Log.w(TAG, "cannot set up push", it) }
    }

    /** Asked Firebase to register since the app started; again after it failed. */
    @Volatile
    private var askedFirebase = false

    /** This installation's Firebase id, if it's registered; [onFirebaseRegistered] gets it otherwise. */
    private fun registerFirebase(app: EstuaryApplication): String? {
        if (!firebaseAvailable(app)) return null
        if (!askedFirebase) {
            askedFirebase = true
            val messaging = FirebaseMessaging.getInstance()
            messaging.isAutoInitEnabled = true
            messaging.register().addOnFailureListener {
                askedFirebase = false
                Log.w(TAG, "cannot register with Firebase", it)
            }
        }
        return stored(app).getString(KEY_FIREBASE_ID, null)
    }

    private fun unregisterFirebase(app: EstuaryApplication) {
        askedFirebase = false
        if (FirebaseApp.getApps(app).isEmpty()) return
        val messaging = FirebaseMessaging.getInstance()
        if (!messaging.isAutoInitEnabled && stored(app).getString(KEY_FIREBASE_ID, null) == null) return
        stored(app).edit().remove(KEY_FIREBASE_ID).apply()
        val _ = runCatching {
            messaging.isAutoInitEnabled = false
            messaging.unregister()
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

/**
 * How long a push may keep the app up: long enough to start the core and sync; for one without a
 * message (only the unread count changed) with the core running already, just a moment.
 */
internal fun deliveryWaitMs(eventId: String?, coreRunning: Boolean): Long =
    if (eventId == null && coreRunning) 2_000 else 15_000

/** The last [limit] ids added. */
internal class RecentIds(private val limit: Int) {
    private val ids = MutableStateFlow(emptyList<String>())

    fun add(id: String) = ids.update { (it - id + id).takeLast(limit) }

    /** Returns once [id] is among them: at once if it is already. */
    suspend fun await(id: String) {
        ids.first { id in it }
    }
}
