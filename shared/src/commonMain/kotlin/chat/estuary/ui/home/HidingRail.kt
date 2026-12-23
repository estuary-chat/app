package chat.estuary.ui.home

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/*
 * The desktop's hiding tab bar (Settings › Appearance › Hide the tab bar): the rail of tabs down
 * the window's left takes no room, so the chat list starts at the edge. It slides in over the list
 * when the pointer reaches the window's left edge (or keyboard focus goes into it: F6), and away
 * once the pointer has moved off it.
 */

/** Where the pointer and focus are, for a hiding rail. */
@Stable
class RailReveal {
    var pointerNear by mutableStateOf(false)
    var focusInside by mutableStateOf(false)

    /**
     * The pointer has been away from the rail since focus came into it: focus no longer keeps it
     * out. So a tab clicked with the mouse (which takes focus too) lets it go once the pointer
     * leaves, while focus moved there from the keyboard (F6) keeps it out until the mouse moves.
     */
    var pointerLeftSinceFocus by mutableStateOf(false)
}

/** How close to the window's left edge the pointer brings the rail out. */
private val RevealEdge = 8.dp

/** How far from the edge the pointer keeps it out: the rail and a little more. */
private val ShownReach = 96.dp
private const val HIDE_DELAY_MS = 250L

/** 1 while the rail is away, 0 while it's out, animated between. */
@Composable
fun rememberRailHidden(reveal: RailReveal): State<Float> {
    var shown by remember { mutableStateOf(false) }
    val focusKeeps = reveal.focusInside && !reveal.pointerLeftSinceFocus
    LaunchedEffect(reveal.pointerNear, focusKeeps) {
        if (reveal.pointerNear || focusKeeps) {
            shown = true
        } else {
            delay(HIDE_DELAY_MS)
            shown = false
        }
    }
    return animateFloatAsState(if (shown) 0f else 1f, tween(durationMillis = 180), label = "rail")
}

/**
 * On the screen the rail is part of (whose left is the window's): follows the pointer. One that
 * leaves the window, for a menu of the rail's or another window, changes nothing, so the rail stays
 * out while one of its menus is open.
 */
fun Modifier.revealsRail(reveal: RailReveal, hidden: State<Float>): Modifier = pointerInput(reveal) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            if (event.type != PointerEventType.Move && event.type != PointerEventType.Enter &&
                event.type != PointerEventType.Press
            ) {
                continue
            }
            val x = event.changes.firstOrNull()?.position?.x ?: continue
            val near = x <= (if (hidden.value < 1f) ShownReach else RevealEdge).toPx()
            reveal.pointerNear = near
            if (!near) reveal.pointerLeftSinceFocus = true
        }
    }
}

/** On the rail: takes no room in its row, draws over what's beside it, slid away by [hidden]. */
fun Modifier.hidingRail(reveal: RailReveal, hidden: State<Float>): Modifier =
    zIndex(1f)
        .layout { measurable, constraints ->
            val placeable = measurable.measure(constraints.copy(minWidth = 0))
            layout(0, placeable.height) {
                placeable.placeRelative((-(placeable.width + 24.dp.roundToPx()) * hidden.value).roundToInt(), 0)
            }
        }
        .graphicsLayer {
            shape = RectangleShape
            shadowElevation = if (hidden.value < 1f) 12.dp.toPx() else 0f
        }
        .onFocusChanged {
            if (it.hasFocus && !reveal.focusInside) reveal.pointerLeftSinceFocus = false
            reveal.focusInside = it.hasFocus
        }

/** A window with a bar down its left: the bar [filled] while it stays shown. */
fun railToggleIcon(filled: Boolean): ImageVector =
    ImageVector.Builder(
        name = if (filled) "TabBarShown" else "TabBarHidden",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        val ink = SolidColor(Color.Black)
        // The window, as an outline.
        path(stroke = ink, strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round) {
            roundRect(Offset(3f, 4f), Size(18f, 16f), CornerRadius(2.5f))
        }
        if (filled) {
            path(fill = ink) {
                moveTo(4f, 5f)
                lineTo(8f, 5f)
                lineTo(8f, 19f)
                lineTo(4f, 19f)
                close()
            }
        } else {
            path(stroke = ink, strokeLineWidth = 2f) {
                moveTo(8f, 5f)
                lineTo(8f, 19f)
            }
        }
    }.build()

/** The path of a rounded rectangle (the vector builder has no shape for one). */
private fun PathBuilder.roundRect(origin: Offset, size: Size, radius: CornerRadius) {
    val r = radius.x
    val left = origin.x
    val top = origin.y
    val right = origin.x + size.width
    val bottom = origin.y + size.height
    moveTo(left + r, top)
    lineTo(right - r, top)
    arcTo(r, r, 0f, isMoreThanHalf = false, isPositiveArc = true, x1 = right, y1 = top + r)
    lineTo(right, bottom - r)
    arcTo(r, r, 0f, isMoreThanHalf = false, isPositiveArc = true, x1 = right - r, y1 = bottom)
    lineTo(left + r, bottom)
    arcTo(r, r, 0f, isMoreThanHalf = false, isPositiveArc = true, x1 = left, y1 = bottom - r)
    lineTo(left, top + r)
    arcTo(r, r, 0f, isMoreThanHalf = false, isPositiveArc = true, x1 = left + r, y1 = top)
    close()
}
