package chat.estuary.app

import chat.estuary.core.ChatRef
import chat.estuary.core.CoreState
import chat.estuary.core.NetworkKind
import chat.estuary.core.MatrixVerification
import chat.estuary.notifications.ChatTarget
import chat.estuary.share.SharePayload
import chat.estuary.ui.timeline.PrivateReply
import chat.estuary.ui.common.Shortcut
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

/**
 * What one part of the app asks of another, across screens and windows: chats to open, shares
 * to send, a message to scroll to. Kept by the app, as long as it runs ([AppRequestsState]).
 */
interface AppRequests {
    /** A verification request from another Matrix session the user chose to open: (account id, request). */
    val pendingVerification: MutableStateFlow<Pair<String, MatrixVerification>?>

    /**
     * A sign-in to Matrix is under way, from these accounts: the one that joins them
     * ([takeNewMatrixAccount]) is asked to verify this device. `null` when none is.
     */
    val matrixAccountsBefore: MutableStateFlow<Set<String>?>

    /** A message to scroll to once its chat opens (a search result): (chat, event id). */
    val pendingFocus: MutableStateFlow<Pair<ChatRef, String>?>

    /** Chats currently on screen (in the app or a bubble); they get no notifications. */
    val visibleChats: StateFlow<Set<ChatRef>>

    fun setChatVisible(chat: ChatRef, visible: Boolean)

    /** A chat to open in the main UI, from a notification or launcher shortcut. */
    val openChatRequests: StateFlow<ChatTarget?>

    fun requestOpenChat(target: ChatTarget)

    /** Takes the pending request, if it is still [target] (so it is handled once). */
    fun consumeOpenChat(target: ChatTarget): Boolean

    /** What another app shared, for the main UI to pick chats for (or open its Direct Share chat). */
    val shareRequests: StateFlow<SharePayload?>

    fun requestShare(share: SharePayload)

    fun consumeShare(share: SharePayload): Boolean

    /** The share the Share screen is picking chats for. */
    var activeShare: SharePayload?

    /** Shares waiting for their chat to open: files go to its send preview, text to its composer. */
    val pendingShares: StateFlow<Map<ChatRef, SharePayload>>

    fun putPendingShare(chat: ChatRef, share: SharePayload)

    fun takePendingShare(chat: ChatRef): SharePayload?

    /** "Reply privately" (both networks): the group message to quote once the direct chat opens. */
    fun putPrivateReply(chat: ChatRef, reply: PrivateReply)

    fun takePrivateReply(chat: ChatRef): PrivateReply?

    /** Keyboard shortcuts pressed (the desktop), for the screens they're about. */
    val shortcuts: SharedFlow<Shortcut>

    fun onShortcut(shortcut: Shortcut)
}

/** [AppRequests] in memory: apps implement it by delegating to one of these. */
class AppRequestsState : AppRequests {
    private val _shortcuts = MutableSharedFlow<Shortcut>(extraBufferCapacity = 8)
    override val shortcuts: SharedFlow<Shortcut> = _shortcuts.asSharedFlow()

    override fun onShortcut(shortcut: Shortcut) {
        _shortcuts.tryEmit(shortcut)
    }

    override val pendingVerification = MutableStateFlow<Pair<String, MatrixVerification>?>(null)

    override val matrixAccountsBefore = MutableStateFlow<Set<String>?>(null)

    override val pendingFocus = MutableStateFlow<Pair<ChatRef, String>?>(null)

    private val _visibleChats = MutableStateFlow<Set<ChatRef>>(emptySet())
    override val visibleChats: StateFlow<Set<ChatRef>> = _visibleChats.asStateFlow()

    override fun setChatVisible(chat: ChatRef, visible: Boolean) =
        _visibleChats.update { if (visible) it + chat else it - chat }

    private val _openChatRequests = MutableStateFlow<ChatTarget?>(null)
    override val openChatRequests: StateFlow<ChatTarget?> = _openChatRequests.asStateFlow()

    override fun requestOpenChat(target: ChatTarget) {
        _openChatRequests.value = target
    }

    override fun consumeOpenChat(target: ChatTarget): Boolean = _openChatRequests.compareAndSet(target, null)

    private val _shareRequests = MutableStateFlow<SharePayload?>(null)
    override val shareRequests: StateFlow<SharePayload?> = _shareRequests.asStateFlow()

    override fun requestShare(share: SharePayload) {
        _shareRequests.value = share
    }

    override fun consumeShare(share: SharePayload): Boolean = _shareRequests.compareAndSet(share, null)

    override var activeShare: SharePayload? = null

    private val _pendingShares = MutableStateFlow<Map<ChatRef, SharePayload>>(emptyMap())
    override val pendingShares: StateFlow<Map<ChatRef, SharePayload>> = _pendingShares.asStateFlow()

    override fun putPendingShare(chat: ChatRef, share: SharePayload) = _pendingShares.update { it + (chat to share) }

    override fun takePendingShare(chat: ChatRef): SharePayload? = _pendingShares.getAndUpdate { it - chat }[chat]

    private val privateReplies = MutableStateFlow<Map<ChatRef, PrivateReply>>(emptyMap())

    override fun putPrivateReply(chat: ChatRef, reply: PrivateReply) = privateReplies.update { it + (chat to reply) }

    override fun takePrivateReply(chat: ChatRef): PrivateReply? = privateReplies.getAndUpdate { it - chat }[chat]
}

/** The Matrix accounts among [this]. */
fun CoreState.matrixAccountIds(): Set<String> =
    (this as? CoreState.Running)?.accounts.orEmpty().filter { it.network == NetworkKind.MATRIX }.mapTo(HashSet()) { it.id }

/** The Matrix account the user has just signed in to here, once (see [AppRequests.matrixAccountsBefore]). */
fun AppRequests.takeNewMatrixAccount(state: CoreState): String? {
    val before = matrixAccountsBefore.value ?: return null
    val added = (state.matrixAccountIds() - before).firstOrNull() ?: return null
    return added.takeIf { matrixAccountsBefore.compareAndSet(before, null) }
}
