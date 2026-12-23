package chat.estuary.ui.common

import androidx.compose.foundation.border
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.unit.dp

// Getting around with a keyboard: arrow keys between options, the first one focused when a
// pop-up opens, and a ring on what has focus where nothing else shows it.

/**
 * The arrow keys move focus between the focusable things inside (a list of options, a row of
 * reactions), as Tab and Shift+Tab do. For lists without text fields: a field's ↑ and ↓ would
 * move focus instead of its caret.
 */
@Composable
fun Modifier.arrowKeysMoveFocus(): Modifier {
    val focus = LocalFocusManager.current
    return onPreviewKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        if (event.isShiftPressed || event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) return@onPreviewKeyEvent false
        when (event.key) {
            Key.DirectionDown -> focus.moveFocus(FocusDirection.Down)
            Key.DirectionUp -> focus.moveFocus(FocusDirection.Up)
            Key.DirectionLeft -> focus.moveFocus(FocusDirection.Left)
            Key.DirectionRight -> focus.moveFocus(FocusDirection.Right)
            else -> false
        }
    }
}

/**
 * Once shown, the first focusable thing inside gets focus, unless something already has it (a
 * field that asked for it): a pop-up opened from the keyboard answers to the keyboard at once.
 */
@Composable
fun Modifier.focusFirstWhenShown(): Modifier {
    val focus = LocalFocusManager.current
    var inside by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        // After the content's own requests (a text field's), which come in the first frames.
        repeat(2) { withFrameNanos { } }
        if (!inside) focus.moveFocus(FocusDirection.Next)
    }
    return onFocusChanged { inside = it.hasFocus }
}

/**
 * A ring around this while it has focus that came from the keyboard: for things that draw no
 * focus of their own (a clickable without an indication). Put it before the clickable.
 */
@Composable
fun Modifier.keyboardFocusRing(shape: Shape = RoundedCornerShape(12.dp)): Modifier {
    var focused by remember { mutableStateOf(false) }
    val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    val color = MaterialTheme.colorScheme.primary
    return onFocusChanged { focused = it.isFocused }
        .then(if (focused && keyboard) Modifier.border(2.dp, color, shape) else Modifier)
}

/**
 * The parts of a window F6 and Shift+F6 go between, in [order]: the rail, the chat list (or the
 * tab shown), the open chat's message box. Each registers with [focusRegion].
 */
class FocusRegions {
    private class Region(val order: Int, val requester: FocusRequester) {
        var focused = false
    }

    private val regions = ArrayList<Region>()

    internal fun add(order: Int, requester: FocusRequester): Any = Region(order, requester).also { regions += it }

    internal fun remove(region: Any) {
        regions.remove(region)
    }

    internal fun focused(region: Any, focused: Boolean) {
        (region as Region).focused = focused
    }

    /** Focus to the next part ([step] 1) or the one before (-1), round and round. */
    fun cycle(step: Int) {
        val sorted = regions.sortedBy { it.order }
        if (sorted.isEmpty()) return
        val at = sorted.indexOfFirst { it.focused }
        val next = when {
            at < 0 -> if (step > 0) 0 else sorted.lastIndex
            else -> (at + step).mod(sorted.size)
        }
        val _ = runCatching { sorted[next].requester.requestFocus() }
    }
}

/** The window's [FocusRegions]; `null` where there are none (a chat in a window of its own). */
val LocalFocusRegions = staticCompositionLocalOf<FocusRegions?> { null }

/**
 * This is one of the window's parts for F6 ([FocusRegions]), at [order]. F6 focuses [target]
 * when given (the message box itself), else the first focusable thing inside.
 */
@Composable
fun Modifier.focusRegion(order: Int, target: FocusRequester? = null): Modifier {
    val regions = LocalFocusRegions.current ?: return this
    val own = remember { FocusRequester() }
    val requester = target ?: own
    val region = remember(regions, requester) { regions.add(order, requester) }
    DisposableEffect(region) { onDispose { regions.remove(region) } }
    val watched = onFocusChanged { regions.focused(region, it.hasFocus) }
    return if (target != null) watched else watched.focusRequester(requester).focusGroup()
}
