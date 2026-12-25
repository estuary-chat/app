package chat.estuary.ui.timeline

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import chat.estuary.notifications.ChatTarget
import chat.estuary.ui.chatinfo.ThreadsScreen
import chat.estuary.ui.common.AppBackHandler

/** What a [StandaloneChat] shows: the chat, or over it the list of its threads, or a thread. */
@Stable
class StandaloneChatState internal constructor(thread: String?, listing: Boolean) {
    /** The thread shown, by its first message. */
    internal var thread by mutableStateOf(thread)

    /** The list of threads is open (under [thread], if one was opened from it). */
    internal var listing by mutableStateOf(listing)

    internal val canGoBack get() = thread != null || listing

    /** Closes what's on top; `false` if that's the chat itself. */
    fun back(): Boolean {
        when {
            thread != null -> thread = null
            listing -> listing = false
            else -> return false
        }
        return true
    }
}

@Composable
fun rememberStandaloneChatState(): StandaloneChatState = rememberSaveable(
    saver = listSaver(save = { listOf(it.thread, it.listing) }, restore = { StandaloneChatState(it[0] as String?, it[1] as Boolean) }),
) { StandaloneChatState(thread = null, listing = false) }

/**
 * One chat outside the app's main screen: in an Android bubble ([inBubble]) or a desktop window of
 * its own. Its threads, and the list of them, open in its place; Back returns to it, where it was.
 */
@Composable
fun StandaloneChat(target: ChatTarget, state: StandaloneChatState = rememberStandaloneChatState(), inBubble: Boolean = false) {
    val saved = rememberSaveableStateHolder()
    val back: () -> Unit = {
        // Opened again, a thread starts at its newest messages.
        state.thread?.let { saved.removeState(threadKey(it)) }
        state.back()
    }
    // Before the screens, whose own (a selection, an open panel) come first.
    AppBackHandler(enabled = state.canGoBack, onBack = back)
    val thread = state.thread
    when {
        thread != null -> saved.SaveableStateProvider(threadKey(thread)) {
            TimelineScreen(
                chat = target.chat,
                name = target.name,
                isDirect = false,
                onBack = back,
                inBubble = inBubble,
                threadRoot = thread,
            )
        }
        state.listing -> saved.SaveableStateProvider("threads") {
            ThreadsScreen(target.chat, onBack = back, onOpenThread = { state.thread = it })
        }
        else -> saved.SaveableStateProvider("chat") {
            TimelineScreen(
                chat = target.chat,
                name = target.name,
                isDirect = target.isDirect,
                onBack = null,
                inBubble = inBubble,
                onOpenThread = { state.thread = it },
                onOpenThreads = { state.listing = true },
            )
        }
    }
}

private fun threadKey(root: String) = "thread:$root"
