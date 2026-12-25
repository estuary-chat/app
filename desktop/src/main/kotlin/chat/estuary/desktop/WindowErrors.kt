package chat.estuary.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.DefaultWindowExceptionHandlerFactory
import androidx.compose.ui.window.WindowExceptionHandler
import androidx.compose.ui.window.WindowExceptionHandlerFactory
import chat.estuary.reports.Crashes
import chat.estuary.reports.crashText
import java.awt.Window
import java.io.File
import java.time.Instant
import javax.swing.SwingUtilities

/**
 * What happens when a window fails while it's laid out, drawn or used. Compose's own answer is a
 * box with the exception's message ("Unknown error" when it has none), then closing the window,
 * and nothing says what went wrong. Here each failure is written to [log] and noted for a report at
 * the next start ([crashes]), and the main window
 * opens anew ([generation]) where it was; if that fails right away too, Compose's box shows.
 */
@OptIn(ExperimentalComposeUiApi::class)
internal class WindowErrors(
    private val log: File,
    private val crashes: Crashes? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val isMainWindow: (Window) -> Boolean,
) : WindowExceptionHandlerFactory {
    /** Goes up to open the main window anew: the window is keyed by it. */
    var generation by mutableIntStateOf(0)
        private set

    private var reopenedAt = 0L
    private var failed: Window? = null

    override fun exceptionHandler(window: Window) = WindowExceptionHandler { error ->
        // A broken window often fails several times before it's gone.
        if (failed === window) return@WindowExceptionHandler
        failed = window
        record(error)
        if (isMainWindow(window) && now() - reopenedAt > AGAIN_MS) {
            reopenedAt = now()
            // Once whatever failed is over.
            SwingUtilities.invokeLater { generation++ }
        } else {
            DefaultWindowExceptionHandlerFactory.exceptionHandler(window).onException(error)
            // It may be shown again (from the tray), and fail again.
            SwingUtilities.invokeLater { failed = null }
        }
    }

    /** Notes [error] without its messages, which could quote what was on screen. */
    fun record(error: Throwable) {
        val text = crashText(error)
        crashes?.note(text)
        val _ = runCatching {
            log.parentFile?.mkdirs()
            if (log.length() > MAX_LOG_BYTES) log.delete()
            log.appendText("${Instant.ofEpochMilli(now())}\n$text")
        }
    }

    companion object {
        /** Failing again this soon, opening the window anew doesn't help. */
        const val AGAIN_MS = 10_000L
        private const val MAX_LOG_BYTES = 256L * 1024
    }
}
