package chat.estuary.desktop

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.window.FrameWindowScope
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import kotlinx.coroutines.delay

/**
 * The window's frame in the app's colours, following its theme: on Windows 11 the title bar
 * (caption and its text) takes the colour of the app's top bars, with the system's own
 * minimise/maximise/close buttons in their light or dark style; everywhere, what shows behind
 * the content while it resizes, so no light edge peeks out.
 */
@Composable
internal fun FrameWindowScope.WindowFrameColors() {
    val caption = MaterialTheme.colorScheme.surface
    val text = MaterialTheme.colorScheme.onSurface
    LaunchedEffect(caption, text) {
        window.background = java.awt.Color(caption.toArgb())
        if (!DesktopPaths.isWindows) return@LaunchedEffect
        // The native window has to exist first.
        while (!window.isDisplayable) delay(16)
        val _ = runCatching { WindowsTitleBar.paint(window.windowHandle, caption, text) }
    }
}

/** Windows' DWM window attributes for the title bar (Windows 11; Windows 10 takes only dark mode). */
private object WindowsTitleBar {
    private const val DWMWA_USE_IMMERSIVE_DARK_MODE = 20
    private const val DWMWA_CAPTION_COLOR = 35
    private const val DWMWA_TEXT_COLOR = 36

    @Suppress("FunctionName")
    private interface Dwm : StdCallLibrary {
        fun DwmSetWindowAttribute(hwnd: WinDef.HWND, attribute: Int, value: Pointer, size: Int): Int
    }

    private val dwm: Dwm by lazy { Native.load("dwmapi", Dwm::class.java) }

    fun paint(handle: Long, caption: Color, text: Color) {
        if (handle == 0L) return
        val hwnd = WinDef.HWND(Pointer(handle))
        fun set(attribute: Int, value: Int) {
            dwm.DwmSetWindowAttribute(hwnd, attribute, IntByReference(value).pointer, Int.SIZE_BYTES)
        }
        // Dark mode: light button glyphs (and a dark caption where custom colours aren't taken).
        set(DWMWA_USE_IMMERSIVE_DARK_MODE, if (caption.luminance() < 0.5f) 1 else 0)
        set(DWMWA_CAPTION_COLOR, caption.colorRef())
        set(DWMWA_TEXT_COLOR, text.colorRef())
    }

    /** A COLORREF: 0x00BBGGRR. */
    private fun Color.colorRef(): Int {
        val argb = toArgb()
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return (b shl 16) or (g shl 8) or r
    }
}
