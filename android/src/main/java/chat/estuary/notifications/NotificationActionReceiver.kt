package chat.estuary.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.RemoteInput
import chat.estuary.EstuaryApplication
import kotlinx.coroutines.launch

/** Direct reply and "mark as read" from a message notification, done through the core. */
class NotificationActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as EstuaryApplication
        val target = ChatTarget.from(intent, intent.action ?: return) ?: return
        val reply = when (intent.action) {
            ACTION_REPLY -> RemoteInput.getResultsFromIntent(intent)
                ?.getCharSequence(KEY_TEXT)
                ?.toString()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: return
            ACTION_MARK_READ -> null
            else -> return
        }
        val pending = goAsync()
        app.appScope.launch {
            try {
                val core = app.core.get()
                if (reply == null) {
                    core.markChatRead(target.chat)
                    app.messageNotifier.onMarkedRead(target)
                    return@launch
                }
                val timeline = core.openTimeline(target.chat)
                try {
                    timeline.sendText(reply, emptyList())
                    app.messageNotifier.onReplied(target, reply)
                } finally {
                    timeline.destroy()
                }
            } catch (e: Exception) {
                Log.w(TAG, "notification action failed", e)
                // Re-post so the reply field stops spinning; the message stays unsent.
                if (reply != null) app.messageNotifier.onReplyFailed(target)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "NotificationAction"
        const val ACTION_REPLY = "chat.estuary.action.REPLY"
        const val ACTION_MARK_READ = "chat.estuary.action.MARK_READ"
        const val KEY_TEXT = "text"
    }
}
