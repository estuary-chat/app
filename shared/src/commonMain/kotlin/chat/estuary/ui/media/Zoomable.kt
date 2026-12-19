package chat.estuary.ui.media

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.DecayAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.splineBasedDecay
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import coil3.compose.AsyncImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

/**
 * A picture full screen that zooms and moves like a photo app's: pinch to zoom (a little past the
 * limits, springing back when let go), drag to move it around when zoomed (it keeps going when
 * flung, and gives way at the edges), double-tap to zoom in on that point or back out, animated.
 *
 * [onTap]: a single tap (the viewer shows or hides its bars). [onDismiss]: dragging the picture up
 * or down while it isn't zoomed closes the viewer, [onDismissProgress] saying how far it is dragged
 * (0 to 1) so the background can fade. [inPager]: a sideways drag turns the page instead unless the
 * picture is zoomed in and can still move that way; and when the page isn't [active] any more the
 * picture is shown whole again.
 */
@Composable
fun ZoomableImage(
    path: String,
    active: Boolean = true,
    inPager: Boolean = false,
    onTap: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
    onDismissProgress: (Float) -> Unit = {},
    /** Zooms asked for with keys (+, −: the factor; 0: back to the whole picture), while [active]. */
    keyZoom: Flow<Float>? = null,
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val state = remember(scope, density) { ZoomState(scope, density) }
    if (keyZoom != null && active) {
        LaunchedEffect(state, keyZoom) { keyZoom.collect { factor -> if (factor == 0f) state.zoomOut() else state.zoomBy(factor) } }
    }
    val tap by rememberUpdatedState(onTap)
    val dismiss by rememberUpdatedState(onDismiss)
    SideEffect { state.onDismissProgress = onDismissProgress }
    LaunchedEffect(state, active) {
        if (!active) state.reset()
    }
    AsyncImage(
        model = path,
        contentDescription = null,
        contentScale = ContentScale.Fit,
        onSuccess = { state.picture = it.painter.intrinsicSize },
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { state.box = it.toSize() }
            .pointerInput(state) {
                detectTapGestures(
                    onTap = { tap?.invoke() },
                    onDoubleTap = { state.doubleTap(it) },
                )
            }
            .pointerInput(state, inPager, onDismiss != null) {
                detectZoomGestures(state, inPager, canDismiss = onDismiss != null) { dismiss?.invoke() }
            }
            // Read only here, when drawing: zooming and moving don't recompose anything.
            .graphicsLayer {
                // A little smaller as it is dragged away to close.
                val shrink = 1f - DISMISS_SHRINK * state.dismissFraction
                scaleX = state.scale * shrink
                scaleY = state.scale * shrink
                translationX = state.offsetX
                translationY = state.offsetY + state.dismissY
            },
    )
}

/**
 * Where a zoomable picture is: its zoom, how far it is moved (from the middle, in pixels), and how
 * far it is dragged towards closing the viewer. Gestures change it directly, animations (double-tap
 * zoom, springing back, momentum) frame by frame; only the picture's graphics layer reads it.
 */
@Stable
class ZoomState(private val scope: CoroutineScope, density: Density) {
    var scale by mutableFloatStateOf(1f)
        private set
    var offsetX by mutableFloatStateOf(0f)
        private set
    var offsetY by mutableFloatStateOf(0f)
        private set

    /** How far the (unzoomed) picture is dragged up or down to close the viewer. */
    var dismissY by mutableFloatStateOf(0f)
        private set

    /** The area the picture is shown in. */
    var box = Size.Zero

    /** The picture's own size, once loaded. */
    var picture = Size.Unspecified

    /** Told how far the picture is dragged towards closing (0 to 1). */
    var onDismissProgress: (Float) -> Unit = {}

    /** 0 (in place) to 1 (dragged half the height away). */
    val dismissFraction: Float
        get() = if (box.height > 0f) (abs(dismissY) / (box.height / 2f)).coerceIn(0f, 1f) else 0f

    val zoomed: Boolean get() = scale > 1f + ZOOM_EPSILON

    private val decay: DecayAnimationSpec<Offset> = splineBasedDecay(density)
    private val minFling = with(density) { MIN_FLING.toPx() }
    private val dismissVelocity = with(density) { DISMISS_VELOCITY.toPx() }
    private var animation: Job? = null

    /** On its way out (the viewer closes when it's gone): nothing stops that. */
    private var closing = false

    /** The point last pinched about (from the middle), to spring back about it. */
    private var anchor = Offset.Zero

    private fun setDismiss(y: Float) {
        dismissY = y
        onDismissProgress(dismissFraction)
    }

    /** How far the picture (fitted in the box, then zoomed by [s]) reaches past each side of it. */
    private fun reach(s: Float): Offset {
        val fits = picture.isSpecified && picture.width > 0f && picture.height > 0f && box.width > 0f && box.height > 0f
        val fit = if (fits) min(box.width / picture.width, box.height / picture.height) else 1f
        val width = if (fits) picture.width * fit else box.width
        val height = if (fits) picture.height * fit else box.height
        return Offset(max(0f, (width * s - box.width) / 2f), max(0f, (height * s - box.height) / 2f))
    }

    private fun clamped(x: Float, y: Float, s: Float): Offset {
        val r = reach(s)
        return Offset(x.coerceIn(-r.x, r.x), y.coerceIn(-r.y, r.y))
    }

    /** Whether the zoomed picture can still move sideways in the direction of [panX]. */
    fun canMoveSideways(panX: Float): Boolean {
        val r = reach(scale).x
        return when {
            panX > 0f -> offsetX < r - EDGE_SLACK
            panX < 0f -> offsetX > -r + EDGE_SLACK
            else -> false
        }
    }

    /** A finger came down: a running animation (momentum, a zoom) stops where it is. */
    fun stop() {
        if (closing) return
        animation?.cancel()
        animation = null
    }

    /** Whole and in place again (its page was swiped away). */
    fun reset() {
        if (closing) return
        stop()
        scale = 1f
        offsetX = 0f
        offsetY = 0f
        if (dismissY != 0f) setDismiss(0f)
    }

    /**
     * A pinch or drag: zooms by [zoom] about [centroid] (that point stays under the fingers), then
     * moves by [pan]. Past the zoom limits and the edges it gives way less and less; [release]
     * springs it back.
     */
    fun transform(centroid: Offset, pan: Offset, zoom: Float) {
        val s = scale
        val give = if ((zoom < 1f && s < 1f) || (zoom > 1f && s > MAX_ZOOM)) RUBBER else 1f
        val newScale = (s * (1f + (zoom - 1f) * give)).coerceIn(MIN_OVERZOOM, MAX_ZOOM * MAX_OVERZOOM)
        if (centroid.isSpecified) anchor = centroid - Offset(box.width / 2f, box.height / 2f)
        val x = anchor.x - (anchor.x - offsetX) * (newScale / s)
        val y = anchor.y - (anchor.y - offsetY) * (newScale / s)
        val r = reach(newScale)
        scale = newScale
        offsetX = rubber(x, pan.x, r.x, box.width)
        offsetY = rubber(y, pan.y, r.y, box.height)
    }

    /**
     * [value] moved by [delta], where it may go to ±[limit]: past that a move counts less and less
     * (a rubber band), up to a quarter of [size] further.
     */
    private fun rubber(value: Float, delta: Float, limit: Float, size: Float): Float {
        val most = size * MAX_OVERSCROLL
        val next = value + delta
        if (most <= 0f) return next.coerceIn(-limit, limit)
        if (abs(next) <= limit || abs(next) < abs(value)) return next.coerceIn(-limit - most, limit + most)
        // The way up to the edge counts in full, the rest less, the further out the less.
        val edge = if (abs(value) < limit) sign(next) * limit else value
        val over = (abs(edge) - limit).coerceAtLeast(0f)
        val give = RUBBER * (1f - over / most).coerceIn(0f, 1f)
        return (edge + (next - edge) * give).coerceIn(-limit - most, limit + most)
    }

    /**
     * The fingers are lifted after a pinch or move, going at [velocity] (pixels a second): back
     * within the zoom limits and the edges if past them, else on with the momentum.
     */
    fun release(velocity: Offset) {
        // (A hair over 1 counts as not zoomed, and goes back to 1.)
        val s = if (scale <= 1f + ZOOM_EPSILON) 1f else scale.coerceAtMost(MAX_ZOOM)
        if (s != scale) {
            // About the point last pinched, as if the pinch had stopped at the limit.
            val x = anchor.x - (anchor.x - offsetX) * (s / scale)
            val y = anchor.y - (anchor.y - offsetY) * (s / scale)
            val target = clamped(x, y, s)
            animateTo(s, target.x, target.y)
            return
        }
        val target = clamped(offsetX, offsetY, s)
        when {
            target.x != offsetX || target.y != offsetY -> animateTo(s, target.x, target.y)
            zoomed && velocity.getDistance() > minFling -> fling(velocity)
        }
    }

    /** Let go after something else (the pager) took the gesture: back within the limits. */
    fun settle() = release(Offset.Zero)

    /** Double-tap: zooms in on the point tapped, or back out to the whole picture. */
    fun doubleTap(tap: Offset) {
        if (zoomed) {
            animateTo(1f, 0f, 0f)
            return
        }
        val at = tap - Offset(box.width / 2f, box.height / 2f)
        val x = at.x - (at.x - offsetX) * (DOUBLE_TAP_ZOOM / scale)
        val y = at.y - (at.y - offsetY) * (DOUBLE_TAP_ZOOM / scale)
        val target = clamped(x, y, DOUBLE_TAP_ZOOM)
        animateTo(DOUBLE_TAP_ZOOM, target.x, target.y)
    }

    /** A key's zoom: by [factor] about what's in the middle, within the limits. */
    fun zoomBy(factor: Float) {
        val target = (scale * factor).coerceIn(1f, MAX_ZOOM)
        val at = clamped(offsetX * (target / scale), offsetY * (target / scale), target)
        animateTo(target, at.x, at.y)
    }

    /** Back to the whole picture. */
    fun zoomOut() = animateTo(1f, 0f, 0f)

    /** Drags the (unzoomed) picture up or down by [dy], towards closing the viewer. */
    fun dragDismiss(dy: Float) = setDismiss(dismissY + dy)

    /**
     * The drag to close is let go, going at [velocity] (pixels a second, down positive): far or
     * fast enough, the picture goes on out of sight and [onDismiss] closes the viewer; otherwise
     * it springs back.
     */
    fun releaseDismiss(velocity: Float, onDismiss: () -> Unit) {
        stop()
        val from = dismissY
        val far = abs(from) > box.height * DISMISS_DISTANCE
        val fast = abs(velocity) > dismissVelocity && sign(velocity) == sign(from)
        if (far || fast) {
            closing = true
            animation = scope.launch {
                animate(from, sign(from) * box.height, velocity, tween(DISMISS_MS)) { y, _ -> setDismiss(y) }
                onDismiss()
            }
        } else {
            animation = scope.launch {
                animate(from, 0f, velocity, spring(stiffness = Spring.StiffnessMediumLow)) { y, _ -> setDismiss(y) }
            }
        }
    }

    /**
     * Zoom and position animated together to [targetScale] and ([targetX], [targetY]); moving both
     * by the same fraction keeps the point zoomed about in place.
     */
    private fun animateTo(targetScale: Float, targetX: Float, targetY: Float) {
        stop()
        val fromScale = scale
        val fromX = offsetX
        val fromY = offsetY
        animation = scope.launch {
            animate(0f, 1f, animationSpec = spring(stiffness = Spring.StiffnessMediumLow)) { f, _ ->
                scale = fromScale + (targetScale - fromScale) * f
                offsetX = fromX + (targetX - fromX) * f
                offsetY = fromY + (targetY - fromY) * f
            }
            scale = targetScale
            offsetX = targetX
            offsetY = targetY
        }
    }

    /** Momentum after a move: slows down as a list's fling does, stopping at the edges. */
    private fun fling(velocity: Offset) {
        stop()
        animation = scope.launch {
            AnimationState(Offset.VectorConverter, Offset(offsetX, offsetY), velocity).animateDecay(decay) {
                val target = clamped(value.x, value.y, scale)
                offsetX = target.x
                offsetY = target.y
                // Against an edge both ways: nowhere left to go.
                if (target.x != value.x && target.y != value.y) cancelAnimation()
            }
        }
    }
}

/** What a gesture on a zoomable picture turned out to be. */
private enum class ZoomGesture { Undecided, Transform, Dismiss, NotOurs }

/**
 * Pinches and drags of a zoomable picture (taps are left to a tap detector). A pinch is always the
 * picture's. A one-finger drag, once past the touch slop, moves the picture if it is zoomed (in a
 * pager not if it's sideways and the picture can't move that way any more), or drags it to close
 * the viewer if it's up or down and [canDismiss]. Drags it doesn't take are left unconsumed, for a
 * pager around it to turn the page.
 */
private suspend fun PointerInputScope.detectZoomGestures(
    state: ZoomState,
    inPager: Boolean,
    canDismiss: Boolean,
    onDismiss: () -> Unit,
) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false)
        state.stop()
        val slop = viewConfiguration.touchSlop
        val tracker = VelocityTracker()
        var gesture = ZoomGesture.Undecided
        var pan = Offset.Zero
        // Where the fingers' middle has got to, for the velocity when they are lifted.
        var position = Offset.Zero
        var fingers = 1
        while (true) {
            val event = awaitPointerEvent()
            val pressed = event.changes.count { it.pressed }
            if (pressed == 0) break
            // A finger more or less makes the middle jump: the velocity counts from here.
            if (pressed != fingers) {
                fingers = pressed
                tracker.resetTracking()
            }
            if (gesture == ZoomGesture.Undecided) {
                // Someone else (the pager) took it.
                if (event.changes.any { it.isConsumed }) break
                pan += event.calculatePan()
                gesture = when {
                    pressed > 1 -> ZoomGesture.Transform
                    pan.getDistance() <= slop -> ZoomGesture.Undecided
                    state.zoomed -> if (!inPager || abs(pan.y) > abs(pan.x) || state.canMoveSideways(pan.x)) {
                        ZoomGesture.Transform
                    } else {
                        ZoomGesture.NotOurs
                    }
                    canDismiss && abs(pan.y) > abs(pan.x) -> ZoomGesture.Dismiss
                    else -> ZoomGesture.NotOurs
                }
                if (gesture == ZoomGesture.NotOurs) break
                if (gesture == ZoomGesture.Undecided) continue
            }
            val move = event.calculatePan()
            position += move
            tracker.addPosition(event.changes.first().uptimeMillis, position)
            if (gesture == ZoomGesture.Transform) {
                state.transform(event.calculateCentroid(useCurrent = false), move, event.calculateZoom())
            } else {
                state.dragDismiss(move.y)
            }
            // All of it, so the pager can't pick the gesture up halfway.
            event.changes.forEach { it.consume() }
        }
        val velocity = tracker.calculateVelocity()
        when (gesture) {
            ZoomGesture.Transform -> state.release(Offset(velocity.x, velocity.y))
            ZoomGesture.Dismiss -> state.releaseDismiss(velocity.y, onDismiss)
            else -> state.settle()
        }
    }
}

private const val MAX_ZOOM = 6f
private const val DOUBLE_TAP_ZOOM = 2.5f

/** A pinch goes down to this zoom, and up to [MAX_OVERZOOM] times [MAX_ZOOM], before springing back. */
private const val MIN_OVERZOOM = 0.6f
private const val MAX_OVERZOOM = 1.3f

/** How much of a move or pinch past a limit still counts (at the limit; less further out). */
private const val RUBBER = 0.4f

/** A picture is moved at most this much of its area past an edge. */
private const val MAX_OVERSCROLL = 0.25f

private const val ZOOM_EPSILON = 0.01f

/** Pixels short of an edge that count as at it. */
private const val EDGE_SLACK = 0.5f

/** Slower moves than this (a second) stop when let go. */
private val MIN_FLING = 50.dp

/** Dragged this much of the height away, or flung faster than [DISMISS_VELOCITY], it closes. */
private const val DISMISS_DISTANCE = 0.12f
private val DISMISS_VELOCITY = 1000.dp
private const val DISMISS_MS = 160

/** How much smaller the picture gets as it is dragged away to close. */
private const val DISMISS_SHRINK = 0.15f
