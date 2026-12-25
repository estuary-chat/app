package chat.estuary.widgets

import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import chat.estuary.core.ChatRef
import chat.estuary.core.NetworkKind
import chat.estuary.core.RoomWidget
import chat.estuary.core.WidgetKind
import chat.estuary.prefs.KeyValueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetsTest {

    private class MemoryStore : KeyValueStore {
        val values = mutableMapOf<String, Any>()
        override fun contains(key: String) = key in values
        override fun getBoolean(key: String, default: Boolean) = values[key] as? Boolean ?: default
        override fun getInt(key: String, default: Int) = values[key] as? Int ?: default
        override fun getFloat(key: String, default: Float) = values[key] as? Float ?: default
        override fun getString(key: String) = values[key] as? String
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String) = values[key] as? Set<String>
        override fun allStrings() = values.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap()
        override fun keys() = values.keys.toSet()
        override fun edit(changes: KeyValueStore.Editor.() -> Unit) {
            object : KeyValueStore.Editor {
                override fun putBoolean(key: String, value: Boolean) { values[key] = value }
                override fun putInt(key: String, value: Int) { values[key] = value }
                override fun putFloat(key: String, value: Float) { values[key] = value }
                override fun putString(key: String, value: String) { values[key] = value }
                override fun putStringSet(key: String, value: Set<String>) { values[key] = value }
                override fun remove(key: String) { values.remove(key) }
            }.changes()
        }
    }

    private val chat = ChatRef("acct", NetworkKind.MATRIX, "!room:example.org")

    private fun widget(id: String = "notes", url: String = "https://notes.example.org/?r=\$matrix_room_id") =
        RoomWidget(id, "Shared notes", WidgetKind.CUSTOM, "m.custom", url, "@a:example.org", null, null)

    @Test
    fun describesCapabilities() {
        val read = describeCapability("org.matrix.msc2762.receive.event:m.room.message#m.text")
        assertEquals(CapabilityAction.ReadEvents, read.action)
        assertEquals("m.room.message", read.eventType)
        assertEquals("m.text", read.detail)
        assertTrue(read.readsMessages())
        val name = describeCapability("org.matrix.msc2762.send.state_event:m.room.name")
        assertEquals(CapabilityAction.SendState, name.action)
        assertNull(name.detail)
        assertTrue(name.actsAsUser())
        assertEquals(CapabilityAction.Download, describeCapability("org.matrix.msc4039.download_file").action)
        assertEquals(CapabilityAction.Other, describeCapability("m.always_on_screen").action)
    }

    @Test
    fun domainOfTemplatedAddresses() {
        assertEquals("notes.example.org", widgetDomain("https://notes.example.org/p/\$matrix_room_id"))
        assertEquals("pad.example.org:8443", widgetDomain("https://user@Pad.Example.org:8443?x=1"))
        assertNull(widgetDomain("not a url"))
    }

    @Test
    fun remembersGrantsPerAddress() {
        val prefs = WidgetPrefs(MemoryStore())
        val asked = listOf("a", "b")
        assertNull(prefs.rememberedGrant(chat, widget(), asked))
        prefs.rememberGrant(chat, widget(), asked, listOf("a"))
        assertEquals(listOf("a"), prefs.rememberedGrant(chat, widget(), asked))
        // Something new is asked: ask again.
        assertNull(prefs.rememberedGrant(chat, widget(), listOf("a", "c")))
        // Allowed midway (asked for while it ran): given at the start too, though not asked for again.
        prefs.rememberGrant(chat, widget(), listOf("c"), listOf("c"))
        assertEquals(setOf("a", "c"), prefs.rememberedGrant(chat, widget(), asked)?.toSet())
        // The widget moved to another address: everything is asked again.
        assertNull(prefs.rememberedGrant(chat, widget(url = "https://evil.example.net/"), asked))
        prefs.forgetPermissions(chat, "notes")
        assertNull(prefs.rememberedGrant(chat, widget(), asked))
    }

    @Test
    fun consentAndIdentityFollowTheAddress() {
        val prefs = WidgetPrefs(MemoryStore())
        assertFalse(prefs.trusted(chat, widget()))
        prefs.trust(chat, widget())
        assertTrue(prefs.trusted(chat, widget()))
        assertFalse(prefs.trusted(chat, widget(url = "https://other.example.org/")))
        prefs.setIdentity(chat, widget(), true)
        assertEquals(true, prefs.identity(chat, widget()))
        assertNull(prefs.identity(chat, widget(url = "https://other.example.org/")))
    }

    @Test
    fun chipComesBackWhenWidgetsChange() {
        val prefs = WidgetPrefs(MemoryStore())
        val one = listOf(widget())
        assertTrue(prefs.chipShown(chat, one))
        prefs.closeChip(chat, one)
        assertFalse(prefs.chipShown(chat, one))
        assertTrue(prefs.chipShown(chat, one + widget(id = "dash", url = "https://dash.example.org/")))
        prefs.showChip(chat)
        assertTrue(prefs.chipShown(chat, one))
    }

    @Test
    fun modeAndHeightAreRemembered() {
        val prefs = WidgetPrefs(MemoryStore())
        assertEquals(WidgetMode.Sheet, prefs.mode(chat, "notes"))
        prefs.setMode(chat, "notes", WidgetMode.Pinned)
        assertEquals(WidgetMode.Pinned, prefs.mode(chat, "notes"))
        prefs.setPinnedHeight(chat, "notes", 0.9f)
        assertEquals(WidgetPrefs.MAX_PINNED_HEIGHT, prefs.pinnedHeight(chat, "notes"))
    }

    @Test
    fun hostAddressCarriesTheWidgetInItsFragment() {
        assertEquals("https%3A%2F%2Fa.example%2F%3Fx%3D1%26y%3D%24z", encodeUriComponent("https://a.example/?x=1&y=\$z"))
    }

    @Test
    fun coloursAreAllThereInOrder() {
        val colors = lightColorScheme(
            primary = Color(0xFF00000A),
            surface = Color(0xFFFFFFFF),
            surfaceContainerLowest = Color.Black,
            inversePrimary = Color(0xFFABCDEF),
        ).forWidgets().split('.')
        assertEquals(29, colors.size)
        assertTrue(colors.all { it.matches(Regex("[0-9a-f]{6}")) })
        assertEquals("00000a", colors[0])
        assertEquals("ffffff", colors[16])
        assertEquals("000000", colors[21])
        assertEquals("abcdef", colors[28])
    }

    @Test
    fun readsTheDialogAnWidgetAsksFor() {
        val definition = """
            {"type":"m.custom","url":"https://poll.example.org/#/create-poll?widgetId=${'$'}matrix_widget_id","name":"Create new poll",
             "buttons":[{"id":"net.nordeck.poll.submit","label":"Save","kind":"m.primary","disabled":true},
                        {"id":"net.nordeck.poll.cancel","label":"Cancel","kind":"m.secondary"},
                        {"id":"x","label":"Danger","kind":"m.danger"},{"id":"y","label":"Fourth","kind":"m.link"}],
             "data":{}}
        """.trimIndent()
        val dialog = parseDialog(widget(id = "poll"), definition)!!
        assertEquals("modal_poll", dialog.widget.id)
        assertEquals("Create new poll", dialog.title)
        assertEquals("https://poll.example.org/#/create-poll?widgetId=\$matrix_widget_id", dialog.widget.url)
        // At most three, as Element shows.
        assertEquals(listOf("net.nordeck.poll.submit", "net.nordeck.poll.cancel", "x"), dialog.buttons.map { it.id })
        assertEquals(DialogButtonKind.Primary, dialog.buttons[0].kind)
        assertFalse(dialog.buttons[0].enabled)
        assertTrue(dialog.buttons[1].enabled)
        assertEquals(DialogButtonKind.Danger, dialog.buttons[2].kind)
        assertNull(parseDialog(widget(), """{"url":"javascript:alert(1)"}"""))
        assertNull(parseDialog(widget(), "not json"))
    }
}
