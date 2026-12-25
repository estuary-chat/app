package chat.estuary.ui.common

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import chat.estuary.prefs.ReplySwipe
import chat.estuary.resources.*
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource
import kotlin.math.abs

/**
 * Swiping what this is on to reply to it: [offset] follows the finger [towards] its side (whoever
 * lays the message out moves it by that), and letting go past [distance] pixels does [onReply].
 * [key]: which message, so one that takes another's place starts afresh.
 */
@Composable
fun Modifier.swipeToReply(
    key: Any?,
    offset: Animatable<Float, AnimationVector1D>,
    towards: ReplySwipe,
    distance: Float,
    vibrate: Boolean,
    onReply: () -> Unit,
): Modifier {
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val reply by rememberUpdatedState(onReply)
    // The way it goes: 1 to the right, -1 to the left.
    val way = if (towards == ReplySwipe.Right) 1f else -1f
    return pointerInput(key, way, distance, vibrate) {
        var armed = false
        detectHorizontalDragGestures(
            onDragStart = { armed = false },
            onDragEnd = {
                if (offset.value * way >= distance) reply()
                scope.launch { offset.animateTo(0f) }
            },
            onDragCancel = { scope.launch { offset.animateTo(0f) } },
        ) { change, amount ->
            change.consume()
            val far = ((offset.value + amount) * way).coerceIn(0f, distance * 1.3f)
            // A tick where letting go starts to reply.
            if (!armed && far >= distance) {
                armed = true
                if (vibrate) haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            }
            scope.launch { offset.snapTo(far * way) }
        }
    }
}

/** The arrow a message swiped to reply uncovers, growing until letting go replies. */
@Composable
fun BoxScope.SwipeToReplyArrow(offset: Animatable<Float, AnimationVector1D>, towards: ReplySwipe, distance: Float) {
    Icon(
        painterResource(Res.drawable.ic_reply),
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .align(if (towards == ReplySwipe.Right) Alignment.CenterStart else Alignment.CenterEnd)
            .size(24.dp)
            .graphicsLayer {
                val progress = (abs(offset.value) / distance).coerceIn(0f, 1f)
                alpha = progress
                scaleX = 0.6f + 0.4f * progress
                scaleY = scaleX
            },
    )
}
