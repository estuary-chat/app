package chat.estuary.calls

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import chat.estuary.prefs.AppPrefsStore
import chat.estuary.prefs.CallCorner
import chat.estuary.prefs.CallLayoutMode
import chat.estuary.prefs.PropertiesFileStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class CallLayoutTest {

    private object Picture : CallVideo

    private fun tile(
        id: String,
        own: Boolean = false,
        speaking: Boolean = false,
        video: Boolean = false,
        screen: Boolean = false,
    ) = CallTile(
        id = id,
        name = id,
        avatarUrl = null,
        isOwn = own,
        speaking = speaking,
        micOn = true,
        video = if (video || screen) Picture else null,
        screen = screen,
    )

    private val me = tile("own", own = true)
    private val ana = tile("ana")
    private val ben = tile("ben")
    private val cy = tile("cy")

    private fun ids(tiles: List<CallTile>) = tiles.map { it.id }

    @Test
    fun theUsersOrderComesFirstAndNewcomersFollow() {
        val tiles = listOf(me, ana, ben)
        assertEquals(tiles, orderTiles(tiles, emptyList()))
        // Someone who left is skipped; someone new joins at the end.
        assertEquals(listOf("ben", "own", "ana", "cy"), ids(orderTiles(tiles + cy, listOf("ben", "gone", "own", "ana"))))
        assertEquals(listOf("ben", "own", "ana"), ids(orderTiles(tiles, listOf("ben"))))
    }

    @Test
    fun movingATile() {
        val list = listOf("a", "b", "c", "d")
        assertEquals(listOf("b", "c", "a", "d"), moveId(list, "a", 2))
        assertEquals(listOf("b", "c", "d", "a"), moveId(list, "a", 10))
        assertEquals(listOf("d", "a", "b", "c"), moveId(list, "d", -3))
        assertEquals(list, moveId(list, "x", 1))

        // Tiles not in the grid (a window of their own) keep their place after the others.
        val arrangement = CallArrangement()
        arrangement.move(listOf("a", "b", "c"), "c", 0)
        assertEquals(listOf("c", "a", "b"), arrangement.order)
        arrangement.move(listOf("c", "a"), "a", 0)
        assertEquals(listOf("a", "c", "b"), arrangement.order)
        arrangement.resetOrder()
        assertTrue(arrangement.order.isEmpty())
    }

    @Test
    fun pinsAndWindowsGoWithWhoLeft() {
        val arrangement = CallArrangement()
        arrangement.showFull("ana")
        arrangement.popOut("ben")
        assertEquals("ana", arrangement.pinned)
        assertTrue(arrangement.fullView)
        arrangement.forgetGone(listOf("own", "ana", "ben"))
        assertEquals("ana", arrangement.pinned)
        arrangement.forgetGone(listOf("own"))
        assertNull(arrangement.pinned)
        assertFalse(arrangement.fullView)
        assertTrue(arrangement.popOuts.isEmpty())
        // A pinned tile opened in a window of its own is no longer pinned here.
        arrangement.pin("cy")
        arrangement.popOut("cy")
        assertNull(arrangement.pinned)
        assertEquals(listOf("cy"), arrangement.popOuts)
        arrangement.bringBack("cy")
        assertTrue(arrangement.popOuts.isEmpty())
    }

    @Test
    fun theSpotlightFollowsSharedScreensThenSpeakers() {
        assertNull(nextSpotlight(listOf(me), null, emptySet()))
        // Nobody speaks: the first with video, else the first.
        assertEquals("ana", nextSpotlight(listOf(me, ana, ben), null, emptySet()))
        assertEquals("ben", nextSpotlight(listOf(me, ana, tile("ben", video = true)), null, emptySet()))
        // Whoever speaks; the last one stays when nobody does.
        val benSpeaks = listOf(me, ana, tile("ben", speaking = true))
        assertEquals("ben", nextSpotlight(benSpeaks, "ana", emptySet()))
        assertEquals("ben", nextSpotlight(listOf(me, ana, ben), "ben", emptySet()))
        // ... unless they show nothing and someone else shows video.
        assertEquals("ana", nextSpotlight(listOf(me, tile("ana", video = true), ben), "ben", emptySet()))
        // Of two speaking, the one already shown stays.
        assertEquals("cy", nextSpotlight(listOf(me, tile("ana", speaking = true), tile("cy", speaking = true)), "cy", emptySet()))
        // A newly shared screen takes it from a speaker...
        val sharing = listOf(me, tile("ana", speaking = true), tile("ben", screen = true))
        assertEquals("ben", nextSpotlight(sharing, "ana", emptySet()))
        // ... and keeps it while others speak.
        assertEquals("ben", nextSpotlight(sharing, "ben", setOf("ben")))
        // Another screen shared later takes it over.
        val both = listOf(me, tile("ana", screen = true), tile("ben", screen = true))
        assertEquals("ana", nextSpotlight(both, "ben", setOf("ben")))
        // Our own tile is never the spotlight.
        assertEquals("ana", nextSpotlight(listOf(tile("own", own = true, speaking = true, screen = true), ana), null, emptySet()))
    }

    @Test
    fun theArrangementRemembersTheSpotlight() {
        val arrangement = CallArrangement()
        assertEquals("ana", arrangement.followSpotlight(listOf(me, tile("ana", speaking = true), ben)))
        // Ben speaks, then nobody: Ben stays.
        assertEquals("ben", arrangement.followSpotlight(listOf(me, ana, tile("ben", speaking = true))))
        assertEquals("ben", arrangement.followSpotlight(listOf(me, ana, ben)))
        // Ana shares her screen: hers, and it stays while Ben speaks.
        assertEquals("ana", arrangement.followSpotlight(listOf(me, tile("ana", screen = true), ben)))
        assertEquals("ana", arrangement.followSpotlight(listOf(me, tile("ana", screen = true), tile("ben", speaking = true))))
    }

    @Test
    fun aloneShowsOurselves() {
        val plan = planLayout(listOf(me), CallLayoutMode.Grid, null, null, selfHidden = true, fullView = false)
        assertEquals(me, plan.stage)
        assertNull(plan.floating)
        assertFalse(plan.selfHidden)
    }

    @Test
    fun autoLayout() {
        // One other: them large, us floating.
        val one = planLayout(listOf(me, ana), CallLayoutMode.Auto, null, "ana", selfHidden = false, fullView = false)
        assertEquals(ana, one.stage)
        assertEquals(me, one.floating)
        assertTrue(one.others.isEmpty())
        // More: a grid of everyone, in order.
        val more = planLayout(listOf(me, ana, ben), CallLayoutMode.Auto, null, "ana", selfHidden = false, fullView = false)
        assertNull(more.stage)
        assertEquals(listOf("own", "ana", "ben"), ids(more.others))
        assertNull(more.floating)
        // A shared screen: large, the others in the strip, us floating.
        val screen = tile("ben", screen = true)
        val sharing = planLayout(listOf(me, ana, screen), CallLayoutMode.Auto, null, "ben", selfHidden = false, fullView = false)
        assertEquals(screen, sharing.stage)
        assertEquals(listOf("ana"), ids(sharing.others))
        assertEquals(me, sharing.floating)
    }

    @Test
    fun spotlightAndGridLayouts() {
        val spot = planLayout(listOf(me, ana, ben, cy), CallLayoutMode.Spotlight, null, "ben", selfHidden = false, fullView = false)
        assertEquals(ben, spot.stage)
        assertEquals(listOf("ana", "cy"), ids(spot.others))
        assertEquals(me, spot.floating)
        // Nobody followed yet: the first other.
        assertEquals(ana, planLayout(listOf(me, ana, ben), CallLayoutMode.Spotlight, null, null, false, false).stage)
        // Grid: everyone the same, even with one other.
        val grid = planLayout(listOf(me, ana), CallLayoutMode.Grid, null, "ana", selfHidden = false, fullView = false)
        assertNull(grid.stage)
        assertEquals(listOf("own", "ana"), ids(grid.others))
    }

    @Test
    fun pinningAndFullView() {
        // A pin is large in any layout.
        val pinned = planLayout(listOf(me, ana, ben), CallLayoutMode.Grid, "ben", "ana", selfHidden = false, fullView = false)
        assertEquals(ben, pinned.stage)
        assertEquals(listOf("ana"), ids(pinned.others))
        assertEquals(me, pinned.floating)
        // Ours pinned with one other: they float instead.
        val swapped = planLayout(listOf(me, ana), CallLayoutMode.Auto, "own", "ana", selfHidden = false, fullView = false)
        assertEquals(me, swapped.stage)
        assertEquals(ana, swapped.floating)
        // Ours pinned with more: nobody floats.
        val ours = planLayout(listOf(me, ana, ben), CallLayoutMode.Spotlight, "own", "ana", selfHidden = false, fullView = false)
        assertNull(ours.floating)
        assertEquals(listOf("ana", "ben"), ids(ours.others))
        // Full view: only them.
        val full = planLayout(listOf(me, ana, ben), CallLayoutMode.Auto, "ben", "ana", selfHidden = false, fullView = true)
        assertEquals(ben, full.stage)
        assertTrue(full.fullView)
        assertTrue(full.others.isEmpty())
        assertNull(full.floating)
        // Full view needs a pin; a pin of someone gone counts for nothing.
        assertFalse(planLayout(listOf(me, ana, ben), CallLayoutMode.Spotlight, null, "ana", false, fullView = true).fullView)
        assertNull(planLayout(listOf(me, ana, ben), CallLayoutMode.Grid, "gone", null, false, fullView = true).stage)
    }

    @Test
    fun hidingOurOwnTile() {
        val one = planLayout(listOf(me, ana), CallLayoutMode.Auto, null, "ana", selfHidden = true, fullView = false)
        assertNull(one.floating)
        assertTrue(one.selfHidden)
        val grid = planLayout(listOf(me, ana, ben), CallLayoutMode.Grid, null, null, selfHidden = true, fullView = false)
        assertEquals(listOf("ana", "ben"), ids(grid.others))
        assertTrue(grid.selfHidden)
        // Pinned, ours shows anyway.
        val pinned = planLayout(listOf(me, ana, ben), CallLayoutMode.Grid, "own", null, selfHidden = true, fullView = false)
        assertEquals(me, pinned.stage)
        assertFalse(pinned.selfHidden)
    }

    @Test
    fun pictureInPictureShowsThePinnedTile() {
        val talking = tile("ben", speaking = true)
        assertEquals(ana, pictureInPictureTile(listOf(me, ana, talking), "ana"))
        assertEquals(talking, pictureInPictureTile(listOf(me, ana, talking), null))
        assertEquals(talking, pictureInPictureTile(listOf(me, ana, talking), "gone"))
        val showing = tile("ana", video = true)
        assertEquals(showing, pictureInPictureTile(listOf(me, ben, showing), null))
        assertEquals(ben, pictureInPictureTile(listOf(me, ben), null))
        assertEquals(me, pictureInPictureTile(listOf(me), null))
        assertNull(pictureInPictureTile(emptyList(), null))
    }

    @Test
    fun theStripGoesBesideInAWideSpace() {
        assertTrue(stripBeside(1000f, 500f))
        assertFalse(stripBeside(400f, 800f))
        // Near square: below.
        assertFalse(stripBeside(500f, 480f))
    }

    @Test
    fun gridShapes() {
        // One tile fills a landscape space.
        val one = gridShape(1, 1000f, 600f, gap = 8f, minTileWidth = 200f, scrollAspect = 4f / 3f)
        assertEquals(1, one.columns)
        assertEquals(1000f, one.tileWidth, 0.01f)
        assertEquals(600f, one.tileHeight, 0.01f)
        // Two on a phone: one above the other.
        val two = gridShape(2, 360f, 640f, gap = 8f, minTileWidth = 140f, scrollAspect = 3f / 4f)
        assertEquals(1, two.columns)
        assertEquals(2, two.rows)
        assertEquals(316f, two.tileHeight, 0.01f)
        // Four in a window: two by two.
        val four = gridShape(4, 1000f, 600f, gap = 8f, minTileWidth = 200f, scrollAspect = 4f / 3f)
        assertEquals(2, four.columns)
        assertEquals(2, four.rows)
        // A tall cell isn't stretched past the narrowest shape.
        val narrow = gridShape(2, 200f, 1000f, gap = 0f, minTileWidth = 50f, scrollAspect = 3f / 4f)
        assertTrue(narrow.tileWidth / narrow.tileHeight >= 0.6f - 0.001f)
        // Too many for the space: tiles of the smallest width, scrolling.
        val many = gridShape(30, 360f, 600f, gap = 8f, minTileWidth = 140f, scrollAspect = 3f / 4f)
        assertEquals(2, many.columns)
        assertEquals(15, many.rows)
        assertEquals(176f, many.tileWidth, 0.01f)
        assertTrue(many.height > 600f)
    }

    @Test
    fun gridSlotsAndDropping() {
        val shape = GridShape(columns = 2, rows = 2, tileWidth = 100f, tileHeight = 50f, gap = 10f)
        // 210 × 110 of tiles in a 300 × 200 space: centred.
        assertEquals(Offset(45f, 45f), gridSlot(0, 4, shape, 300f, 200f))
        assertEquals(Offset(155f, 45f), gridSlot(1, 4, shape, 300f, 200f))
        assertEquals(Offset(45f, 105f), gridSlot(2, 4, shape, 300f, 200f))
        // A last row of one: centred too.
        assertEquals(Offset(100f, 105f), gridSlot(2, 3, shape, 300f, 200f))
        // Each slot's centre is that slot; anywhere goes to the nearest.
        for (index in 0 until 4) {
            val centre = gridSlot(index, 4, shape, 300f, 200f) + Offset(50f, 25f)
            assertEquals(index, gridIndexAt(centre, 4, shape, 300f, 200f))
        }
        assertEquals(3, gridIndexAt(Offset(299f, 199f), 4, shape, 300f, 200f))
        assertEquals(0, gridIndexAt(Offset(0f, 0f), 4, shape, 300f, 200f))
        assertEquals(0, gridIndexAt(Offset(500f, 500f), 1, shape, 300f, 200f))
    }

    @Test
    fun ourTileSnapsToTheNearestCorner() {
        val area = Size(400f, 800f)
        assertEquals(CallCorner.TopLeft, nearestCorner(Offset(100f, 100f), area))
        assertEquals(CallCorner.TopRight, nearestCorner(Offset(300f, 399f), area))
        assertEquals(CallCorner.BottomLeft, nearestCorner(Offset(199f, 401f), area))
        assertEquals(CallCorner.BottomRight, nearestCorner(Offset(390f, 790f), area))
        val tile = Size(100f, 150f)
        assertEquals(Offset(12f, 12f), cornerPosition(CallCorner.TopLeft, area, tile, 12f))
        assertEquals(Offset(288f, 12f), cornerPosition(CallCorner.TopRight, area, tile, 12f))
        assertEquals(Offset(12f, 638f), cornerPosition(CallCorner.BottomLeft, area, tile, 12f))
        assertEquals(Offset(288f, 638f), cornerPosition(CallCorner.BottomRight, area, tile, 12f))
        // Dragged past the edges, it stays inside.
        assertEquals(Offset(0f, 650f), keepInside(Offset(-50f, 900f), area, tile))
        assertEquals(Offset(300f, 0f), keepInside(Offset(350f, -1f), area, tile))
    }

    @Test
    fun theLayoutAndCornerAreRemembered() {
        val dir = Files.createTempDirectory("estuary-call-prefs-test").toFile()
        try {
            val file = dir.resolve("prefs.properties")
            val first = AppPrefsStore(PropertiesFileStore(file))
            assertEquals(CallLayoutMode.Auto, first.current.callLayout)
            assertEquals(CallCorner.BottomRight, first.current.callSelfCorner)
            first.update { it.copy(callLayout = CallLayoutMode.Grid, callSelfCorner = CallCorner.TopLeft) }
            val reopened = AppPrefsStore(PropertiesFileStore(file)).current
            assertEquals(CallLayoutMode.Grid, reopened.callLayout)
            assertEquals(CallCorner.TopLeft, reopened.callSelfCorner)
        } finally {
            dir.deleteRecursively()
        }
    }
}
