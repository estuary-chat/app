package chat.estuary.diagnostics

import android.app.Application
import android.content.pm.ApplicationInfo
import android.os.Debug
import android.util.Log
import chat.estuary.reports.Crashes
import java.io.File

/**
 * Out of Java memory, the app can't even report it: Android's crash log (and Google Play's crash
 * report) needs a little memory to write the stack trace, and without it the process just dies.
 * So a little is kept aside and given back first thing when the app crashes.
 *
 * Debug builds also write a heap dump then (`cache/oom.hprof`, replacing the last one), to see
 * what filled the heap with `adb shell run-as`. Release builds don't: the dump holds whatever was
 * in memory, messages included, and nobody could get it off the phone anyway.
 */
object MemoryReport {
    @Volatile
    private var reserve: ByteArray? = null

    fun install(app: Application, crashes: Crashes) {
        reserve = ByteArray(RESERVE_BYTES)
        val debuggable = app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        val dump = File(app.cacheDir, "oom.hprof").path
        val next = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            // Room to report in, before anything else allocates.
            reserve = null
            try {
                if (debuggable && isOutOfMemory(error)) {
                    File(dump).delete()
                    Debug.dumpHprofData(dump)
                    Log.e(TAG, "out of memory: heap dump written to $dump")
                }
            } catch (_: Throwable) {
                // The crash itself still gets reported below.
            }
            // For the report offered at the next start.
            crashes.note(error)
            next?.uncaughtException(thread, error)
        }
    }

    private fun isOutOfMemory(error: Throwable): Boolean {
        var e: Throwable? = error
        var depth = 0
        while (e != null && depth++ < 10) {
            if (e is OutOfMemoryError) return true
            e = e.cause
        }
        return false
    }

    private const val RESERVE_BYTES = 4 * 1024 * 1024
    private const val TAG = "MemoryReport"
}
