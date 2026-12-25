package chat.estuary.widgets

import chat.estuary.core.GalleryGroup
import chat.estuary.core.GalleryWidget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AddWidgetTest {
    private fun widget(title: String, about: String) = GalleryWidget(title.lowercase(), title, about, null, null, "https://example.org/$title", null)

    private val groups = listOf(
        GalleryGroup("Plan", listOf(widget("Checklist", "One list for the room"), widget("Countdown", "Days until something"))),
        GalleryGroup("Play", listOf(widget("Ludo", "The board game for the whole room"))),
        GalleryGroup("Empty", emptyList()),
    )

    private fun found(search: String) = groups.matching(search).flatMap { group -> group.widgets.map { it.title } }

    @Test
    fun searchLooksAtTitlesAndDescriptions() {
        assertEquals(listOf("Checklist", "Countdown", "Ludo"), found(" "))
        assertEquals(listOf("Checklist", "Ludo"), found("ROOM"))
        assertEquals(listOf("Ludo"), found("game room"))
        assertEquals(emptyList<String>(), found("chess"))
        assertEquals(listOf("Plan", "Play"), groups.matching("").map { it.title })
    }

    @Test
    fun theSitesIconsAreRead() {
        val icon = siteIcon("M480-80q-83 0-156-31.5T197-197q-54-54-85.5-127T80-480Z")
        assertNotNull(icon)
        assertEquals(960f, icon!!.viewportHeight)
        assertNull(siteIcon("not a path"))
    }
}
