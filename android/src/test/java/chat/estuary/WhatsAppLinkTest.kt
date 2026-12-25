package chat.estuary

import chat.estuary.links.WhatsAppLink
import chat.estuary.links.isWhatsAppHost
import chat.estuary.links.parseWhatsAppLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WhatsAppLinkTest {

    @Test
    fun readsChatLinks() {
        assertEquals(WhatsAppLink.Person("4915112345678"), parseWhatsAppLink("https://wa.me/4915112345678"))
        assertEquals(WhatsAppLink.Person("4915112345678"), parseWhatsAppLink("http://www.wa.me/+49-151-1234-5678/"))
        assertEquals(
            WhatsAppLink.Person("4915112345678", "Hi there & welcome"),
            parseWhatsAppLink("https://wa.me/4915112345678?text=Hi%20there%20%26%20welcome"),
        )
        assertEquals(WhatsAppLink.Person("15551234567", "a b"), parseWhatsAppLink("https://wa.me/15551234567?text=a+b"))
        assertEquals(
            WhatsAppLink.Person("15551234567", "hello"),
            parseWhatsAppLink("https://api.whatsapp.com/send/?phone=15551234567&text=hello&type=phone_number&app_absent=0"),
        )
        assertEquals(WhatsAppLink.Person("15551234567"), parseWhatsAppLink("https://api.whatsapp.com/send?phone=%2B15551234567"))
        assertEquals(WhatsAppLink.Person("15551234567"), parseWhatsAppLink("https://web.whatsapp.com/send?phone=15551234567"))
        assertEquals(WhatsAppLink.Person("15551234567", "yo"), parseWhatsAppLink("whatsapp://send?phone=15551234567&text=yo"))
        assertEquals(WhatsAppLink.Person("15551234567"), parseWhatsAppLink("https://wa.me/send?phone=15551234567"))
        // A business's catalog and products open its chat.
        assertEquals(WhatsAppLink.Person("15551234567"), parseWhatsAppLink("https://wa.me/c/15551234567"))
        assertEquals(WhatsAppLink.Person("15551234567"), parseWhatsAppLink("https://wa.me/p/7038394929/15551234567"))
    }

    @Test
    fun readsShareCodedAndInviteLinks() {
        assertEquals(WhatsAppLink.Share("look at this"), parseWhatsAppLink("https://wa.me/?text=look%20at%20this"))
        assertEquals(WhatsAppLink.Share("x"), parseWhatsAppLink("whatsapp://send?text=x"))
        assertEquals(WhatsAppLink.Coded("https://wa.me/qr/ABC123XYZ"), parseWhatsAppLink("https://wa.me/qr/ABC123XYZ"))
        assertEquals(WhatsAppLink.Coded("https://wa.me/message/K2Q3"), parseWhatsAppLink("https://wa.me/message/K2Q3?src=qr"))
        assertEquals(
            WhatsAppLink.Coded("https://api.whatsapp.com/message/K2Q3"),
            parseWhatsAppLink("https://api.whatsapp.com/message/K2Q3?autoload=1&app_absent=0"),
        )
        assertEquals(
            WhatsAppLink.Invite("https://chat.whatsapp.com/AbCdEfGhIjKlMn0123"),
            parseWhatsAppLink("https://chat.whatsapp.com/AbCdEfGhIjKlMn0123?mode=r_c"),
        )
        assertEquals(
            WhatsAppLink.Invite("https://chat.whatsapp.com/AbCdEfGhIjKlMn0123"),
            parseWhatsAppLink("https://chat.whatsapp.com/invite/AbCdEfGhIjKlMn0123"),
        )
        assertEquals(
            WhatsAppLink.Invite("https://chat.whatsapp.com/AbCdEfGhIjKlMn0123"),
            parseWhatsAppLink("whatsapp://chat?code=AbCdEfGhIjKlMn0123"),
        )
    }

    @Test
    fun readsStickerPackLinks() {
        assertEquals(
            WhatsAppLink.StickerPack("https://wa.me/stickerpack/IntrovertLife"),
            parseWhatsAppLink("https://wa.me/stickerpack/IntrovertLife"),
        )
        assertEquals(
            WhatsAppLink.StickerPack("https://wa.me/stickerpack/Biscuit"),
            parseWhatsAppLink("https://api.whatsapp.com/stickerpack/Biscuit/"),
        )
        assertNull(parseWhatsAppLink("https://wa.me/stickerpack/"))
        assertNull(parseWhatsAppLink("https://wa.me/stickerpack/a%20b"))
    }

    @Test
    fun readsChannelLinks() {
        assertEquals(
            WhatsAppLink.Channel("https://whatsapp.com/channel/0029VaABCDEF"),
            parseWhatsAppLink("https://www.whatsapp.com/channel/0029VaABCDEF?utm_source=x"),
        )
        assertNull(parseWhatsAppLink("https://whatsapp.com/channel/"))
        assertNull(parseWhatsAppLink("https://whatsapp.com/channel/short"))
    }

    @Test
    fun readsCallLinks() {
        val voice = WhatsAppLink.CallLink("https://call.whatsapp.com/voice/abcdef", video = false)
        assertEquals(voice, parseWhatsAppLink("https://call.whatsapp.com/voice/abcdef"))
        assertEquals(voice, parseWhatsAppLink("https://web.whatsapp.com/call/voice/abcdef"))
        assertEquals(
            WhatsAppLink.CallLink("https://call.whatsapp.com/video/abc_-1", video = true),
            parseWhatsAppLink("https://call.whatsapp.com/video/abc_-1"),
        )
    }

    @Test
    fun leavesOtherLinks() {
        assertNull(parseWhatsAppLink("https://wa.me/"))
        assertNull(parseWhatsAppLink("https://wa.me/0123456789"))
        assertNull(parseWhatsAppLink("https://wa.me/someusername"))
        assertNull(parseWhatsAppLink("https://call.whatsapp.com/"))
        assertNull(parseWhatsAppLink("https://call.whatsapp.com/chat/abcdef"))
        assertNull(parseWhatsAppLink("https://web.whatsapp.com/"))
        assertNull(parseWhatsAppLink("https://www.whatsapp.com/download"))
        assertNull(parseWhatsAppLink("https://example.com/wa.me/15551234567"))
        assertNull(parseWhatsAppLink("https://wa.me.example.com/15551234567"))
        assertTrue(isWhatsAppHost("https://whatsapp.com/channel/0029VaABCDEF"))
        assertTrue(isWhatsAppHost("https://wa.me/"))
        assertFalse(isWhatsAppHost("https://wa.me.example.com/1"))
        assertFalse(isWhatsAppHost("https://example.com/"))
    }
}
