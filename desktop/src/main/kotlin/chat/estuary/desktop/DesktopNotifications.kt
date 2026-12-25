package chat.estuary.desktop

import chat.estuary.core.ChatRef
import chat.estuary.core.MessageBody
import chat.estuary.notifications.ChatNotifications
import chat.estuary.notifications.ChatTarget
import chat.estuary.notifications.NotificationLine
import chat.estuary.notifications.plainNotificationText
import chat.estuary.platform.ioDispatcher
import chat.estuary.prefs.AppPrefsStore
import chat.estuary.prefs.KeyValueStore
import chat.estuary.resources.Res
import chat.estuary.resources.prefs_notification_hidden_text
import dev.nucleusframework.notification.common.NotificationHandle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import java.util.concurrent.ConcurrentHashMap

/** A notification to show: [title] over [text], for [target]'s chat if it's about one. */
data class Toast(val title: String, val text: String, val target: ChatTarget? = null)

/**
 * Message notifications on the desktop: the system's own ([SystemNotifications]), one per chat
 * with its latest message, taken away once the chat is read. Quiet updates show nothing.
 * Clicking one opens its chat ([onOpen]); clicking the tray icon opens the latest chat notified
 * that's still unread ([takeLatest]).
 *
 * Muted from the tray for a while ([mute]): no notifications until then (calls still ring).
 * Where the system shows none (a run from Gradle on Windows before Estuary was installed, a
 * desktop without a notification service), they show in the app's window instead ([fallback]).
 */
internal class DesktopNotifications(
    private val scope: CoroutineScope,
    private val prefs: AppPrefsStore,
    /** The desktop's own settings: how long notifications are muted. */
    private val store: KeyValueStore,
) : ChatNotifications<Nothing> {

    /** A notification was clicked: show the window, at this chat (`null`: the latest unread). */
    @Volatile
    var onOpen: (ChatTarget?) -> Unit = {}

    /** A notification the system couldn't show. */
    @Volatile
    var fallback: (Toast) -> Unit = {}

    /** The chats notified and not read since, latest last. */
    private val unread = MutableStateFlow<List<ChatTarget>>(emptyList())

    /** What's showing for each chat, to take away when it's read or replaced. */
    private val shown = ConcurrentHashMap<ChatRef, NotificationHandle>()

    private val _mutedUntil = MutableStateFlow(store.getString(MUTED_UNTIL)?.toLongOrNull()?.takeIf { it > now() } ?: 0L)

    /** Until when notifications are muted (Unix ms); 0 when they aren't. */
    val mutedUntil: StateFlow<Long> = _mutedUntil.asStateFlow()

    private var unmuting: Job? = null

    init {
        scheduleUnmute()
    }

    /** No notifications until [untilMs] (Unix ms). */
    fun mute(untilMs: Long) {
        store.edit { putString(MUTED_UNTIL, untilMs.toString()) }
        _mutedUntil.value = untilMs
        scheduleUnmute()
    }

    fun unmute() {
        store.edit { remove(MUTED_UNTIL) }
        _mutedUntil.value = 0L
        unmuting?.cancel()
    }

    private fun scheduleUnmute() {
        unmuting?.cancel()
        val until = _mutedUntil.value
        if (until <= now()) return
        unmuting = scope.launch {
            delay(until - now())
            unmute()
        }
    }

    private fun muted() = _mutedUntil.value > now()

    /** A notification of its own (a missed call, say), unless they're muted. */
    fun toast(title: String, text: String) {
        if (!muted()) show(Toast(title, text))
    }

    /** About Estuary itself (where it went when the window closed): shown even while muted. */
    fun hint(title: String, text: String) = show(Toast(title, text))

    private fun show(toast: Toast) {
        scope.launch(ioDispatcher) {
            val handle = SystemNotifications.show(toast.title, toast.text) { onOpen(toast.target) }
            if (handle == null) {
                fallback(toast)
                return@launch
            }
            // One per chat: the chat's latest replaces the one before.
            toast.target?.let { target -> shown.put(target.chat, handle)?.let { val _ = runCatching { it.dismiss() } } }
        }
    }

    /** The latest chat notified that's still unread, if any (taken: the next click opens the one before). */
    fun takeLatest(): ChatTarget? {
        var taken: ChatTarget? = null
        unread.update { chats -> taken = chats.lastOrNull(); chats.dropLast(1) }
        return taken
    }

    override suspend fun icon(accountId: String, avatarUrl: String?): Nothing? = null

    override suspend fun messageText(body: MessageBody): CharSequence = plainNotificationText(body)

    override fun notifyMessages(
        target: ChatTarget,
        lines: List<NotificationLine<Nothing>>,
        unreadCount: Int,
        silent: Boolean,
        chatIcon: Nothing?,
    ) {
        if (silent) return
        val line = lines.lastOrNull() ?: return
        unread.update { chats -> chats.filter { it.chat != target.chat } + target }
        if (muted()) return
        scope.launch {
            // Settings › Notifications › Hide message text: who wrote, not what.
            val text = if (prefs.current.hideNotificationText) {
                line.hiddenText ?: getString(Res.string.prefs_notification_hidden_text)
            } else {
                line.text
            }
            val sender = line.senderName?.takeIf { !target.isDirect }
            show(Toast(target.name, if (sender != null) "$sender: $text" else text.toString(), target))
        }
    }

    override fun cancelUnlessBubbled(target: ChatTarget) {
        unread.update { chats -> chats.filter { it.chat != target.chat } }
        shown.remove(target.chat)?.let { handle -> scope.launch(ioDispatcher) { val _ = runCatching { handle.dismiss() } } }
    }

    // Notifications from an earlier run aren't followed (they open the window, nothing more).
    override fun posted(): List<ChatTarget> = emptyList()

    private fun now() = System.currentTimeMillis()

    private companion object {
        const val MUTED_UNTIL = "notifications_muted_until"
    }
}
