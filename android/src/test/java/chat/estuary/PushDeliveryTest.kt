package chat.estuary

import chat.estuary.push.RecentIds
import chat.estuary.push.deliveryWaitMs
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PushDeliveryTest {

    private suspend fun RecentIds.has(id: String) = withTimeoutOrNull(50) { await(id) } != null

    @Test
    fun aMessageThatCameBeforeItsPushNeedsNoWait() = runBlocking {
        val ids = RecentIds(limit = 100)
        ids.add("\$a")
        ids.add("\$b")
        assertTrue(ids.has("\$a"))
        assertTrue(ids.has("\$b"))
        assertFalse(ids.has("\$c"))
    }

    @Test
    fun aPushWaitsForItsMessage() = runBlocking {
        val ids = RecentIds(limit = 100)
        val push = launch(start = CoroutineStart.UNDISPATCHED) { ids.await("\$a") }
        ids.add("\$b")
        assertNull(withTimeoutOrNull(50) { push.join() })
        ids.add("\$a")
        assertNotNull(withTimeoutOrNull(5_000) { push.join() })
    }

    @Test
    fun onlyTheLatestAreKept() = runBlocking {
        val ids = RecentIds(limit = 3)
        for (id in listOf("1", "2", "3")) ids.add(id)
        // Again: counts as the latest, and only once.
        ids.add("1")
        ids.add("4")
        assertFalse(ids.has("2"))
        for (id in listOf("3", "1", "4")) assertTrue(id, ids.has(id))
    }

    @Test
    fun waitsLongOnlyForAMessageOrTheCore() {
        assertEquals(15_000L, deliveryWaitMs("\$a", coreRunning = true))
        assertEquals(15_000L, deliveryWaitMs("\$a", coreRunning = false))
        assertEquals(15_000L, deliveryWaitMs(null, coreRunning = false))
        assertEquals(2_000L, deliveryWaitMs(null, coreRunning = true))
    }
}
