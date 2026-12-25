package chat.estuary.notifications

import chat.estuary.core.MessageBody

/**
 * Where [MessageNotifier] posts: the system's notifications (Android's conversation
 * notifications, the desktop's toasts). [I]: a picture as the system takes it.
 */
interface ChatNotifications<I : Any> {
    /** A profile picture for notifications; `null` when there's none or it doesn't load quickly. */
    suspend fun icon(accountId: String, avatarUrl: String?): I?

    /** A message as a notification shows it (formatting where the system can show it). */
    suspend fun messageText(body: MessageBody): CharSequence

    /**
     * Shows (or updates) the notification for new messages in a chat. [chatIcon]: the chat's
     * picture (for a direct chat, the person's); initials when `null`.
     */
    fun notifyMessages(
        target: ChatTarget,
        lines: List<NotificationLine<I>>,
        unreadCount: Int,
        silent: Boolean = false,
        chatIcon: I? = null,
    )

    /** Takes the chat's notification away; one a bubble needs is hidden instead. */
    fun cancelUnlessBubbled(target: ChatTarget)

    /** The chats whose notifications are still up from an earlier run of the app. */
    fun posted(): List<ChatTarget>
}

/** One message line of a conversation notification. */
data class NotificationLine<I : Any>(
    /** May carry formatting (bold, italic, …). */
    val text: CharSequence,
    val timestampMs: Long,
    /** `null` for messages sent by the user. */
    val senderName: String?,
    /** Stable id of the sender, for their avatar color and person key. */
    val senderId: String,
    /** The sender's picture; initials when `null`. */
    val senderIcon: I? = null,
    /** What shows instead of [text] when message text is hidden; "New message" when `null`. */
    val hiddenText: CharSequence? = null,
    /** The message shown (not set for reactions and replies), to take it out if it's deleted. */
    val eventId: String? = null,
)
