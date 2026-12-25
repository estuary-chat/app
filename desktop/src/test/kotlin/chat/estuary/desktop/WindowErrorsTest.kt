package chat.estuary.desktop

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class WindowErrorsTest {
    @Test
    fun whatFailedIsKeptWithoutItsMessages() {
        val dir = Files.createTempDirectory("estuary-window-errors").toFile()
        try {
            val log = dir.resolve("logs/window-errors.log")
            WindowErrors(log) { true }.record(IllegalStateException("a chat's text", NullPointerException("a name")))
            val text = log.readText()
            assertTrue("java.lang.IllegalStateException" in text)
            assertTrue("Caused by: java.lang.NullPointerException" in text)
            assertTrue("whatFailedIsKeptWithoutItsMessages" in text)
            assertFalse("a chat's text" in text)
            assertFalse("a name" in text)
        } finally {
            dir.deleteRecursively()
        }
    }
}
