package chat.estuary.push

import chat.estuary.EstuaryApplication
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

/**
 * Firebase pushes from Estuary's gateway: a Matrix message waits (only its room and event ids
 * come; the app fetches it). Runs on Firebase's own thread, which may wait a little.
 */
class FirebasePushService : FirebaseMessagingService() {
    private val app get() = application as EstuaryApplication

    override fun onRegistered(installationId: String) = Push.onFirebaseRegistered(app, installationId)

    override fun onMessageReceived(message: RemoteMessage) {
        Push.logArrival("Firebase")
        runBlocking { Push.awaitDelivery(app, message.data["event_id"]?.takeIf { it.isNotEmpty() }) }
    }
}

/** UnifiedPush: the distributor's endpoint, and Matrix pushes through its gateway. */
class UnifiedPushService : PushService() {
    private val app get() = application as EstuaryApplication

    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) = Push.onNewEndpoint(app, endpoint.url)

    override fun onMessage(message: PushMessage, instance: String) {
        Push.logArrival("UnifiedPush")
        // The Matrix push as the homeserver sent it: {"notification": {"event_id": …, …}}.
        val eventId = runCatching {
            JSONObject(message.content.decodeToString()).optJSONObject("notification")?.optString("event_id")
        }.getOrNull()?.takeIf { it.isNotEmpty() }
        app.appScope.launch { Push.awaitDelivery(app, eventId) }
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) = Push.onUnifiedPushLost(app)

    override fun onUnregistered(instance: String) = Push.onUnifiedPushLost(app)
}
