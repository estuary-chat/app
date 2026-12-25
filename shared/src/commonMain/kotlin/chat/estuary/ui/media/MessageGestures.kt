package chat.estuary.ui.media

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import chat.estuary.app.LocalApp

/**
 * What the message around a piece of media does with presses: long-press opens the message's
 * actions (or selects it), and while messages are being selected a tap selects it too. Provided by
 * the chat's message bubble; `null` elsewhere (the gallery, the viewer).
 */
class MessageGestures(
    val selecting: Boolean,
    val onLongPress: () -> Unit,
    val onToggleSelect: () -> Unit,
) {
    /** What a right-click does on the link the mouse is over now; `null`: it's over none. */
    var linkUnderMouse: (() -> Unit)? = null
}

val LocalMessageGestures = compositionLocalOf<MessageGestures?> { null }

/**
 * [clickable] for media in a message: tapping does [onClick] (open, download), long-pressing acts
 * on the message ([LocalMessageGestures]) instead of being swallowed by the picture, and while
 * selecting both select the message.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Modifier.mediaClickable(enabled: Boolean = true, onClick: () -> Unit): Modifier {
    val gestures = LocalMessageGestures.current ?: return clickable(enabled = enabled, onClick = onClick)
    val desktop = LocalApp.current.platform.mouseAndKeyboard
    val touch = LocalApp.current.platform.touch
    return combinedClickable(
        onClick = {
            when {
                gestures.selecting -> gestures.onToggleSelect()
                enabled -> onClick()
            }
        },
        onLongClick = if (!touch) null else {
            { if (gestures.selecting) gestures.onToggleSelect() else gestures.onLongPress() }
        },
    )
}
