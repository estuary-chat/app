package chat.estuary.updates

import chat.estuary.prefs.PropertiesFileStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Files

class UpdateChecksTest {
    private val store = PropertiesFileStore(Files.createTempDirectory("estuary-updates").resolve("s.properties").toFile())
    private var newest: String? = "0.11.0"

    private fun checks(current: String = "0.10.0") = UpdateChecks(store, current, now = { 1_000L }) { newest }

    @Test
    fun theChoiceIsAskedOnceAndKept() {
        val checks = checks()
        assertNull(checks.choice.value)
        checks.choose(false)
        assertEquals(false, checks().choice.value)
        checks.choose(true)
        assertEquals(true, checks().choice.value)
    }

    @Test
    fun tellsOfANewerVersionUntilDismissed() = runBlocking {
        val checks = checks()
        checks.choose(true)
        assertEquals("0.11.0", checks.checkNow())
        assertEquals("0.11.0", checks.newer.value)
        assertEquals("0.11.0", checks().newer.value)
        checks.dismiss("0.11.0")
        assertNull(checks.newer.value)
        newest = "0.12.0"
        checks.checkNow()
        assertEquals("0.12.0", checks.newer.value)
    }

    @Test
    fun nothingIsToldWithoutTheChoiceNorAfterUpdating() = runBlocking {
        val checks = checks()
        checks.checkNow()
        assertNull(checks.newer.value)
        checks.choose(true)
        assertEquals("0.11.0", checks.newer.value)
        assertNull(checks(current = "0.11.0").newer.value)
    }
}
