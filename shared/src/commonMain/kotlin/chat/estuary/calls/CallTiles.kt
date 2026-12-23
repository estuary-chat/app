package chat.estuary.calls

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.zIndex
import chat.estuary.app.LocalApp
import chat.estuary.prefs.CallCorner
import chat.estuary.resources.*
import chat.estuary.ui.common.AppPopup
import chat.estuary.ui.common.InitialsAvatar
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.max

/** Where a tile shows: what it offers and how it answers to touch and the mouse depend on it. */
internal enum class TilePlace { Stage, Grid, Strip, Floating }

/** What the call screen's tiles share: the call, how it's drawn, and the user's arrangement of it. */
internal class TileHost(
    val state: CallState,
    val controls: CallControls,
    val arrangement: CallArrangement,
    /** Tiles may open in windows of their own (the desktop). */
    val canPopOut: Boolean,
    /** With a mouse: tiles show their buttons when pointed at. */
    val mouse: Boolean,
)

/**
 * A tile's look: their video (else their picture), a border while they speak, their marks
 * (reaction, raised hand) and their name, muted or not; [overlay] over it. [compact]: small
 * (in a strip, or floating).
 */
@Composable
internal fun TileView(
    tile: CallTile,
    state: CallState,
    controls: CallControls,
    modifier: Modifier,
    shape: Shape = RoundedCornerShape(16.dp),
    compact: Boolean = false,
    overlay: @Composable BoxScope.() -> Unit = {},
) {
    Box(
        modifier
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .then(if (tile.speaking) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, shape) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        val video = tile.video
        if (video != null) {
            controls.Video(video, mirror = tile.mirror, modifier = Modifier.fillMaxSize())
        } else {
            BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                InitialsAvatar(
                    name = tile.name,
                    id = tile.id.substringBeforeLast(':'),
                    // As big as the tile allows, up to the large view's.
                    size = (minOf(maxWidth, maxHeight) * 0.45f).coerceIn(28.dp, 88.dp),
                    network = state.chat.network,
                    avatarUrl = tile.avatarUrl,
                    accountId = state.chat.accountId,
                    // Someone still being rung shows faded.
                    modifier = if (tile.ringing) Modifier.alpha(0.5f) else Modifier,
                )
            }
        }
        val inset = if (compact) 4.dp else 8.dp
        TileMarks(tile, Modifier.align(Alignment.TopEnd).padding(inset))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(inset)
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                .padding(horizontal = if (compact) 6.dp else 8.dp, vertical = if (compact) 2.dp else 4.dp),
        ) {
            // Over a camera picture too: light on a dark scrim, whatever the theme.
            if (!tile.micOn) {
                Icon(painterResource(Res.drawable.ic_mic_off), stringResource(Res.string.call_muted), Modifier.size(14.dp), tint = Color.White)
                Spacer(Modifier.width(4.dp))
            }
            val label = if (tile.isOwn) stringResource(Res.string.call_you) else tile.name
            Text(
                if (tile.ringing) stringResource(Res.string.call_participant_ringing_tile, label) else label,
                style = if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        overlay()
    }
}

/**
 * A tile on the call screen ([TileView]) that answers to the user: [onTap] (touch), [onClick]
 * and [onDoubleClick] (a mouse), [drag]; its menu (pin, full view, a window of its own, hiding
 * our own) on a long press, a right-click, Shift+F10 or the Menu key. Pointed at with a mouse
 * (or focused) it shows buttons for the menu and pinning; the large view's also for full view
 * (on a touch screen it always does).
 */
@Composable
internal fun CallTileBox(
    tile: CallTile,
    host: TileHost,
    place: TilePlace,
    modifier: Modifier,
    shape: Shape = RoundedCornerShape(if (place == TilePlace.Stage || place == TilePlace.Grid) 16.dp else 12.dp),
    drag: TileDrag? = null,
    onTap: (() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    onDoubleClick: (() -> Unit)? = null,
    buttons: Boolean = true,
) {
    val arrangement = host.arrangement
    val pinned = arrangement.pinned == tile.id
    var menu by remember { mutableStateOf<TileMenuRequest?>(null) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val commands = tileCommands(tile, host)
    val gestures = remember { TileGestures() }
    gestures.onTap = onTap
    gestures.onClick = onClick
    gestures.onDoubleClick = onDoubleClick
    gestures.drag = drag
    gestures.onMenu = { at, sheet -> menu = TileMenuRequest(at, sheet) }
    gestures.onLongPress = { haptics.performHapticFeedback(HapticFeedbackType.LongPress) }
    val pinnedText = stringResource(Res.string.call_pinned)
    val sharingText = stringResource(Res.string.call_participant_sharing)
    val primary = onTap ?: onDoubleClick ?: onClick
    // The menu from its button opens below the tile's buttons.
    val moreAt = with(LocalDensity.current) { Offset(8.dp.toPx(), 44.dp.toPx()) }
    TileView(
        tile,
        host.state,
        host.controls,
        modifier = modifier
            .onSizeChanged { size = it }
            .then(if (focused) Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, shape) else Modifier)
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when {
                    event.key == Key.Menu || (event.key == Key.F10 && event.isShiftPressed) -> {
                        menu = TileMenuRequest(Offset(size.width / 2f, size.height / 2f), sheet = false)
                        true
                    }
                    (event.key == Key.Enter || event.key == Key.NumPadEnter || event.key == Key.Spacebar) && primary != null -> {
                        primary()
                        true
                    }
                    else -> false
                }
            }
            .onFocusChanged { focused = it.isFocused }
            .hoverable(interactions)
            .focusable(interactionSource = interactions)
            .semantics(mergeDescendants = true) {
                val marks = listOfNotNull(pinnedText.takeIf { pinned }, sharingText.takeIf { tile.screen })
                if (marks.isNotEmpty()) stateDescription = marks.joinToString(", ")
                customActions = commands.map { command -> CustomAccessibilityAction(command.label) { command.run(); true } }
                if (primary != null) onClick { primary(); true }
            }
            .tileInput(gestures),
        shape = shape,
        compact = place == TilePlace.Strip || place == TilePlace.Floating,
    ) {
        if (buttons) {
            val fullView: (() -> Unit)? = if (place == TilePlace.Stage && !arrangement.fullView) ({ arrangement.showFull(tile.id) }) else null
            val visible = when {
                place == TilePlace.Floating -> false
                host.mouse -> hovered || focused || menu != null
                else -> place == TilePlace.Stage
            }
            AnimatedVisibility(visible, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.TopStart).padding(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    // On a touch screen the large view offers unpinning only once pinned (tapping
                    // a small tile pins it).
                    if (host.mouse || pinned) {
                        CallTileButton(
                            painterResource(Res.drawable.ic_pin),
                            stringResource(if (pinned) Res.string.call_unpin else Res.string.call_pin),
                            onClick = { arrangement.pin(if (pinned) null else tile.id) },
                            selected = pinned,
                        )
                    }
                    if (fullView != null) {
                        CallTileButton(painterResource(Res.drawable.ic_fullscreen), stringResource(Res.string.call_full_view), onClick = fullView)
                    }
                    if (host.mouse) {
                        CallTileButton(
                            rememberVectorPainter(Icons.Default.MoreVert),
                            stringResource(Res.string.call_tile_more),
                            onClick = { menu = TileMenuRequest(moreAt, sheet = false) },
                        )
                    }
                }
            }
        }
        TileMenu(tile, commands, menu, onDismiss = { menu = null })
    }
}

/** A small round button over a tile, light on a dark scrim whatever the theme; [selected]: on. */
@Composable
fun CallTileButton(icon: Painter, label: String, onClick: () -> Unit, selected: Boolean = false) {
    FilledIconButton(
        onClick = onClick,
        shape = CircleShape,
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = if (selected) Color.White.copy(alpha = 0.9f) else MaterialTheme.colorScheme.scrim.copy(alpha = 0.55f),
            contentColor = if (selected) Color.Black else Color.White,
        ),
        modifier = Modifier.size(32.dp),
    ) {
        Icon(icon, contentDescription = label, modifier = Modifier.size(18.dp))
    }
}

/** A tile's menu, open: where in the tile, and whether as a pop-up from the bottom (from touch). */
private class TileMenuRequest(val at: Offset, val sheet: Boolean)

private class TileCommand(val label: String, val icon: Painter, val run: () -> Unit)

/** What a tile's menu offers. */
@Composable
private fun tileCommands(tile: CallTile, host: TileHost): List<TileCommand> {
    val arrangement = host.arrangement
    val pinned = arrangement.pinned == tile.id
    val others = host.state.tiles.any { !it.isOwn }
    val pin = TileCommand(
        stringResource(if (pinned) Res.string.call_unpin else Res.string.call_pin),
        painterResource(Res.drawable.ic_pin),
    ) { arrangement.pin(if (pinned) null else tile.id) }
    val full = if (pinned && arrangement.fullView) {
        TileCommand(stringResource(Res.string.call_exit_full_view), painterResource(Res.drawable.ic_fullscreen_exit)) { arrangement.leaveFullView() }
    } else {
        TileCommand(stringResource(Res.string.call_full_view), painterResource(Res.drawable.ic_fullscreen)) { arrangement.showFull(tile.id) }
    }
    val window = TileCommand(stringResource(Res.string.call_open_in_window), painterResource(Res.drawable.ic_open_in_new)) {
        arrangement.popOut(tile.id)
    }
    val hide = TileCommand(stringResource(Res.string.call_hide_self), painterResource(Res.drawable.ic_visibility_off)) {
        if (pinned) arrangement.pin(null)
        arrangement.selfHidden = true
    }
    return listOfNotNull(pin, full, window.takeIf { host.canPopOut }, hide.takeIf { tile.isOwn && others })
}

/**
 * A tile's open menu: from touch a pop-up from the bottom, named for the tile; from a mouse or
 * the keyboard a menu where it was asked for.
 */
@Composable
private fun BoxScope.TileMenu(tile: CallTile, commands: List<TileCommand>, request: TileMenuRequest?, onDismiss: () -> Unit) {
    if (request?.sheet == true) {
        AppPopup(onDismissRequest = onDismiss) {
            Text(
                if (tile.isOwn) stringResource(Res.string.call_you) else tile.name,
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            commands.forEach { command ->
                ListItem(
                    leadingContent = { Icon(command.icon, null) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable {
                        onDismiss()
                        command.run()
                    },
                ) { Text(command.label) }
            }
        }
    }
    val at = request?.at ?: Offset.Zero
    Box(Modifier.align(Alignment.TopStart).absoluteOffset { at.round() }.size(1.dp)) {
        DropdownMenu(expanded = request != null && !request.sheet, onDismissRequest = onDismiss) {
            commands.forEach { command ->
                DropdownMenuItem(
                    text = { Text(command.label) },
                    leadingIcon = { Icon(command.icon, null) },
                    onClick = {
                        onDismiss()
                        command.run()
                    },
                )
            }
        }
    }
}

/** Dragging a tile about. */
internal interface TileDrag {
    /** On a touch screen it starts at once (a small tile moved about), else after a long press. */
    val immediate: Boolean

    fun start()

    fun move(by: Offset)

    /** Let go; [done] is false when the drag was cut short. */
    fun end(done: Boolean)
}

/** A tile's callbacks for [tileInput], read as they're needed (so always the latest ones). */
internal class TileGestures {
    /** Touch: a tap. */
    var onTap: (() -> Unit)? = null

    /** A mouse: a click with the main button. */
    var onClick: (() -> Unit)? = null

    /** A mouse: a double-click. */
    var onDoubleClick: (() -> Unit)? = null

    /** The menu, at a point in the tile; [sheet]: asked for by touch. */
    var onMenu: ((at: Offset, sheet: Boolean) -> Unit)? = null

    /** Touch: held long enough (felt). */
    var onLongPress: (() -> Unit)? = null

    var drag: TileDrag? = null
}

private sealed interface TouchStart {
    data object Tap : TouchStart

    data object Held : TouchStart

    data object Cancelled : TouchStart

    class Moved(val change: PointerInputChange) : TouchStart
}

/**
 * A tile's pointer input ([gestures]). Touch: a tap; a long press opens the menu, or with a
 * [TileGestures.drag] lifts the tile to drag it about (let go where it was: the menu instead); an
 * immediate drag starts as the finger moves. A mouse: the main button drags at once (else
 * clicks and double-clicks); the secondary button opens the menu where it's clicked.
 */
internal fun Modifier.tileInput(gestures: TileGestures): Modifier = pointerInput(gestures) {
    var lastClickUp = 0L
    var lastClickAt = Offset.Zero
    awaitEachGesture {
        val down = awaitFirstDown()
        if (down.type == PointerType.Mouse) {
            val buttons = currentEvent.buttons
            if (buttons.isSecondaryPressed) {
                down.consume()
                gestures.onMenu?.invoke(down.position, false)
                return@awaitEachGesture
            }
            if (!buttons.isPrimaryPressed) return@awaitEachGesture
            val up: PointerInputChange?
            if (gestures.drag != null) {
                val moved = awaitTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                if (moved != null) {
                    dragTile(gestures, moved, moved.position - down.position)
                    return@awaitEachGesture
                }
                up = currentEvent.changes.firstOrNull { it.id == down.id && it.changedToUpIgnoreConsumed() }
            } else {
                up = waitForUpOrCancellation()
            }
            if (up == null) return@awaitEachGesture
            up.consume()
            val double = gestures.onDoubleClick != null &&
                down.uptimeMillis - lastClickUp <= viewConfiguration.doubleTapTimeoutMillis &&
                (down.position - lastClickAt).getDistance() <= viewConfiguration.touchSlop * 2
            if (double) {
                lastClickUp = 0L
                gestures.onDoubleClick?.invoke()
            } else {
                lastClickUp = up.uptimeMillis
                lastClickAt = up.position
                gestures.onClick?.invoke()
            }
            return@awaitEachGesture
        }
        val slop = viewConfiguration.touchSlop
        val start = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
            var result: TouchStart? = null
            while (result == null) {
                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                result = when {
                    change == null -> TouchStart.Cancelled
                    change.changedToUpIgnoreConsumed() -> if (change.isConsumed) TouchStart.Cancelled else TouchStart.Tap
                    change.isConsumed -> TouchStart.Cancelled
                    (change.position - down.position).getDistance() > slop -> TouchStart.Moved(change)
                    else -> null
                }
            }
            result
        } ?: TouchStart.Held
        when (start) {
            TouchStart.Tap -> {
                currentEvent.changes.forEach { it.consume() }
                gestures.onTap?.invoke()
            }
            is TouchStart.Moved -> if (gestures.drag?.immediate == true) {
                start.change.consume()
                dragTile(gestures, start.change, start.change.position - down.position)
            }
            TouchStart.Held -> held(gestures, down, slop)
            TouchStart.Cancelled -> Unit
        }
    }
}

/** Touch, held: the menu, or with a drag that waits for a long press, lifted to move. */
private suspend fun AwaitPointerEventScope.held(gestures: TileGestures, down: PointerInputChange, slop: Float) {
    gestures.onLongPress?.invoke()
    val lifted = gestures.drag?.takeIf { !it.immediate }
    if (lifted == null) {
        gestures.onMenu?.invoke(down.position, true)
        // The rest of the press is the menu's: nothing under it answers.
        while (true) {
            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: return
            change.consume()
            if (change.changedToUpIgnoreConsumed()) return
        }
    }
    lifted.start()
    // The tile follows the finger, so how far it went is added up (its position in the tile
    // barely changes).
    var moved = Offset.Zero
    while (true) {
        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
        if (change == null) {
            gestures.drag?.end(false)
            return
        }
        if (change.changedToUpIgnoreConsumed()) {
            change.consume()
            if (moved.getDistance() > slop) {
                gestures.drag?.end(true)
            } else {
                gestures.drag?.end(false)
                gestures.onMenu?.invoke(change.position, true)
            }
            return
        }
        val delta = change.positionChange()
        moved += delta
        if (delta != Offset.Zero) gestures.drag?.move(delta)
        change.consume()
    }
}

private suspend fun AwaitPointerEventScope.dragTile(gestures: TileGestures, from: PointerInputChange, catchUp: Offset) {
    gestures.drag?.start()
    gestures.drag?.move(catchUp)
    val done = drag(from.id) { change ->
        gestures.drag?.move(change.positionChange())
        change.consume()
    }
    gestures.drag?.end(done)
}

/**
 * Everyone the same size, as large as the space allows ([gridShape]; past a point the grid
 * scrolls). A tile dragged onto another's place takes it (with a mouse at once, on a touch screen
 * after a long press), the others making way; the order stays for the rest of the call. A tap
 * (touch) or double-click pins a tile.
 */
@Composable
internal fun TileGrid(tiles: List<CallTile>, host: TileHost, modifier: Modifier) {
    BoxWithConstraints(modifier) {
        val density = LocalDensity.current
        val width = constraints.maxWidth.toFloat()
        val height = constraints.maxHeight.toFloat()
        val wide = width > height
        val shape = with(density) {
            gridShape(
                count = tiles.size,
                width = width,
                height = height,
                gap = 8.dp.toPx(),
                minTileWidth = (if (wide) 200.dp else 140.dp).toPx(),
                scrollAspect = if (wide) 4f / 3f else 3f / 4f,
            )
        }
        val contentHeight = max(height, shape.height)
        val ids = tiles.map { it.id }
        // The tile being dragged, where it is (its top-left) and the place it'd take.
        var dragged by remember { mutableStateOf<String?>(null) }
        var dragAt by remember { mutableStateOf(Offset.Zero) }
        var target by remember { mutableIntStateOf(0) }
        val shown = dragged?.let { moveId(ids, it, target) } ?: ids
        val scroll = rememberScrollState()
        Box(Modifier.fillMaxSize().verticalScroll(scroll, enabled = shape.height > height)) {
            Box(Modifier.fillMaxWidth().height(with(density) { contentHeight.toDp() })) {
                // Always in the same order here (by id): tiles move by position, so a new order
                // doesn't rebuild their video.
                tiles.sortedBy { it.id }.forEach { tile ->
                    key(tile.id) {
                        val index = shown.indexOf(tile.id)
                        val slot = gridSlot(index, shown.size, shape, width, contentHeight)
                        val isDragged = dragged == tile.id
                        // Made again (in place) when the grid changes shape, so resizing doesn't animate.
                        val position = remember(shape, width, contentHeight) { Animatable(slot, Offset.VectorConverter) }
                        LaunchedEffect(position, slot, isDragged, if (isDragged) dragAt else Offset.Unspecified) {
                            if (isDragged) position.snapTo(dragAt) else position.animateTo(slot, spring(stiffness = Spring.StiffnessMediumLow))
                        }
                        val drag = object : TileDrag {
                            override val immediate = false

                            override fun start() {
                                dragAt = position.value
                                target = index
                                dragged = tile.id
                            }

                            override fun move(by: Offset) {
                                dragAt += by
                                val centre = dragAt + Offset(shape.tileWidth / 2, shape.tileHeight / 2)
                                target = gridIndexAt(centre, ids.size, shape, width, contentHeight)
                            }

                            override fun end(done: Boolean) {
                                if (done && dragged == tile.id) host.arrangement.move(ids, tile.id, target)
                                dragged = null
                            }
                        }
                        CallTileBox(
                            tile,
                            host,
                            TilePlace.Grid,
                            Modifier
                                .zIndex(if (isDragged) 1f else 0f)
                                .absoluteOffset { (if (isDragged) dragAt else position.value).round() }
                                .size(with(density) { shape.tileWidth.toDp() }, with(density) { shape.tileHeight.toDp() })
                                .graphicsLayer {
                                    if (isDragged) {
                                        scaleX = 1.04f
                                        scaleY = 1.04f
                                        shadowElevation = 12.dp.toPx()
                                        this.shape = RoundedCornerShape(16.dp)
                                    }
                                },
                            drag = drag.takeIf { tiles.size > 1 },
                            onTap = { host.arrangement.pin(tile.id) },
                            onDoubleClick = { host.arrangement.pin(tile.id) },
                        )
                    }
                }
            }
        }
    }
}

/**
 * One person large ([CallLayoutPlan.stage]), the others small in a strip beside it (a wide space)
 * or below it, our own tile floating over it.
 */
@Composable
internal fun StageLayout(plan: CallLayoutPlan, host: TileHost, modifier: Modifier) {
    BoxWithConstraints(modifier) {
        val gap = 8.dp
        when {
            plan.others.isEmpty() -> StageArea(plan, host, Modifier.fillMaxSize())
            stripBeside(maxWidth.value, maxHeight.value) -> {
                val stripWidth = (maxWidth * 0.22f).coerceIn(120.dp, 240.dp)
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    StageArea(plan, host, Modifier.weight(1f).fillMaxHeight())
                    TileStrip(plan.others, host, vertical = true, tileWidth = stripWidth, tileHeight = stripWidth * 0.75f, Modifier.width(stripWidth).fillMaxHeight())
                }
            }
            else -> {
                val stripHeight = (maxHeight * 0.2f).coerceIn(96.dp, 150.dp)
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(gap)) {
                    StageArea(plan, host, Modifier.weight(1f).fillMaxWidth())
                    TileStrip(plan.others, host, vertical = false, tileWidth = stripHeight * 0.8f, tileHeight = stripHeight, Modifier.height(stripHeight).fillMaxWidth())
                }
            }
        }
    }
}

/** The large view: its tile, our own floating over it, or the button that brings ours back. */
@Composable
private fun StageArea(plan: CallLayoutPlan, host: TileHost, modifier: Modifier) {
    val stage = plan.stage ?: return
    BoxWithConstraints(modifier) {
        CallTileBox(
            stage,
            host,
            TilePlace.Stage,
            Modifier.fillMaxSize(),
            // Double-click: only them, filling the screen.
            onDoubleClick = { host.arrangement.showFull(stage.id) },
        )
        plan.floating?.let { floating ->
            FloatingTile(floating, host, Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat()), wide = maxWidth > maxHeight)
        }
        if (plan.selfHidden) ShowSelfButton(host.arrangement)
    }
}

/** The strip of small tiles beside or below the large view; tapping (or double-clicking) one pins it. */
@Composable
private fun TileStrip(tiles: List<CallTile>, host: TileHost, vertical: Boolean, tileWidth: Dp, tileHeight: Dp, modifier: Modifier) {
    val tile: @Composable (CallTile) -> Unit = { shown ->
        CallTileBox(
            shown,
            host,
            TilePlace.Strip,
            Modifier.size(tileWidth, tileHeight),
            onTap = { host.arrangement.pin(shown.id) },
            onDoubleClick = { host.arrangement.pin(shown.id) },
        )
    }
    if (vertical) {
        LazyColumn(modifier, verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically)) {
            items(tiles, key = { it.id }) { tile(it) }
        }
    } else {
        LazyRow(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
            items(tiles, key = { it.id }) { tile(it) }
        }
    }
}

/**
 * Our own tile small over the large view (or theirs, with ours pinned in a call with one other),
 * in a corner of [area]: dragged anywhere, it settles in the nearest corner, remembered for later
 * calls. A tap or click swaps it with the large view (in a call with one other).
 */
@Composable
private fun FloatingTile(tile: CallTile, host: TileHost, area: Size, wide: Boolean) {
    val app = LocalApp.current
    val prefs by app.prefs.prefs.collectAsState()
    val corner by rememberUpdatedState(prefs.callSelfCorner)
    val density = LocalDensity.current
    val shape = RoundedCornerShape(12.dp)
    // As before: wider in a wide space; never more than about a third of it.
    val aspect = if (wide) 4f / 3f else 3f / 4f
    val tileWidth = with(density) { minOf((if (wide) 200.dp else 110.dp).toPx(), area.width * 0.35f, area.height * 0.4f * aspect) }
    val tileSize = Size(tileWidth, tileWidth / aspect)
    val margin = with(density) { 12.dp.toPx() }
    val position = remember { Animatable(cornerPosition(corner, area, tileSize, margin), Offset.VectorConverter) }
    var dragging by remember { mutableStateOf(false) }
    var dragAt by remember { mutableStateOf(Offset.Zero) }
    val scope = rememberCoroutineScope()
    // A new size of the space (or of the tile): straight to its corner, no animation.
    LaunchedEffect(area, tileSize) { if (!dragging && !position.isRunning) position.snapTo(cornerPosition(corner, area, tileSize, margin)) }
    val drag = object : TileDrag {
        override val immediate = true

        override fun start() {
            dragAt = position.value
            dragging = true
        }

        override fun move(by: Offset) {
            dragAt = keepInside(dragAt + by, area, tileSize)
        }

        override fun end(done: Boolean) {
            val settled = nearestCorner(dragAt + Offset(tileSize.width / 2, tileSize.height / 2), area)
            if (settled != corner) app.prefs.update { it.copy(callSelfCorner = settled) }
            scope.launch {
                position.snapTo(dragAt)
                dragging = false
                position.animateTo(cornerPosition(settled, area, tileSize, margin), spring(stiffness = Spring.StiffnessMediumLow))
            }
        }
    }
    val others = host.state.tiles.count { !it.isOwn }
    val swap = {
        if (tile.isOwn) host.arrangement.pin(tile.id) else host.arrangement.pin(null)
    }.takeIf { others == 1 }
    CallTileBox(
        tile,
        host,
        TilePlace.Floating,
        Modifier
            .absoluteOffset { (if (dragging) dragAt else position.value).round() }
            .size(with(density) { tileSize.width.toDp() }, with(density) { tileSize.height.toDp() })
            .shadow(6.dp, shape),
        shape = shape,
        drag = drag,
        onTap = swap,
        onClick = swap,
    )
}

/** Brings our own hidden tile back; in the corner it rests in. */
@Composable
internal fun BoxScope.ShowSelfButton(arrangement: CallArrangement) {
    val prefs by LocalApp.current.prefs.prefs.collectAsState()
    val alignment = when (prefs.callSelfCorner) {
        CallCorner.TopLeft -> AbsoluteAlignment.TopLeft
        CallCorner.TopRight -> AbsoluteAlignment.TopRight
        CallCorner.BottomLeft -> AbsoluteAlignment.BottomLeft
        CallCorner.BottomRight -> AbsoluteAlignment.BottomRight
    }
    val label = stringResource(Res.string.call_show_self)
    Surface(
        onClick = { arrangement.selfHidden = false },
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shadowElevation = 4.dp,
        modifier = Modifier.align(alignment).padding(12.dp).semantics { contentDescription = label },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Icon(Icons.Default.Person, null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(Res.string.call_you), style = MaterialTheme.typography.labelLarge)
        }
    }
}

/**
 * One tile of the call alone, filling its space (the desktop shows one in a window of its own):
 * their video or picture, marks and name; [onDoubleClick] with a mouse, [actions] over its top
 * start.
 */
@Composable
fun CallTileAlone(
    state: CallState,
    tile: CallTile,
    controls: CallControls,
    onDoubleClick: () -> Unit,
    actions: @Composable RowScope.() -> Unit,
) {
    val gestures = remember { TileGestures() }
    gestures.onDoubleClick = onDoubleClick
    TileView(tile, state, controls, Modifier.fillMaxSize().tileInput(gestures), shape = RectangleShape) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.align(Alignment.TopStart).padding(8.dp),
            content = actions,
        )
    }
}
