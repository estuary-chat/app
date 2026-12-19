package chat.estuary.ui.timeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardCommandsTest {
    @Test
    fun walkingMessages() {
        // ↑ with none highlighted: the newest.
        assertEquals(4, targetStep(count = 5, at = -1, step = -1))
        // ↓ with none highlighted, or no messages at all: nothing.
        assertNull(targetStep(count = 5, at = -1, step = 1))
        assertNull(targetStep(count = 0, at = -1, step = -1))
        // Up and down from one.
        assertEquals(2, targetStep(count = 5, at = 3, step = -1))
        assertEquals(4, targetStep(count = 5, at = 3, step = 1))
        // ↓ from the newest: past it (none highlighted).
        assertEquals(5, targetStep(count = 5, at = 4, step = 1))
        // ↑ from the oldest loaded: stays (older ones load).
        assertEquals(0, targetStep(count = 5, at = 0, step = -1))
    }

    @Test
    fun messageCommands() {
        assertEquals(Slash.Message(MessageCommand.Edit, "", null, 5), parseSlash("/edit", whatsApp = false, mentions = emptyList()))
        assertEquals(Slash.Message(MessageCommand.Edit, "fixed it", null, 6), parseSlash("/edit fixed it", whatsApp = false, mentions = emptyList()))
        assertEquals(Slash.Message(MessageCommand.Pin, "", true, 4), parseSlash("/pin", whatsApp = true, mentions = emptyList()))
        assertEquals(Slash.Message(MessageCommand.Pin, "", false, 6), parseSlash("/unpin", whatsApp = true, mentions = emptyList()))
        assertEquals(Slash.Message(MessageCommand.Delete, "", null, 7), parseSlash("/delete", whatsApp = false, mentions = emptyList()))
        // /react: with an emoji it reacts; without, the picker.
        assertEquals(Slash.Run(SlashAction.React("👍")), parseSlash("/react 👍", whatsApp = false, mentions = emptyList()))
        assertEquals(Slash.Message(MessageCommand.React, "", null, 6), parseSlash("/react", whatsApp = false, mentions = emptyList()))
        // Matrix only: sent as typed on WhatsApp.
        assertEquals(Slash.None, parseSlash("/link", whatsApp = true, mentions = emptyList()))
        assertTrue(parseSlash("/link", whatsApp = false, mentions = emptyList()) is Slash.Message)
    }

    @Test
    fun chatCommands() {
        assertEquals(Slash.Run(SlashAction.Attach), parseSlash("/attach", whatsApp = false, mentions = emptyList()))
        assertEquals(Slash.Run(SlashAction.Mute(true)), parseSlash("/mute", whatsApp = true, mentions = emptyList()))
        assertEquals(Slash.Run(SlashAction.Mute(false)), parseSlash("/unmute", whatsApp = true, mentions = emptyList()))
        assertEquals(Slash.Run(SlashAction.MarkUnread), parseSlash("/unread", whatsApp = false, mentions = emptyList()))
        assertEquals(Slash.Run(SlashAction.Call(video = true)), parseSlash("/video", whatsApp = false, mentions = emptyList()))
        assertEquals(Slash.Run(SlashAction.SearchChat), parseSlash("/search", whatsApp = false, mentions = emptyList()))
        assertEquals(Slash.Usage(CommandSpec.Attach), parseSlash("/attach now", whatsApp = false, mentions = emptyList()))
    }

    @Test
    fun suggestions() {
        // With no message chosen, its commands stay out (but /info, then the chat's).
        val none = matchingCommands("", whatsApp = false, onMessage = false)
        assertFalse(none.any { it.message != null && it != CommandSpec.Info })
        assertTrue(CommandSpec.Info in none)
        // With one, they come first.
        val chosen = matchingCommands("", whatsApp = false, onMessage = true)
        val firstOther = chosen.indexOfFirst { it.message == null }
        assertTrue(chosen.take(firstOther).all { it.message != null })
        assertTrue(chosen.drop(firstOther).none { it.message != null })
        // "/pi" with a message chosen: /pin.
        assertEquals(CommandSpec.Pin, matchingCommands("pi", whatsApp = false, onMessage = true).first())
    }
}
