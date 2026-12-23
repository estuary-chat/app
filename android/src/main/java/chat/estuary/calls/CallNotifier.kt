package chat.estuary.calls

import chat.estuary.sharedString
import chat.estuary.resources.*
import chat.estuary.notifications.from
import chat.estuary.notifications.writeTo
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import chat.estuary.EstuaryApplication
import chat.estuary.R
import chat.estuary.core.ChatRef
import chat.estuary.core.CoreState
import chat.estuary.core.IncomingCall
import chat.estuary.core.NetworkKind
import chat.estuary.core.WhatsAppRingEnd
import chat.estuary.core.callStateFlow
import chat.estuary.core.ownCallFlow
import chat.estuary.core.incomingCalls
import chat.estuary.core.whatsAppRingEndFlow
import chat.estuary.notifications.ChatTarget
import chat.estuary.notifications.openIntent
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Calls others start in Matrix rooms, while Matrix calls are on, and WhatsApp calls while they're
 * made in Estuary ([WhatsAppCalls.ringsHere]): a direct chat's call, and a WhatsApp group call
 * someone rings the user into, rings (a call-style notification with Answer and Decline, full
 * screen over the lock screen, with the phone's ringtone) until answered, declined, given up by
 * the caller, answered on another device, or its time is up (then a missed-call notification); a
 * Matrix group call shows a quiet "started a call" notification to join.
 */
object CallNotifier {

    private const val CHANNEL_RINGING = "calls_ringing"
    private const val CHANNEL_CALLS = "calls"

    /** Calls ringing now, with the job that stops them. */
    private val ringing = ConcurrentHashMap<ChatRef, Job>()

    private val _ringingChats = kotlinx.coroutines.flow.MutableStateFlow<Set<ChatRef>>(emptySet())

    /** The chats with a call ringing now, for the ringing screen to close when it stops. */
    val ringingChats: kotlinx.coroutines.flow.StateFlow<Set<ChatRef>> = _ringingChats

    private fun ringingChanged() {
        _ringingChats.value = ringing.keys.toSet()
    }

    fun start(app: EstuaryApplication) {
        val manager = app.getSystemService(NotificationManager::class.java)
        val ring = NotificationChannel(CHANNEL_RINGING, app.getString(R.string.call_channel_ringing), NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 800, 800)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        val calls = NotificationChannel(CHANNEL_CALLS, app.getString(R.string.call_channel_calls), NotificationManager.IMPORTANCE_DEFAULT)
        manager.createNotificationChannels(listOf(ring, calls))
        app.appScope.launch {
            app.core.state.first { it is CoreState.Running }
            app.core.get().incomingCalls().collect { call -> onCall(app, call) }
        }
    }

    private fun onCall(app: EstuaryApplication, call: IncomingCall) {
        val wanted = when (call.chat.network) {
            NetworkKind.MATRIX -> app.prefs.current.matrixCalls
            NetworkKind.WHATS_APP -> WhatsAppCalls.ringsHere(app)
        }
        if (!wanted) return
        // Already in it (another device of ours rang it, or we joined first).
        if (OngoingCall.chat.value == call.chat) return
        if (call.ring) ring(app, call) else announce(app, call)
    }

    private fun id(chat: ChatRef) = "call:${chat.accountId}/${chat.id}".hashCode()

    private fun ring(app: EstuaryApplication, call: IncomingCall) {
        if (ringing.containsKey(call.chat)) return
        val target = ChatTarget(call.chat, call.chatName, call.isDirect)
        val caller = Person.Builder()
            .setName(call.callerName ?: call.callerId)
            .setKey(call.callerId)
            .setImportant(true)
            .build()
        val piFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val code = id(call.chat)
        // A group call says who rang (the chat is the group).
        val callerName = (call.callerName ?: call.callerId).takeIf { !call.isDirect }
        val full = PendingIntent.getActivity(
            app,
            code,
            CallActivity.intent(app, CallActivity.ACTION_INCOMING, target, call.video, call.eventId)
                .putExtra(CallActivity.EXTRA_CALLER, callerName),
            piFlags,
        )
        val answer = PendingIntent.getActivity(
            app,
            code + 1,
            CallActivity.intent(app, CallActivity.ACTION_ANSWER, target, call.video, call.eventId),
            piFlags,
        )
        val decline = PendingIntent.getBroadcast(
            app,
            code + 2,
            target.writeTo(Intent(app, CallActionReceiver::class.java).setAction(CallActionReceiver.ACTION_DECLINE))
                .putExtra(CallActivity.EXTRA_EVENT, call.eventId),
            piFlags,
        )
        val remaining = (call.expiresMs.toLong() - System.currentTimeMillis()).coerceIn(5_000, 90_000)
        val notification = NotificationCompat.Builder(app, CHANNEL_RINGING)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle(call.chatName)
            .setContentText(incomingText(app, call.video, callerName))
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setContentIntent(full)
            .setFullScreenIntent(full, true)
            .setTimeoutAfter(remaining)
            .setStyle(NotificationCompat.CallStyle.forIncomingCall(caller, decline, answer).setIsVideo(call.video))
            .build()
            .apply { flags = flags or Notification.FLAG_INSISTENT }
        post(app, code, notification)
        ringingChanged()
        // Until the caller gives up (the call ends), the user answers on another device, or the
        // time is up.
        ringing[call.chat] = app.appScope.launch {
            val answeredElsewhere = withTimeoutOrNull(remaining) {
                runCatching {
                    val core = app.core.get()
                    when (call.chat.network) {
                        NetworkKind.MATRIX -> merge(
                            core.callStateFlow(call.chat).drop(1).filter { !it }.map { false },
                            core.ownCallFlow(call.chat).filter { it }.map { true },
                        ).first()
                        // Declined on another device isn't missed either.
                        NetworkKind.WHATS_APP -> core.whatsAppRingEndFlow(call.chat, call.eventId).first() != WhatsAppRingEnd.MISSED
                    }
                }.getOrDefault(false)
            } ?: false
            // Not answered here (answering or declining cancels this first).
            ringing.remove(call.chat)
            ringingChanged()
            NotificationManagerCompat.from(app).cancel(code)
            if (!answeredElsewhere && OngoingCall.chat.value != call.chat) missed(app, call, target)
        }
    }

    /**
     * What a ringing call says under its chat's name: the kind of call, and for a group call
     * (WhatsApp) who's calling ([callerName]).
     */
    fun incomingText(context: Context, video: Boolean, callerName: String?): String = when {
        callerName == null -> sharedString(if (video) Res.string.call_incoming_video else Res.string.call_incoming_voice)
        video -> sharedString(Res.string.call_incoming_group_video, callerName)
        else -> sharedString(Res.string.call_incoming_group_voice, callerName)
    }

    /** A group call started: a quiet notification to join it. */
    private fun announce(app: EstuaryApplication, call: IncomingCall) {
        val target = ChatTarget(call.chat, call.chatName, call.isDirect)
        val join = PendingIntent.getActivity(
            app,
            id(call.chat) + 3,
            CallActivity.intent(app, CallActivity.ACTION_ANSWER, target, false, call.eventId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val open = PendingIntent.getActivity(app, id(call.chat) + 4, target.openIntent(app), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(app, CHANNEL_CALLS)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle(call.chatName)
            .setContentText(app.getString(R.string.call_started_by, call.callerName ?: call.callerId))
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setTimeoutAfter((call.expiresMs.toLong() - System.currentTimeMillis()).coerceAtLeast(60_000) + 10 * 60_000)
            .addAction(R.drawable.ic_call, sharedString(Res.string.call_join), join)
            .build()
        post(app, id(call.chat), notification)
    }

    private fun missed(app: EstuaryApplication, call: IncomingCall, target: ChatTarget) {
        val open = PendingIntent.getActivity(app, id(call.chat) + 5, target.openIntent(app), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(app, CHANNEL_CALLS)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle(sharedString(Res.string.call_missed))
            .setContentText(call.callerName ?: call.chatName)
            .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        post(app, id(call.chat) + 6, notification)
    }

    private fun post(app: EstuaryApplication, id: Int, notification: Notification) {
        val _ = runCatching { NotificationManagerCompat.from(app).notify(id, notification) }
    }

    /** The call in [chat] was answered (or declined): stop ringing, without a missed call. */
    fun stopRinging(app: EstuaryApplication, chat: ChatRef) {
        val job = ringing.remove(chat)
        ringingChanged()
        NotificationManagerCompat.from(app).cancel(id(chat))
        job?.cancel()
    }

    /** Declines the call ringing in [chat]: stops ringing and tells the caller. */
    fun decline(app: EstuaryApplication, chat: ChatRef, eventId: String?) {
        stopRinging(app, chat)
        if (eventId == null) return
        app.appScope.launch {
            val _ = runCatching {
                when (chat.network) {
                    NetworkKind.MATRIX -> app.core.get().matrixDeclineCall(chat, eventId)
                    NetworkKind.WHATS_APP -> app.core.get().whatsappDeclineCall(chat, eventId)
                }
            }
        }
    }
}

/** The ringing notification's Decline button. */
class CallActionReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_DECLINE = "chat.estuary.action.CALL_DECLINE"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_DECLINE) return
        val app = context.applicationContext as EstuaryApplication
        val target = ChatTarget.from(intent, ACTION_DECLINE) ?: return
        val pending = goAsync()
        CallNotifier.decline(app, target.chat, intent.getStringExtra(CallActivity.EXTRA_EVENT))
        pending.finish()
    }
}
