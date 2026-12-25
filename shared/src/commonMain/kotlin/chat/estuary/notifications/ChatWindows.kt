package chat.estuary.notifications

/** How opening a chat on its own went. */
enum class ChatWindowResult {
    /** It opened. */
    Shown,

    /** Android wants the user's yes first: its bubble settings open, and the chat's notification says how. */
    NeedsApproval,

    /** Notifications are off for the app (Android then shows their settings). */
    Blocked,
}

/**
 * Chats on their own, outside the main screen: Android's floating bubbles (later, separate
 * windows on the desktop), and the chat notifications that go with them. From
 * [chat.estuary.app.AppServices.chatWindows].
 */
interface ChatWindows {
    /** Whether chats can be opened on their own here. */
    val available: Boolean

    /** Opens [target] on its own ([avatarUrl]: its picture, for the bubble). */
    suspend fun open(target: ChatTarget, avatarUrl: String?): ChatWindowResult

    /** [target] is on screen: its notification goes (behind a bubble it's hidden). */
    fun clearNotification(target: ChatTarget)
}

/** [ChatWindows] where chats don't open on their own (yet). */
object NoChatWindows : ChatWindows {
    override val available = false
    override suspend fun open(target: ChatTarget, avatarUrl: String?) = ChatWindowResult.Blocked
    override fun clearNotification(target: ChatTarget) = Unit
}
