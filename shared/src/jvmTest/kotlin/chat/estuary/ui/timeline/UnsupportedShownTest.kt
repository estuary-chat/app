package chat.estuary.ui.timeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnsupportedShownTest {
    @Test
    fun whatOnlyThePhoneCanShowAlwaysShows() {
        val none = UnsupportedShown(show = false)
        assertTrue(none.shows("unavailable"))
        assertTrue(none.shows("view_once"))
        assertFalse(none.shows("group_invite"))
        assertFalse(none.shows(null))
    }

    @Test
    fun hiddenKindsAndWidgetsDataDont() {
        val some = UnsupportedShown(hiddenTypes = listOf("net.nordeck."), widgetTypes = setOf("chat.example.move"))
        assertFalse(some.shows("net.nordeck.poll.vote"))
        assertFalse(some.shows("chat.example.move"))
        assertTrue(some.shows("chat.example.moves"))
        assertTrue(some.shows("com.example.thing"))
    }

    @Test
    fun linksAreToldApart() {
        assertEquals(LinkKind.WhatsApp("+919876543210"), linkKind("https://wa.me/919876543210"))
        assertEquals(LinkKind.WhatsApp(null), linkKind("https://chat.whatsapp.com/AbCdEfGhIjKlMnOpQrStUv"))
        assertEquals(LinkKind.Matrix, linkKind("https://matrix.to/#/@alice:example.org"))
        assertEquals(LinkKind.Email("alice@example.org"), linkKind("mailto:alice@example.org?subject=Hi"))
        assertEquals(LinkKind.Phone("+91 98765"), linkKind("tel:+91%2098765"))
        assertEquals(LinkKind.Web, linkKind("https://example.org"))
        assertEquals(LinkKind.Other, linkKind("geo:1,2"))
    }
}
