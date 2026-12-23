package chat.estuary.calls

import androidx.compose.runtime.Composable
import chat.estuary.core.ChatRef
import chat.estuary.core.CoreHolder
import chat.estuary.core.CoreState
import chat.estuary.core.IncomingCall
import chat.estuary.core.NetworkKind
import chat.estuary.core.WhatsAppRingEnd
import chat.estuary.core.callStateFlow
import chat.estuary.core.incomingCalls
import chat.estuary.core.ownCallFlow
import chat.estuary.core.whatsAppRingEndFlow
import chat.estuary.platform.epochMillis
import chat.estuary.prefs.AppPrefsStore
import chat.estuary.prefs.whatsAppCallsInEstuary
import chat.estuary.resources.Res
import chat.estuary.resources.call_incoming_group_video
import chat.estuary.resources.call_incoming_group_voice
import chat.estuary.resources.call_incoming_video
import chat.estuary.resources.call_incoming_voice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.stringResource

/**
 * Calls ringing here, for an app that shows them itself (the desktop's ringing window; Android
 * rings with its call notifications). Matrix calls ring while Matrix calls are on, WhatsApp
 * calls while they're made in Estuary. A call rings until it's answered or declined here,
 * answered or declined on another of the user's devices, given up by the caller, or its time is
 * up; [onMissed] then hears of it unless it was answered somewhere.
 */
class CallRinger(
    private val core: CoreHolder,
    private val prefs: AppPrefsStore,
    private val calls: CoreCalls,
    private val scope: CoroutineScope,
    private val onMissed: suspend (IncomingCall) -> Unit,
) {
    private val _ringing = MutableStateFlow<List<IncomingCall>>(emptyList())

    /** The calls ringing, oldest first. */
    val ringing: StateFlow<List<IncomingCall>> = _ringing.asStateFlow()

    /** Each ringing call's wait for its end, by chat (on the UI thread). */
    private val waits = HashMap<ChatRef, Job>()

    /** Listens for calls once the core runs. */
    fun start() {
        scope.launch {
            core.state.first { it is CoreState.Running }
            core.get().incomingCalls().collect { call -> withContext(Dispatchers.Main) { onCall(call) } }
        }
    }

    private fun onCall(call: IncomingCall) {
        val wanted = when (call.chat.network) {
            NetworkKind.MATRIX -> prefs.current.matrixCalls
            NetworkKind.WHATS_APP -> prefs.current.whatsAppCallsInEstuary
        }
        // Only calls that ring (a room's call starting just shows a join button).
        if (!wanted || !call.ring || waits.containsKey(call.chat)) return
        // Already in it (another device of ours rang it, or we joined first).
        val current = calls.state.value
        if (current != null && current.chat == call.chat && current.phase !is CallPhase.Ended) return
        _ringing.update { it + call }
        val remaining = (call.expiresMs.toLong() - epochMillis()).coerceIn(5_000, 90_000)
        waits[call.chat] = scope.launch(Dispatchers.Main) {
            val answeredElsewhere = withTimeoutOrNull(remaining) {
                runCatching {
                    val engine = core.get()
                    when (call.chat.network) {
                        NetworkKind.MATRIX -> merge(
                            // The call ended, or one of our devices joined it.
                            engine.callStateFlow(call.chat).drop(1).filter { !it }.map { false },
                            engine.ownCallFlow(call.chat).filter { it }.map { true },
                        ).first()
                        // Declined on another device isn't missed either.
                        NetworkKind.WHATS_APP -> engine.whatsAppRingEndFlow(call.chat, call.eventId).first() != WhatsAppRingEnd.MISSED
                    }
                }.getOrDefault(false)
            } ?: false
            // Not answered or declined here (that cancels this first).
            waits.remove(call.chat)
            _ringing.update { list -> list.filterNot { it.chat == call.chat } }
            if (!answeredElsewhere && calls.state.value?.chat != call.chat) onMissed(call)
        }
    }

    /** Answers [call]: joins it (Matrix, with the camera for a video call) or takes it (WhatsApp). */
    fun answer(call: IncomingCall) {
        stop(call.chat)
        val whatsApp = call.chat.network == NetworkKind.WHATS_APP
        calls.answer(call.chat, call.chatName, call.isDirect, call.video, call.eventId.takeIf { whatsApp })
    }

    /** Declines [call]: it stops ringing and the caller is told. */
    fun decline(call: IncomingCall) {
        stop(call.chat)
        scope.launch {
            val _ = runCatching {
                when (call.chat.network) {
                    NetworkKind.MATRIX -> core.get().matrixDeclineCall(call.chat, call.eventId)
                    NetworkKind.WHATS_APP -> core.get().whatsappDeclineCall(call.chat, call.eventId)
                }
            }
        }
    }

    /** Stops ringing [call] here only (the caller isn't told; their other devices go on). */
    fun silence(call: IncomingCall) = stop(call.chat)

    private fun stop(chat: ChatRef) {
        waits.remove(chat)?.cancel()
        _ringing.update { list -> list.filterNot { it.chat == chat } }
    }
}

/**
 * What a ringing call says under its chat's name: the kind of call, and for a group call
 * (WhatsApp) who's calling.
 */
@Composable
fun incomingCallText(call: IncomingCall): String {
    val caller = (call.callerName ?: call.callerId).takeIf { !call.isDirect }
    return when {
        caller == null -> stringResource(if (call.video) Res.string.call_incoming_video else Res.string.call_incoming_voice)
        call.video -> stringResource(Res.string.call_incoming_group_video, caller)
        else -> stringResource(Res.string.call_incoming_group_voice, caller)
    }
}
