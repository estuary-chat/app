package chat.estuary.reports

import java.net.URLDecoder
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProblemReportTest {
    private val report = ProblemReport(" It & that #1 ", "First line\nsecond 🙂", "Estuary 0.10.0 on Android 17", crash = null)

    private fun part(url: String, name: String) =
        URLDecoder.decode(url.substringAfter('?').split('&').single { it.startsWith("$name=") }.substringAfter('='), "UTF-8")

    @Test
    fun anIssueIsFilledIn() {
        val url = report.issueUrl()
        assertTrue(url.startsWith("https://github.com/estuary-chat/app/issues/new?"))
        assertEquals("It & that #1", part(url, "title"))
        assertEquals("First line\nsecond 🙂\n\nEstuary 0.10.0 on Android 17", part(url, "body"))
    }

    @Test
    fun aLongTraceIsCutToWhatAddressesCanHold() {
        val url = report.copy(crash = "    at some.Class.call(File.kt:1) 🙂\n".repeat(1_000)).issueUrl()
        assertTrue(url.length <= 7_000)
        assertTrue(part(url, "body").startsWith("First line"))
        // No half characters.
        assertFalse('\uFFFD' in part(url, "body"))
        assertFalse('?' in part(url, "body"))
    }

    @Test
    fun anEmailAndAMessageHaveTheSame() {
        val email = report.emailUrl()
        assertTrue(email.startsWith("mailto:contact@sanyamseac.rf.gd?"))
        // Mail apps show a plus sign as one: spaces are %20.
        assertFalse('+' in email)
        assertEquals("It & that #1", part(email, "subject"))
        assertEquals("It & that #1\n\nFirst line\nsecond 🙂\n\nEstuary 0.10.0 on Android 17", report.message())
    }

    @Test
    fun aCrashIsOfferedOnceWithoutItsMessages() {
        val file = Files.createTempDirectory("estuary-crash").resolve("in/last.txt").toFile()
        val crashes = Crashes(file)
        assertNull(crashes.pending.value)
        crashes.note(IllegalStateException("a chat's text", NullPointerException("a name")))
        // Only at the next start.
        assertNull(crashes.pending.value)
        val next = Crashes(file)
        val text = next.pending.value.orEmpty()
        assertTrue("java.lang.IllegalStateException" in text)
        assertTrue("Caused by: java.lang.NullPointerException" in text)
        assertFalse("a chat's text" in text || "a name" in text)
        next.answered()
        assertNull(next.pending.value)
        assertNull(Crashes(file).pending.value)
    }
}
