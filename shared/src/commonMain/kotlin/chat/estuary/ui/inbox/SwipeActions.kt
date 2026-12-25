package chat.estuary.ui.inbox

import chat.estuary.app.AppServices
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource
import chat.estuary.resources.*
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.platform.LocalDensity
import chat.estuary.app.LocalApp
import androidx.compose.ui.unit.dp
import chat.estuary.core.ChatSummary
import chat.estuary.prefs.SwipeAction
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** The label shown for [action] (in the list while swiping, and in Preferences). */
fun swipeActionLabel(action: SwipeAction): StringResource = when (action) {
    SwipeAction.None -> Res.string.swipe_none
    SwipeAction.ReadUnread -> Res.string.swipe_read_unread
    SwipeAction.Archive -> Res.string.swipe_archive
    SwipeAction.Pin -> Res.string.swipe_pin
    SwipeAction.Mute -> Res.string.swipe_mute
    SwipeAction.Call -> Res.string.swipe_call
}

private fun swipeActionIcon(action: SwipeAction): DrawableResource = when (action) {
    SwipeAction.None -> Res.drawable.ic_mail
    SwipeAction.ReadUnread -> Res.drawable.ic_mail
    SwipeAction.Archive -> Res.drawable.ic_archive
    SwipeAction.Pin -> Res.drawable.ic_pin
    SwipeAction.Mute -> Res.drawable.ic_notifications_off
    SwipeAction.Call -> Res.drawable.ic_call
}

/**
 * [this] action for [chat], or none where it can't be done (calling a WhatsApp group, or a Matrix
 * room while Matrix calls are off).
 */
fun SwipeAction.availableFor(app: AppServices, chat: ChatSummary): SwipeAction =
    if (this == SwipeAction.Call && !app.calls.canCall(chat.chat, chat.isDirect)) SwipeAction.None else this

/**
 * A chat row that can be swiped like mail: far enough (Settings › Gestures), letting go does
 * [right] (swiped towards the end) or [left] (towards the start); the row springs back either way.
 */
@Composable
fun SwipeActionsRow(
    left: SwipeAction,
    right: SwipeAction,
    onSwipe: (SwipeAction) -> Unit,
    content: @Composable () -> Unit,
) {
    if (left == SwipeAction.None && right == SwipeAction.None) {
        content()
        return
    }
    val offset = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    // The row's width, kept as a plain value: it's read while swiping, and as state its first
    // measurement recomposed every row once more as it scrolled into view.
    val measured = remember { RowWidth() }
    val prefs = LocalApp.current.prefs
    val density = LocalDensity.current
    // Read while swiping. A narrow row (a small window's list) needs no more than half its width.
    val threshold = { minOf(with(density) { prefs.current.chatSwipeDistance.dp.toPx() }, measured.px * 0.5f) }
    Box(Modifier.fillMaxWidth().onSizeChanged { measured.px = it.width.coerceAtLeast(1) }) {
        val value = offset.value
        val action = when {
            value > 0f -> right
            value < 0f -> left
            else -> SwipeAction.None
        }
        if (action != SwipeAction.None) {
            SwipeBackground(action, towardsEnd = value > 0f, armed = abs(value) >= threshold(), modifier = Modifier.matchParentSize())
        }
        Box(
            Modifier
                .offset { IntOffset(offset.value.roundToInt(), 0) }
                .pointerInput(left, right, density) {
                    detectHorizontalDragGestures(
                        onDragEnd = {
                            val end = offset.value
                            val done = when {
                                end >= threshold() -> right
                                end <= -threshold() -> left
                                else -> SwipeAction.None
                            }
                            scope.launch { offset.animateTo(0f) }
                            if (done != SwipeAction.None) onSwipe(done)
                        },
                        onDragCancel = { scope.launch { offset.animateTo(0f) } },
                    ) { change, drag ->
                        val width = measured.px.toFloat()
                        val min = if (left == SwipeAction.None) 0f else -width
                        val max = if (right == SwipeAction.None) 0f else width
                        val before = offset.value
                        val next = (before + drag).coerceIn(min, max)
                        // A tick when crossing the point where letting go acts.
                        if (prefs.current.swipeVibration && (abs(before) >= threshold()) != (abs(next) >= threshold())) {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                        change.consume()
                        scope.launch { offset.snapTo(next) }
                    }
                },
        ) { content() }
    }
}

/** A row's width in pixels, once laid out. */
private class RowWidth {
    var px = 1
}

/** What's behind the row while it's swiped: the action's icon and name, stronger once armed. */
@Composable
private fun SwipeBackground(action: SwipeAction, towardsEnd: Boolean, armed: Boolean, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (towardsEnd) Arrangement.Start else Arrangement.End,
        modifier = modifier
            .padding(horizontal = 8.dp)
            .clip(MaterialTheme.shapes.large)
            .background(if (armed) colors.primary else colors.surfaceContainerHigh)
            .padding(horizontal = 24.dp),
    ) {
        val tint = if (armed) colors.onPrimary else colors.onSurfaceVariant
        Icon(painterResource(swipeActionIcon(action)), contentDescription = null, tint = tint, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(10.dp))
        Text(stringResource(swipeActionLabel(action)), color = tint, style = MaterialTheme.typography.labelLarge)
    }
}

/** Does a swipe's [action] on [chat]: the same changes as the chat's long-press options. */
fun runSwipeAction(
    app: AppServices,
    chat: ChatSummary,
    action: SwipeAction,
    onSetFavourite: (ChatSummary, Boolean) -> Unit,
    onSetLowPriority: (ChatSummary, Boolean) -> Unit,
) {
    when (action) {
        SwipeAction.None -> Unit
        SwipeAction.Archive -> onSetLowPriority(chat, !chat.isLowPriority)
        SwipeAction.Pin -> onSetFavourite(chat, !chat.isFavourite)
        SwipeAction.ReadUnread -> app.appScope.launch {
            val _ = runCatching {
                val core = app.core.get()
                if (chat.isMarkedUnread || chat.unreadCount > 0u) {
                    core.markChatRead(chat.chat)
                } else {
                    core.setMarkedUnread(chat.chat, true)
                }
            }
        }
        SwipeAction.Mute -> app.appScope.launch {
            val _ = runCatching {
                val core = app.core.get()
                core.setMuted(chat.chat, !core.isMuted(chat.chat))
            }
        }
        SwipeAction.Call -> app.calls.start(chat.chat, chat.name, chat.isDirect, video = false)
    }
}
