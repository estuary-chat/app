package chat.estuary.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class IdleWaitTest {
    private val idle = IdleWait()

    @Test
    fun holdsOnFiveSecondsAfterTheEndAndTwoMinutesPaused() {
        assertNull(IdleWait.limitMs(paused = false, ended = false))
        assertEquals(5_000L, IdleWait.limitMs(paused = false, ended = true))
        assertEquals(120_000L, IdleWait.limitMs(paused = true, ended = false))
        assertEquals(5_000L, IdleWait.limitMs(paused = true, ended = true))
    }

    @Test(timeout = 10_000)
    fun doesNotWaitWithSomethingToDo() {
        var letGo = false
        assertTrue(idle.await({ null }, { letGo = true }))
        assertFalse(letGo)
    }

    @Test(timeout = 10_000)
    fun letsGoOnceAfterTheLimit() {
        var letGo = 0
        val start = System.nanoTime()
        assertFalse(idle.await({ 200L }, { letGo++ }))
        val waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        assertEquals(1, letGo)
        assertTrue("waited $waited ms", waited >= 200)
    }

    @Test(timeout = 10_000)
    fun aChangeWakesItAtOnce() {
        val asked = CountDownLatch(1)
        var letGo = false
        var changed = false
        var goesOn = false
        val waiting = thread {
            // Counted down with the lock held: the change below comes once it waits.
            goesOn = idle.await({ asked.countDown(); 60_000L }, { letGo = true })
        }
        asked.await()
        idle.change { changed = true }
        waiting.join()
        assertTrue(goesOn)
        assertTrue(changed)
        assertFalse(letGo)
    }

    @Test(timeout = 10_000)
    fun readingDoesNotWakeIt() {
        val asked = CountDownLatch(1)
        var goesOn = true
        val waiting = thread { goesOn = idle.await({ asked.countDown(); 300L }, {}) }
        asked.await()
        assertEquals(1, idle.locked { 1 })
        waiting.join()
        assertFalse(goesOn)
    }
}
