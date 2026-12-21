package chat.estuary.core

// Kotlin-side adapters over the UniFFI-generated bindings (estuary_core.kt, generated at build
// time into the same package). The core pushes state through listener callbacks and returns a
// TaskHandle; these helpers turn that into cold Flows with structured cancellation: collecting
// starts the Rust task, cancelling the collector stops it.

import chat.estuary.platform.elapsedRealtimeMillis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlin.time.Duration

/** All accounts (in the order they were added) and their connection state. */
fun EstuaryCore.accountsFlow(): Flow<List<Account>> = callbackFlow {
    val handle = subscribeAccounts(object : AccountsListener {
        override fun onAccounts(accounts: List<Account>) {
            trySend(accounts)
        }
    })
    awaitClose { handle.cancel(); handle.close() }
}.conflate()

/**
 * The first [limit] chats of the unified inbox matching [query] (invitations first, then most
 * recently active), from the core's index; re-emitted whenever they change.
 */
fun EstuaryCore.inboxFlow(query: InboxQuery, limit: Int): Flow<InboxPage> = callbackFlow {
    val handle = subscribeInbox(query, limit.coerceAtLeast(0).toUInt(), object : InboxListener {
        override fun onInbox(page: InboxPage) {
            trySend(page)
        }
    })
    awaitClose { handle.cancel(); handle.close() }
}.conflate()

/** Spaces of all accounts: top-level ones first, then by name. */
fun EstuaryCore.spacesFlow(): Flow<List<SpaceSummary>> = callbackFlow {
    val handle = subscribeSpaces(object : SpaceListListener {
        override fun onSpaces(spaces: List<SpaceSummary>) {
            trySend(spaces)
        }
    })
    awaitClose { handle.cancel(); handle.close() }
}.conflate()

/** The children of a space loaded so far, re-emitted on every change. */
fun SpaceView.childrenFlow(): Flow<SpaceChildren> = callbackFlow {
    val handle = subscribe(object : SpaceChildrenListener {
        override fun onChildren(children: SpaceChildren) {
            trySend(children)
        }
    })
    awaitClose { handle.cancel(); handle.close() }
}.conflate()

/** Whether the device is verified and recovery set up, re-emitted on every change. */
fun MatrixSecurity.stateFlow(): Flow<SecurityState> = callbackFlow {
    val handle = subscribe(object : SecurityListener {
        override fun onState(state: SecurityState) {
            trySend(state)
        }
    })
    awaitClose { handle.cancel(); handle.close() }
}.conflate()

/** Where a verification is, re-emitted on every change. */
fun MatrixVerification.phaseFlow(): Flow<VerificationPhase> = callbackFlow {
    val handle = subscribe(object : VerificationListener {
        override fun onPhase(phase: VerificationPhase) {
            trySend(phase)
        }
    })
    awaitClose { handle.cancel(); handle.close() }
}.conflate()

/** New messages to notify, from every account. */
fun EstuaryCore.incomingMessages(): Flow<IncomingMessage> = callbackFlow {
    val handle = subscribeIncoming(object : IncomingMessageListener {
        override fun onMessage(message: IncomingMessage) {
            trySend(message)
        }
    })
    awaitClose { handle.cancel(); handle.close() }
}

/** Verification requests from the user's other Matrix sessions: (account id, verification). */
fun EstuaryCore.verificationRequests(): Flow<Pair<String, MatrixVerification>> = callbackFlow {
    val handle = subscribeVerificationRequests(object : IncomingVerificationListener {
        override fun onRequest(accountId: String, verification: MatrixVerification) {
            trySend(accountId to verification)
        }
    })
    awaitClose { handle.cancel(); handle.close() }
}

/** Whether a call is going on in the Matrix room [chat]: now, then on every change. */
fun EstuaryCore.callStateFlow(chat: ChatRef): Flow<Boolean> = callbackFlow {
    val handle = matrixWatchCall(chat, object : CallStateListener {
        override fun onCallState(ongoing: Boolean) {
            trySend(ongoing)
        }
    })
    awaitClose { handle.cancel(); handle.close() }
}.conflate()

/** Whether the user is in the call of the Matrix room [chat] on any of their devices: now, then on every change. */
fun EstuaryCore.ownCallFlow(chat: ChatRef): Flow<Boolean> = callbackFlow {
    val handle = matrixWatchOwnCall(chat, object : CallStateListener {
        override fun onCallState(ongoing: Boolean) {
            trySend(ongoing)
        }
    })
    awaitClose { handle.cancel(); handle.close() }
}.conflate()

/**
 * Who's typing in each chat (all accounts), for the chat list: names by chat. A state nobody
 * repeats lapses after [TYPING_LAPSE_MS].
 */
fun EstuaryCore.chatTypingFlow(): Flow<Map<ChatRef, List<String>>> = callbackFlow {
    // Names and when they were last seen, by chat. Changed from the core's threads and the lapse
    // timer by compare-and-set (no lock); only chats with someone typing are in it, so it's tiny.
    val typing = MutableStateFlow<Map<ChatRef, Pair<List<String>, Long>>>(emptyMap())
    fun publish() {
        val now = elapsedRealtimeMillis()
        val current = typing.updateAndGet { all -> all.filterValues { now - it.second <= TYPING_LAPSE_MS } }
        trySend(current.mapValues { it.value.first })
    }
    val handle = subscribeChatTyping(object : ChatTypingListener {
        override fun onChatTyping(chat: ChatRef, names: List<String>) {
            val now = elapsedRealtimeMillis()
            typing.update { if (names.isEmpty()) it - chat else it + (chat to (names to now)) }
            publish()
        }
    })
    // Wakes only while someone is typing: when the oldest state lapses (a little after, so it
    // surely has), then for the next one. Nobody typing, no timer.
    val lapse = launch {
        typing.collectLatest { all ->
            if (all.isEmpty()) return@collectLatest
            val oldest = all.values.minOf { it.second }
            kotlinx.coroutines.delay((oldest + TYPING_LAPSE_MS - elapsedRealtimeMillis()).coerceAtLeast(0) + 50)
            publish()
        }
    }
    awaitClose { lapse.cancel(); handle.cancel(); handle.close() }
}.distinctUntilChanged().conflate()

/** Avatars (account id, `avatar_url`) whose picture changed, as they change (see the core's `subscribeAvatarChanges`). */
fun EstuaryCore.avatarChangesFlow(): Flow<Pair<String, String>> = callbackFlow {
    val handle = subscribeAvatarChanges(object : AvatarListener {
        override fun onAvatarChanged(accountId: String, avatar: String) {
            trySend(accountId to avatar)
        }
    })
    awaitClose { handle.cancel(); handle.close() }
}

/**
 * WhatsApp status updates of every account, by author (see the core's `whatsappStatuses`): now,
 * then again whenever they change.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
fun EstuaryCore.whatsAppStatusesFlow(): Flow<List<StatusAuthor>> = callbackFlow {
    val handle = subscribeWhatsappStatuses(object : StatusListener {
        override fun onStatusesChanged() {
            trySend(Unit)
        }
    })
    awaitClose { handle.cancel(); handle.close() }
}.conflate().mapLatest { runCatching { whatsappStatuses() }.getOrDefault(emptyList()) }

/** How long "typing" lasts without being repeated. */
private const val TYPING_LAPSE_MS = 30_000L

/** The chats with a call going on (all accounts): now, then on every change. */
fun EstuaryCore.activeCallsFlow(): Flow<Set<ChatRef>> = callbackFlow {
    val handle = subscribeActiveCalls(object : ActiveCallsListener {
        override fun onActiveCalls(chats: List<ChatRef>) {
            trySend(chats.toSet())
        }
    })
    awaitClose { handle.cancel(); handle.close() }
}.conflate()

/**
 * How the WhatsApp call [callId] ringing in [chat] stops ringing: the caller gave up, or another
 * of the user's devices answered or declined it (once).
 */
fun EstuaryCore.whatsAppRingEndFlow(chat: ChatRef, callId: String): Flow<WhatsAppRingEnd> = callbackFlow {
    val handle = whatsappWatchRinging(chat, callId, object : WhatsAppRingListener {
        override fun onRingEnd(end: WhatsAppRingEnd) {
            trySend(end)
        }
    })
    awaitClose { handle.cancel(); handle.close() }
}

/** Calls others start, from every account. */
fun EstuaryCore.incomingCalls(): Flow<IncomingCall> = callbackFlow {
    val handle = subscribeIncomingCalls(object : IncomingCallListener {
        override fun onCall(call: IncomingCall) {
            trySend(call)
        }
    })
    awaitClose { handle.cancel(); handle.close() }
}

/** Names of the others typing in the chat. */
fun ChatTimeline.typingFlow(): Flow<List<String>> = callbackFlow {
    val handle = subscribeTyping(object : TypingListener {
        override fun onTyping(names: List<String>) {
            trySend(names)
        }
    })
    awaitClose { handle.cancel(); handle.close() }
}

/** Who else is typing, or recording a voice message, in the chat. */
fun ChatTimeline.typingActivityFlow(): Flow<TypingActivity> = callbackFlow {
    val handle = subscribeTypingActivity(object : TypingActivityListener {
        override fun onTypingActivity(activity: TypingActivity) {
            trySend(activity)
        }
    })
    awaitClose { handle.cancel(); handle.close() }
}

/** A direct chat's other person: online, or when last seen (WhatsApp); nothing elsewhere. */
fun ChatTimeline.presenceFlow(): Flow<PersonPresence> = callbackFlow {
    val handle = subscribePresence(object : PresenceListener {
        override fun onPresence(presence: PersonPresence) {
            trySend(presence)
        }
    })
    awaitClose { handle.cancel(); handle.close() }
}

/**
 * The chat's pinned messages (oldest pin first): now, then again whenever they change. Matrix
 * follows changes live; other networks emit once (read [ChatTimeline.pinned] again after a pin).
 */
fun ChatTimeline.pinnedFlow(): Flow<List<PinnedMessage>> = callbackFlow {
    val handle = subscribePinned(object : PinnedListener {
        override fun onPinned(pinned: List<PinnedMessage>) {
            trySend(pinned)
        }
    })
    awaitClose { handle.cancel(); handle.close() }
}.conflate()

/**
 * The timeline's items (oldest first), re-emitted after every batch of diffs. The core's callback
 * only queues each batch (none may be dropped: the mirror needs all of them, in order); they're
 * applied one after another on a background thread, and the UI gets the latest list.
 */
fun ChatTimeline.itemsFlow(): Flow<List<TimelineItem>> {
    val batches = callbackFlow {
        val handle = subscribe(object : TimelineListener {
            override fun onDiffs(diffs: List<TimelineDiff>) {
                trySend(diffs)
            }
        })
        awaitClose { handle.cancel(); handle.close() }
    }.buffer(Channel.UNLIMITED)
    return flow {
        val items = ArrayList<TimelineItem>()
        batches.collect { diffs ->
            diffs.forEach(items::applyDiff)
            emit(items.toList())
        }
    }.flowOn(Dispatchers.Default).conflate()
}

/** Applies one core diff to a mirror of the timeline. */
fun MutableList<TimelineItem>.applyDiff(diff: TimelineDiff) {
    when (diff) {
        is TimelineDiff.Reset -> {
            clear()
            addAll(diff.items)
        }
        is TimelineDiff.Append -> addAll(diff.items)
        is TimelineDiff.PushFront -> add(0, diff.item)
        is TimelineDiff.PushBack -> add(diff.item)
        is TimelineDiff.PopFront -> if (isNotEmpty()) removeAt(0)
        is TimelineDiff.PopBack -> if (isNotEmpty()) removeAt(lastIndex)
        is TimelineDiff.Insert -> add(diff.index.toInt(), diff.item)
        is TimelineDiff.Set -> set(diff.index.toInt(), diff.item)
        is TimelineDiff.Remove -> removeAt(diff.index.toInt())
        is TimelineDiff.Truncate -> subList(diff.length.toInt().coerceAtMost(size), size).clear()
        is TimelineDiff.Clear -> clear()
    }
}

/**
 * Heartbeats from the core (diagnostics). Conflated: a slow collector only sees the latest.
 */
fun EstuaryCore.heartbeats(interval: Duration): Flow<Heartbeat> = callbackFlow {
    val handle = subscribeHeartbeat(
        intervalMs = interval.inWholeMilliseconds.coerceIn(1, UInt.MAX_VALUE.toLong()).toUInt(),
        listener = object : HeartbeatListener {
            override fun onHeartbeat(heartbeat: Heartbeat) {
                trySend(heartbeat)
            }
        },
    )
    awaitClose { handle.cancel(); handle.close() }
}.conflate()

/** A short, user-presentable description of a core error. */
fun Throwable.userMessage(): String {
    val reason = when (this) {
        is CoreException.InvalidArgument -> reason
        is CoreException.Storage -> reason
        is CoreException.Task -> reason
        is CoreException.Network -> reason
        is CoreException.Authentication -> reason
        is CoreException.Unsupported -> reason
        is CoreException.NotFound -> reason
        is CoreException.NotSignedIn -> reason
        else -> message ?: toString()
    }
    return reason.replaceFirstChar { it.uppercase() }
}
