package chat.estuary.ui.timeline

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.unit.dp
import chat.estuary.resources.*
import chat.estuary.ui.media.mediaClickable
import org.jetbrains.compose.resources.stringResource
import kotlin.math.ceil

/** How many lines of a long message show before "Read more". */
internal const val SHOWN_LINES = 18

/** Messages up to this many lines show whole: hiding just a few lines saves nothing. */
internal const val WHOLE_LINES = 24

/** A line holds more characters than this, however narrow the message or large its text. */
private const val SHORTEST_LINE = 10

/**
 * Called just before a message grows at its end by that many pixels, to have the list make room
 * below it. The chat's list is anchored at the bottom: by itself it would push the start of the
 * message up, away from where the user is reading.
 */
internal val LocalMakeRoomBelow = staticCompositionLocalOf<((Int) -> Unit)?> { null }

/** Whether [text] may have more than [WHOLE_LINES] lines. Most don't, and skip [ReadMore]. */
internal fun mayBeLong(text: CharSequence): Boolean =
    text.count { it == '\n' } + text.length / SHORTEST_LINE >= WHOLE_LINES

/**
 * A long message's [text] (given how many lines to lay out, with [layout] its latest layout): its
 * first [SHOWN_LINES] lines, fading out, and "Read more" to show the rest. It stays open while the
 * chat is.
 */
@Composable
internal fun ReadMore(layout: () -> TextLayoutResult?, text: @Composable (maxLines: Int) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    val makeRoomBelow = LocalMakeRoomBelow.current
    // The height of what shows of the text; null: all of it does.
    fun cutHeight(): Int? = layout()
        ?.takeIf { !open && it.multiParagraph.didExceedMaxLines }
        ?.let { ceil(it.getLineBottom(SHOWN_LINES - 1)).toInt() }
    Layout(
        content = {
            Box(
                Modifier
                    .graphicsLayer {
                        val cut = cutHeight() != null
                        clip = cut
                        // Only a cut text fades; a whole one may be too large to draw in a layer.
                        compositingStrategy = if (cut) CompositingStrategy.Offscreen else CompositingStrategy.Auto
                    }
                    .drawWithContent {
                        drawContent()
                        val lines = layout()
                        if (lines != null && cutHeight() != null) {
                            val fade = Brush.verticalGradient(
                                0f to Color.Black,
                                1f to Color.Transparent,
                                startY = lines.getLineTop(SHOWN_LINES - 2),
                                endY = size.height,
                            )
                            drawRect(fade, blendMode = BlendMode.DstIn)
                        }
                    }
                    .layout { measurable, constraints ->
                        val whole = measurable.measure(constraints)
                        layout(whole.width, cutHeight() ?: whole.height) { whole.place(0, 0) }
                    },
            ) { text(if (open) Int.MAX_VALUE else WHOLE_LINES) }
            Text(
                stringResource(if (open) Res.string.timeline_read_less else Res.string.timeline_read_more),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .semantics { role = Role.Button }
                    .mediaClickable {
                        val cut = cutHeight()
                        if (cut != null) layout()?.let { makeRoomBelow?.invoke(it.wholeHeight() - cut) }
                        open = !open
                    }
                    .padding(vertical = 6.dp),
            )
        },
    ) { (message, button), constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val shown = message.measure(loose)
        val long = cutHeight() != null || (open && (layout()?.lineCount ?: 0) > WHOLE_LINES)
        val more = if (long) button.measure(loose) else null
        layout(maxOf(shown.width, more?.width ?: 0), shown.height + (more?.height ?: 0)) {
            shown.placeRelative(0, 0)
            more?.placeRelative(0, shown.height)
        }
    }
}

/** How tall this text is with all its lines. */
private fun TextLayoutResult.wholeHeight(): Int = with(layoutInput) {
    TextMeasurer(fontFamilyResolver, defaultLocaleList, density, layoutDirection, cacheSize = 0)
        .measure(text, style, overflow, softWrap, placeholders = placeholders, constraints = constraints)
        .size.height
}
