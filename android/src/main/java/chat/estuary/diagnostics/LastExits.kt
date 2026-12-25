package chat.estuary.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import chat.estuary.prefs.KeyValueStore
import chat.estuary.reports.Crashes

/**
 * How the app ended before, where it couldn't note that itself (its own failures it can:
 * [MemoryReport]): a failure in native code, and Android closing it because it didn't answer. For
 * the report the user is offered ([Crashes]).
 */
object LastExits {
    /** Looks once per start, off the main thread. */
    fun look(context: Context, crashes: Crashes, store: KeyValueStore) {
        val exits = runCatching {
            context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, LOOK_BACK)
        }.getOrNull().orEmpty()
        val seen = store.getString(SEEN)?.toLongOrNull()
        val newest = exits.maxOfOrNull { it.timestamp } ?: 0
        if (seen == null || newest > seen) store.edit { putString(SEEN, newest.toString()) }
        // The first look: what's there is from before Estuary offered reports.
        if (seen == null) return
        val text = exits.filter { it.timestamp > seen }.sortedByDescending { it.timestamp }.firstNotNullOfOrNull(::describe)
        if (text != null) crashes.found(text)
    }

    private fun describe(exit: ApplicationExitInfo): String? = when (exit.reason) {
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native code failed (signal ${exit.status})"
        // Out of sight (as a service, say), nobody noticed.
        ApplicationExitInfo.REASON_ANR -> if (exit.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) {
            val trace = runCatching { exit.traceInputStream?.bufferedReader()?.useLines { mainThread(it) } }.getOrNull().orEmpty()
            "The app didn't answer\n$trace".trimEnd()
        } else {
            null
        }
        else -> null
    }

    private const val SEEN = "last_exit"
    private const val LOOK_BACK = 10
}

/** The calls the main thread was in, from Android's trace of every thread. */
internal fun mainThread(lines: Sequence<String>): String = lines
    .dropWhile { !it.startsWith("\"main\"") }
    .drop(1)
    .takeWhile { it.isNotBlank() }
    .map { it.trim() }
    .filter { it.startsWith("at ") || it.startsWith("native: ") || it.startsWith("- ") }
    .take(MAX_CALLS)
    .joinToString("\n") { "    $it" }

private const val MAX_CALLS = 80
