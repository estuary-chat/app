package chat.estuary.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Test

class LastExitsTest {
    @Test
    fun onlyTheMainThreadsCallsAreKept() {
        val trace = """
            ----- pid 1 at 2026-12-26 -----
            Cmd line: chat.estuary

            "Signal Catcher" daemon prio=10 tid=6 Runnable
              at not.This.one(File.java:1)

            "main" prio=5 tid=1 Blocked
              | group="main" sCount=1
              native: #00 pc 0001 /lib/libc.so (syscall+28)
              at chat.estuary.Some.call(Some.kt:12)
              - waiting to lock <0x01> (a java.lang.Object) held by thread 9

            "other" prio=5 tid=2 Waiting
              at not.This.either(File.java:2)
        """.trimIndent()
        assertEquals(
            listOf(
                "    native: #00 pc 0001 /lib/libc.so (syscall+28)",
                "    at chat.estuary.Some.call(Some.kt:12)",
                "    - waiting to lock <0x01> (a java.lang.Object) held by thread 9",
            ).joinToString("\n"),
            mainThread(trace.lineSequence()),
        )
    }
}
