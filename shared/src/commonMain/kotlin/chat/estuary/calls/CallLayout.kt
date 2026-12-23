package chat.estuary.calls

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import chat.estuary.prefs.CallCorner
import chat.estuary.prefs.CallLayoutMode
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max

/**
 * How the user arranged this call's screen, for as long as the call lasts (nothing here outlives
 * it; the layout and our own tile's corner are preferences instead): who's pinned to the large
 * view and whether only they show, the tiles' order, our own tile hidden, and (the desktop) tiles
 * moved to windows of their own.
 */
@Stable
class CallArrangement {
    /** The tile pinned to the large view, by id; `null`: the screen picks. */
    var pinned by mutableStateOf<String?>(null)
        private set

    /** Only [pinned] shows, filling the screen; the controls hide until wanted. */
    var fullView by mutableStateOf(false)
        private set

    /** Our own tile is hidden (a small button brings it back). */
    var selfHidden by mutableStateOf(false)

    /** The order the user dragged the tiles into, by id; tiles not in it follow as they came. */
    var order by mutableStateOf<List<String>>(emptyList())
        private set

    /** Tiles shown in windows of their own instead (the desktop), by id. */
    var popOuts by mutableStateOf<List<String>>(emptyList())
        private set

    // Who the spotlight followed last and the screens shared then: plain fields, moved on as the
    // screen works out its layout.
    private var spotlight: String? = null
    private var shared: Set<String> = emptySet()

    /** Pins [id] to the large view; `null` unpins (and leaves full view). */
    fun pin(id: String?) {
        pinned = id
        if (id == null) fullView = false
    }

    /** Shows only [id] ([fullView]), pinned. */
    fun showFull(id: String) {
        pinned = id
        fullView = true
    }

    fun leaveFullView() {
        fullView = false
    }

    /** Moves tile [id] to [to] among the tiles [shown] in this order (the grid's). */
    fun move(shown: List<String>, id: String, to: Int) {
        order = moveId(shown, id, to) + order.filter { it !in shown }
    }

    fun resetOrder() {
        order = emptyList()
    }

    /** Shows tile [id] in a window of its own (and no longer here). */
    fun popOut(id: String) {
        if (pinned == id) pin(null)
        if (id !in popOuts) popOuts = popOuts + id
    }

    /** Back from its own window. */
    fun bringBack(id: String) {
        popOuts = popOuts - id
    }

    /** Forgets the pin and windows of tiles no longer in the call ([ids]: those in it). */
    fun forgetGone(ids: Collection<String>) {
        if (pinned != null && pinned !in ids) pin(null)
        if (popOuts.any { it !in ids }) popOuts = popOuts.filter { it in ids }
    }

    /** Who the spotlight follows now ([nextSpotlight]), remembered for the next change. */
    internal fun followSpotlight(tiles: List<CallTile>): String? {
        val next = nextSpotlight(tiles, spotlight, shared)
        spotlight = next
        shared = tiles.filter { it.screen && !it.isOwn }.mapTo(HashSet()) { it.id }
        return next
    }
}

/** A [CallArrangement] for as long as the screen that remembers it (the call). */
@Composable
fun rememberCallArrangement(): CallArrangement = remember { CallArrangement() }

/**
 * What a call window can do besides (the desktop's): fill the screen, and show tiles in windows
 * of their own ([CallArrangement.popOut]).
 */
interface CallWindowing {
    val fullScreen: Boolean

    fun setFullScreen(on: Boolean)
}

/** [tiles] in the user's [order] (by id); tiles not in it follow, in the call's own order. */
internal fun orderTiles(tiles: List<CallTile>, order: List<String>): List<CallTile> {
    if (order.isEmpty()) return tiles
    val byId = tiles.associateBy { it.id }
    val placed = order.mapNotNull { byId[it] }
    val known = order.toSet()
    return placed + tiles.filter { it.id !in known }
}

/** [ids] with [id] moved to [to] (kept within the list); unchanged without [id]. */
internal fun moveId(ids: List<String>, id: String, to: Int): List<String> {
    if (id !in ids) return ids
    val rest = ids.filter { it != id }.toMutableList()
    rest.add(to.coerceIn(0, rest.size), id)
    return rest
}

/**
 * Who the large view follows with nobody pinned, among the others in [tiles] (by id): a screen
 * shared since the last look ([shared]: the screens shared then), else [previous] while they
 * still share theirs, else any shared screen; else whoever speaks ([previous] first); else
 * [previous] still (the last speaker stays), unless they show no video and someone else does;
 * else the first with video, else the first. `null` with nobody else in the call.
 */
internal fun nextSpotlight(tiles: List<CallTile>, previous: String?, shared: Set<String>): String? {
    val remote = tiles.filter { !it.isOwn }
    if (remote.isEmpty()) return null
    val last = remote.firstOrNull { it.id == previous }
    remote.firstOrNull { it.screen && it.id !in shared }?.let { return it.id }
    if (last != null && last.screen) return last.id
    remote.firstOrNull { it.screen }?.let { return it.id }
    if (last != null && last.speaking) return last.id
    remote.firstOrNull { it.speaking }?.let { return it.id }
    if (last != null && (last.video != null || remote.none { it.video != null })) return last.id
    return (remote.firstOrNull { it.video != null } ?: remote.first()).id
}

/** What the call screen shows ([planLayout]). */
internal data class CallLayoutPlan(
    /** Large: pinned, or followed by the spotlight; `null`: everyone in a grid. */
    val stage: CallTile?,
    /** With [stage], the others, small in a strip beside it; without, the grid's tiles. */
    val others: List<CallTile>,
    /**
     * Small over the large view, movable: our own tile (in a call with one other, theirs when
     * ours is pinned).
     */
    val floating: CallTile?,
    /** Our own tile is hidden: a small button brings it back. */
    val selfHidden: Boolean,
    /** Only [stage], filling the screen. */
    val fullView: Boolean = false,
)

/**
 * Lays out [tiles] (in their order) by the user's [mode], [pinned] tile and [spotlight] (who the
 * large view follows when nobody's pinned):
 *
 * - Alone: our own tile, whole.
 * - A pinned tile is large in any mode, the others in a strip; with [fullView] it's alone.
 * - [CallLayoutMode.Auto]: with one other person they're large; with more, a grid, unless
 *   someone shares their screen (then large, as the spotlight picks shared screens first).
 * - [CallLayoutMode.Spotlight]: the spotlight's person large, the others in a strip.
 * - [CallLayoutMode.Grid]: everyone the same size.
 *
 * With someone else large our own tile floats over them; with ours pinned in a call with one
 * other, theirs floats. [selfHidden] leaves ours out unless it's the one pinned.
 */
internal fun planLayout(
    tiles: List<CallTile>,
    mode: CallLayoutMode,
    pinned: String?,
    spotlight: String?,
    selfHidden: Boolean,
    fullView: Boolean,
): CallLayoutPlan {
    val own = tiles.firstOrNull { it.isOwn }
    val remote = tiles.filter { !it.isOwn }
    val pin = tiles.firstOrNull { it.id == pinned }
    if (remote.isEmpty()) {
        return CallLayoutPlan(stage = own, others = emptyList(), floating = null, selfHidden = false, fullView = fullView && pin != null)
    }
    val followed = remote.firstOrNull { it.id == spotlight } ?: remote.first()
    val stage = pin ?: when (mode) {
        CallLayoutMode.Grid -> null
        CallLayoutMode.Spotlight -> followed
        CallLayoutMode.Auto -> followed.takeIf { remote.size == 1 || it.screen }
    }
    if (stage != null && pin != null && fullView) {
        return CallLayoutPlan(stage = stage, others = emptyList(), floating = null, selfHidden = false, fullView = true)
    }
    val hideOwn = selfHidden && own != null && stage?.isOwn != true
    if (stage == null) {
        return CallLayoutPlan(stage = null, others = tiles.filter { !(hideOwn && it.isOwn) }, floating = null, selfHidden = hideOwn)
    }
    val floating = when {
        !stage.isOwn -> own.takeUnless { hideOwn }
        remote.size == 1 -> remote.single()
        else -> null
    }
    val others = tiles.filter { it.id != stage.id && it.id != floating?.id && !(hideOwn && it.isOwn) }
    return CallLayoutPlan(stage = stage, others = others, floating = floating, selfHidden = hideOwn)
}

/** The tile the picture-in-picture window shows: the pinned one, else as [smallTile] picks. */
internal fun pictureInPictureTile(tiles: List<CallTile>, pinned: String?): CallTile? =
    tiles.firstOrNull { it.id == pinned } ?: smallTile(tiles)

/** The most relevant tile alone: whoever speaks, else who shows video, else the first other one, else us. */
internal fun smallTile(tiles: List<CallTile>): CallTile? {
    val remote = tiles.filter { !it.isOwn }
    return remote.firstOrNull { it.speaking } ?: remote.firstOrNull { it.video != null } ?: remote.firstOrNull()
        ?: tiles.firstOrNull { it.isOwn }
}

/** The strip of small tiles goes beside the large view in a wide space, below it otherwise. */
internal fun stripBeside(width: Float, height: Float): Boolean = width >= height * 1.15f

/** A grid: [columns] across, [rows] down, of tiles [tileWidth] × [tileHeight] with [gap] between. */
internal data class GridShape(val columns: Int, val rows: Int, val tileWidth: Float, val tileHeight: Float, val gap: Float) {
    val height: Float get() = rows * tileHeight + (rows - 1).coerceAtLeast(0) * gap
}

/**
 * The grid for [count] tiles in [width] × [height], [gap] apart: the number of columns that makes
 * the tiles largest, each filling its cell but no wider than [maxAspect] (width over height) nor
 * narrower than [minAspect]. Where that would make tiles narrower than [minTileWidth], as many
 * columns of that width as fit, [scrollAspect] in shape, and the grid scrolls.
 */
internal fun gridShape(
    count: Int,
    width: Float,
    height: Float,
    gap: Float,
    minTileWidth: Float,
    scrollAspect: Float,
    minAspect: Float = 0.6f,
    maxAspect: Float = 1.8f,
): GridShape {
    val n = count.coerceAtLeast(1)
    var best: GridShape? = null
    for (columns in 1..n) {
        val rows = ceil(n / columns.toFloat()).toInt()
        val cellWidth = (width - gap * (columns - 1)) / columns
        val cellHeight = (height - gap * (rows - 1)) / rows
        if (cellWidth <= 0f || cellHeight <= 0f) continue
        var w = cellWidth
        var h = cellHeight
        if (w / h > maxAspect) w = h * maxAspect
        if (w / h < minAspect) h = w / minAspect
        // Ties go to fewer columns.
        if (best == null || w * h > best.tileWidth * best.tileHeight + 0.5f) best = GridShape(columns, rows, w, h, gap)
    }
    if (best != null && best.tileWidth >= minTileWidth) return best
    val columns = max(1, floor((width + gap) / (minTileWidth + gap)).toInt()).coerceAtMost(n)
    val w = max(1f, (width - gap * (columns - 1)) / columns)
    return GridShape(columns, ceil(n / columns.toFloat()).toInt(), w, w / scrollAspect, gap)
}

/**
 * Where tile [index] of [count] sits in [shape] within [width] × [height] (its top-left): row by
 * row, each row centred (a last, shorter one too), the whole centred when shorter than [height].
 */
internal fun gridSlot(index: Int, count: Int, shape: GridShape, width: Float, height: Float): Offset {
    val row = index / shape.columns
    val column = index % shape.columns
    val inRow = minOf(shape.columns, count - row * shape.columns).coerceAtLeast(1)
    val rowWidth = inRow * shape.tileWidth + (inRow - 1) * shape.gap
    val x = (width - rowWidth) / 2 + column * (shape.tileWidth + shape.gap)
    val top = max(0f, (height - shape.height) / 2)
    return Offset(x, top + row * (shape.tileHeight + shape.gap))
}

/** The slot of [count] in [shape] whose centre is nearest [point] (as [gridSlot] places them). */
internal fun gridIndexAt(point: Offset, count: Int, shape: GridShape, width: Float, height: Float): Int {
    if (count <= 1) return 0
    val half = Offset(shape.tileWidth / 2, shape.tileHeight / 2)
    return (0 until count).minBy { index -> (gridSlot(index, count, shape, width, height) + half - point).getDistanceSquared() }
}

/** The corner of [area] nearest a small tile whose centre is at [centre]. */
internal fun nearestCorner(centre: Offset, area: Size): CallCorner {
    val left = centre.x < area.width / 2
    val top = centre.y < area.height / 2
    return when {
        top && left -> CallCorner.TopLeft
        top -> CallCorner.TopRight
        left -> CallCorner.BottomLeft
        else -> CallCorner.BottomRight
    }
}

/** Where a small [tile] rests in [corner] of [area], [margin] in from its edges (its top-left). */
internal fun cornerPosition(corner: CallCorner, area: Size, tile: Size, margin: Float): Offset {
    val left = margin
    val right = max(margin, area.width - tile.width - margin)
    val top = margin
    val bottom = max(margin, area.height - tile.height - margin)
    return when (corner) {
        CallCorner.TopLeft -> Offset(left, top)
        CallCorner.TopRight -> Offset(right, top)
        CallCorner.BottomLeft -> Offset(left, bottom)
        CallCorner.BottomRight -> Offset(right, bottom)
    }
}

/** [position] (a small [tile]'s top-left) kept inside [area]. */
internal fun keepInside(position: Offset, area: Size, tile: Size): Offset = Offset(
    position.x.coerceIn(0f, max(0f, area.width - tile.width)),
    position.y.coerceIn(0f, max(0f, area.height - tile.height)),
)
