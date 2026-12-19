package chat.estuary.ui.common

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import chat.estuary.resources.*
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Steps in one turn of the minute hand. */
private const val STEPS_PER_TURN = 8

/** How long a step lasts at first (one turn: 1.6 s), and once the message has waited a while. */
private const val STEP_MS = 200L
private const val SLOW_STEP_MS = 1_000L

/**
 * A small clock with turning hands: a message still waiting to be sent (WhatsApp's pending clock,
 * animated so it reads as in progress). Read out as "Sending".
 */
@Composable
fun SendingClock(color: Color, modifier: Modifier = Modifier, size: Dp = 14.dp) {
    val sending = stringResource(Res.string.preview_sending)
    // The hands step rather than turn smoothly: a smooth turn asks for a frame on every refresh of
    // the screen (60 to 120 a second) for as long as a message waits, which offline can be hours.
    // After the first seconds they step once a second.
    var step by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        val shown = TimeSource.Monotonic.markNow()
        while (true) {
            delay(if (shown.elapsedNow() < 10.seconds) STEP_MS else SLOW_STEP_MS)
            // Twelve turns of the minute hand are one of the hour hand, so the loop has no jump.
            step = (step + 1) % (12 * STEPS_PER_TURN)
        }
    }
    Canvas(
        modifier
            .size(size)
            .semantics { contentDescription = sending },
    ) {
        // Read here, when drawing: a step redraws the clock without recomposing it.
        val turn = step * (360f / STEPS_PER_TURN)
        val stroke = this.size.minDimension * 0.11f
        val radius = this.size.minDimension / 2 - stroke / 2
        drawCircle(color, radius = radius, style = Stroke(width = stroke))
        // The hour hand moves a twelfth as fast, starting at three so the hands don't overlap.
        rotate(90f + turn / 12f) {
            drawLine(color, center, Offset(center.x, center.y - radius * 0.45f), stroke, StrokeCap.Round)
        }
        rotate(turn) {
            drawLine(color, center, Offset(center.x, center.y - radius * 0.7f), stroke, StrokeCap.Round)
        }
    }
}
