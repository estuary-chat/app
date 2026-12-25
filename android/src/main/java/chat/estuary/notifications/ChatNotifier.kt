package chat.estuary.notifications

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.compose.ui.graphics.toArgb
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.graphics.drawable.IconCompat
import androidx.core.content.ContextCompat
import androidx.core.content.LocusIdCompat
import chat.estuary.EstuaryApplication
import chat.estuary.R
import chat.estuary.core.MessageBody
import chat.estuary.resources.Res
import chat.estuary.resources.prefs_notification_hidden_text
import chat.estuary.sharedString
import chat.estuary.ui.common.currentAccountLooks
import java.util.concurrent.ConcurrentHashMap

/** What happened when the user asked to open a chat as a bubble. */
enum class BubbleResult {
    /** The bubble opens. */
    Shown,

    /** Android first wants the user's yes: the chat's notification, just posted, says how. */
    NeedsApproval,

    /** Notifications are switched off for the app, and bubbles need them. */
    NotificationsOff,
}

/**
 * Conversation notifications: MessagingStyle, backed by a long-lived conversation shortcut, with
 * bubble metadata so any chat can float as a bubble.
 */
class ChatNotifier(private val context: Context) : ChatNotifications<IconCompat> {

    private val manager = NotificationManagerCompat.from(context)
    private val platform = context.getSystemService(NotificationManager::class.java)

    fun createChannels() {
        val messages = NotificationChannel(
            CHANNEL_MESSAGES,
            context.getString(R.string.notification_channel_messages),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.notification_channel_messages_description)
            setAllowBubbles(true)
        }
        val connection = NotificationChannel(
            CHANNEL_CONNECTION,
            context.getString(R.string.notification_channel_connection),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.notification_channel_connection_description)
            setShowBadge(false)
        }
        platform.createNotificationChannels(listOf(messages, connection))
    }

    /** Profile pictures for notifications and bubbles. */
    val icons by lazy { AvatarIcons(context.applicationContext as EstuaryApplication) }

    /**
     * Shows (or updates) the notification for new messages in a chat. [chatIcon]: the chat's
     * picture (for a direct chat, the person's); initials when `null`.
     */
    override suspend fun icon(accountId: String, avatarUrl: String?): IconCompat? = icons.icon(accountId, avatarUrl)

    override suspend fun messageText(body: MessageBody): CharSequence = context.resources.notificationText(body)

    override fun notifyMessages(
        target: ChatTarget,
        lines: List<NotificationLine<IconCompat>>,
        unreadCount: Int,
        silent: Boolean,
        chatIcon: IconCompat?,
    ) {
        hintedAt.remove(target.key)
        post(target, lines, unreadCount, openBubble = false, silent = silent, chatIcon = chatIcon)
    }

    fun cancel(target: ChatTarget) {
        manager.cancel(target.key, NOTIFICATION_ID)
    }

    /**
     * The chats whose notifications are still up, posted by an earlier run of the app (whose
     * memory of them is gone): from what each notification carries (see [post]).
     */
    override fun posted(): List<ChatTarget> = try {
        platform.activeNotifications
            .filter { it.id == NOTIFICATION_ID }
            .mapNotNull { ChatTarget.from(it.notification.extras) }
    } catch (e: RuntimeException) {
        Log.w(TAG, "cannot list the posted notifications", e)
        emptyList()
    }

    /** When chats were told how to open their bubble ([openBubble]), by [ChatTarget.key]. */
    private val hintedAt = ConcurrentHashMap<String, Long>()

    /**
     * Cancels the chat's notification. One that backs a bubble only leaves the shade, as cancelling
     * it would close the bubble; and one that just said how to open the bubble stays a while, for
     * the user goes back through the chat to get to it.
     */
    override fun cancelUnlessBubbled(target: ChatTarget) {
        val bubbled = platform.activeNotifications.firstOrNull {
            it.tag == target.key && it.notification.flags and Notification.FLAG_BUBBLE != 0
        }
        val hinted = hintedAt[target.key]
        when {
            bubbled != null -> hideBehindBubble(bubbled)
            hinted != null && SystemClock.elapsedRealtime() - hinted < HINT_KEPT_MS -> return
            else -> cancel(target)
        }
        hintedAt.remove(target.key)
    }

    /** Posts a bubble's notification again as it is, quietly and out of the shade. */
    private fun hideBehindBubble(posted: StatusBarNotification) {
        val bubble = posted.notification.bubbleMetadata ?: return
        if (bubble.isNotificationSuppressed) return
        val hidden = Notification.BubbleMetadata.Builder(bubble.intent ?: return, bubble.icon ?: return)
            .setDesiredHeightResId(R.dimen.bubble_height)
            .setSuppressNotification(true)
            .build()
        notify(posted.tag) {
            Notification.Builder.recoverBuilder(context, posted.notification)
                .setBubbleMetadata(hidden)
                .setOnlyAlertOnce(true)
                .setNumber(0)
                .build()
        }
    }

    /**
     * Opens the chat as a bubble right away (only works while the app is in the foreground).
     * [lines] are shown if the bubble collapses into a notification.
     */
    fun openBubble(target: ChatTarget, lines: List<NotificationLine<IconCompat>>, chatIcon: IconCompat? = null): BubbleResult {
        if (!canPost()) return BubbleResult.NotificationsOff
        // The chat's own channel, which it has once the user changed something about it. Without
        // one this is the messages channel, whose canBubble() says no until the user touches that
        // switch, whatever the app's setting: it says nothing here.
        val conversation = platform.getNotificationChannel(CHANNEL_MESSAGES, target.key)?.takeIf { it.conversationId != null }
        val allowed = platform.areBubblesEnabled() && when (platform.bubblePreference) {
            NotificationManager.BUBBLE_PREFERENCE_ALL -> conversation?.canBubble() != false
            // "Selected conversations": only a conversation the user has bubbled before.
            NotificationManager.BUBBLE_PREFERENCE_SELECTED -> conversation?.canBubble() == true
            else -> false
        }
        if (allowed) {
            post(target, lines, unreadCount = 0, openBubble = true, chatIcon = chatIcon)
            return BubbleResult.Shown
        }
        // Android first wants the user to tap the bubble button on the chat's notification: put one
        // in the shade now, saying so, instead of waiting for the next message. Quietly: the user
        // is right here, and it isn't news.
        val hintText = context.getString(R.string.bubble_tap_button)
        val hint = NotificationLine<IconCompat>(
            text = hintText,
            timestampMs = System.currentTimeMillis(),
            senderName = context.getString(R.string.app_name),
            senderId = APP_SENDER_KEY,
            // Not a message: shown even with message text hidden.
            hiddenText = hintText,
        )
        hintedAt[target.key] = SystemClock.elapsedRealtime()
        post(target, lines + hint, unreadCount = 0, openBubble = false, silent = true, chatIcon = chatIcon)
        return BubbleResult.NeedsApproval
    }

    private fun canPost(): Boolean =
        manager.areNotificationsEnabled() &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun post(
        target: ChatTarget,
        lines: List<NotificationLine<IconCompat>>,
        unreadCount: Int,
        openBubble: Boolean,
        silent: Boolean = openBubble,
        chatIcon: IconCompat? = null,
    ) {
        if (!canPost()) return
        val chatIcon = chatIcon ?: avatarIcon(target.name, target.chat.id)
        val shortcut = target.pushShortcut(context, chatIcon)

        // Settings › Notifications › Hide message text: who wrote, not what. The text is replaced
        // here, as it is posted, so the setting applies to every update at once.
        val app = context.applicationContext as EstuaryApplication
        val hideText = app.prefs.current.hideNotificationText
        // With two accounts on the chat's network: which one, in the header ("Estuary · Work").
        val accountLook = app.currentAccountLooks().shown(target.chat.accountId)
        val hidden = sharedString(Res.string.prefs_notification_hidden_text)
        val shown = if (hideText) lines.map { it.copy(text = it.hiddenText ?: hidden) } else lines

        val me = Person.Builder()
            .setName(context.getString(R.string.notification_you))
            .setKey(SELF_KEY)
            .build()
        val senders = shown.map { line ->
            line.senderName?.let { name ->
                if (line.senderId == APP_SENDER_KEY) {
                    // Estuary itself (how to open the bubble), never the other person.
                    Person.Builder().setName(name).setKey(APP_SENDER_KEY).setIcon(avatarIcon(name, APP_SENDER_KEY)).build()
                } else if (target.isDirect) {
                    target.person(chatIcon)
                } else {
                    Person.Builder()
                        .setName(name)
                        .setKey(line.senderId)
                        .setIcon(line.senderIcon ?: avatarIcon(name, line.senderId))
                        .build()
                }
            }
        }
        // A new style per notification (a style belongs to the builder it is set on).
        fun style(): NotificationCompat.MessagingStyle {
            val style = NotificationCompat.MessagingStyle(me)
                .setConversationTitle(if (target.isDirect) null else target.name)
                .setGroupConversation(!target.isDirect)
            shown.forEachIndexed { index, line -> style.addMessage(line.text, line.timestampMs, senders[index]) }
            return style
        }
        val contentIntent = PendingIntent.getActivity(
            context,
            target.key.hashCode(),
            target.openIntent(context),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // What a lock screen that hides sensitive content shows instead: with the text hidden,
        // the same (who wrote, "New message"); otherwise the system's own "contents hidden".
        val publicVersion = if (!hideText) {
            null
        } else {
            NotificationCompat.Builder(context, CHANNEL_MESSAGES)
                .setSmallIcon(R.drawable.ic_notification)
                .setStyle(style())
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setContentIntent(contentIntent)
                .setNumber(unreadCount)
                .apply { shown.lastOrNull()?.let { setWhen(it.timestampMs) } }
                .build()
        }

        val bubble = NotificationCompat.BubbleMetadata.Builder(
            PendingIntent.getActivity(
                context,
                target.key.hashCode(),
                target.bubbleIntent(context),
                // Bubbles require a mutable intent: the system adds the bubble's state to it.
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            ),
            chatIcon,
        )
            .setDesiredHeightResId(R.dimen.bubble_height)
            .setAutoExpandBubble(openBubble)
            .setSuppressNotification(openBubble)
            .build()

        val notification = NotificationCompat.Builder(context, CHANNEL_MESSAGES)
            .setSmallIcon(R.drawable.ic_notification)
            .setStyle(style())
            .setShortcutInfo(shortcut)
            .setLocusId(LocusIdCompat(target.key))
            .setBubbleMetadata(bubble)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setContentIntent(contentIntent)
            .setPublicVersion(publicVersion)
            .setAutoCancel(true)
            .setNumber(unreadCount)
            .apply { accountLook?.let { setSubText(it.label).setColor(it.color.toArgb()) } }
            .setOnlyAlertOnce(silent)
            .setSilent(silent)
            .apply { if (!openBubble) actions(target).forEach(::addAction) }
            .apply { shown.lastOrNull()?.let { setWhen(it.timestampMs) } }
            // Which chat, for [posted] after the app restarts.
            .addExtras(target.toBundle())
            .build()
        notify(target.key) { notification }
    }

    private inline fun notify(tag: String, notification: () -> Notification) {
        try {
            manager.notify(tag, NOTIFICATION_ID, notification())
        } catch (_: SecurityException) {
            // The permission was revoked between the check and the call.
        } catch (e: RuntimeException) {
            // Too big for the system (many senders' pictures in a busy group), or the system is
            // restarting: losing one notification beats crashing the app.
            Log.w(TAG, "cannot post the chat's notification", e)
        }
    }

    /** Reply (sent through the core) and mark as read. */
    private fun actions(target: ChatTarget): List<NotificationCompat.Action> {
        fun intent(action: String) = target.writeTo(
            Intent(context, NotificationActionReceiver::class.java).setAction(action),
        )
        val reply = NotificationCompat.Action.Builder(
            IconCompat.createWithResource(context, R.drawable.ic_reply),
            context.getString(R.string.notification_reply),
            PendingIntent.getBroadcast(
                context,
                target.key.hashCode(),
                intent(NotificationActionReceiver.ACTION_REPLY),
                // Mutable: the system adds the typed text.
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            ),
        )
            .addRemoteInput(
                RemoteInput.Builder(NotificationActionReceiver.KEY_TEXT)
                    .setLabel(context.getString(R.string.notification_reply_hint))
                    .build(),
            )
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .setAllowGeneratedReplies(true)
            .build()
        val markRead = NotificationCompat.Action.Builder(
            IconCompat.createWithResource(context, R.drawable.ic_notification),
            context.getString(R.string.notification_mark_read),
            PendingIntent.getBroadcast(
                context,
                target.key.hashCode() + 1,
                intent(NotificationActionReceiver.ACTION_MARK_READ),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ),
        )
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .setShowsUserInterface(false)
            .build()
        return listOf(reply, markRead)
    }

    companion object {
        /** The foreground service's ongoing notification. */
        const val CHANNEL_CONNECTION = "connection"
        private const val CHANNEL_MESSAGES = "messages"
        private const val NOTIFICATION_ID = 1
        private const val SELF_KEY = "self"
        /** The person key of lines written by Estuary itself. */
        private const val APP_SENDER_KEY = "estuary"
        private const val TAG = "ChatNotifier"
        /** How long the notification that says how to open a bubble outlasts opening the chat. */
        private const val HINT_KEPT_MS = 2 * 60_000L
    }
}
