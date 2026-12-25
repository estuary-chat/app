package chat.estuary.platform

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import chat.estuary.ui.theme.accentColorScheme
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

// The desktop's own colour is its accent colour (Windows', GNOME's, KDE's); windows draw their own
// title bars.

@Composable
actual fun systemColorScheme(dark: Boolean): ColorScheme? {
    val accent = SystemAccent.color ?: return null
    return remember(accent, dark) { accentColorScheme(accent, dark) }
}

actual val hasSystemColors: Boolean get() = SystemAccent.color != null

actual val systemColorsFromAccent: Boolean = true

@Composable
actual fun SystemBarsAppearance(dark: Boolean) = Unit

/**
 * The desktop's accent colour, read once (at the first theme): Windows' (its DWM accent), or on
 * Linux the settings portal's (GNOME 47 and later, KDE Plasma 6), else GNOME's own setting, else
 * KDE's. `null` where there's none.
 */
object SystemAccent {
    /** Windows' value ([windowsColor]), which the desktop app reads from the registry; set before the first theme. */
    @Volatile
    var native: (() -> Int?)? = null

    internal val color: Color? by lazy {
        runCatching {
            if (System.getProperty("os.name").orEmpty().startsWith("Windows")) {
                native?.invoke()?.let { windowsColor(it) }
            } else {
                portal() ?: gnome() ?: kde()
            }
        }.getOrNull()
    }

    /**
     * Starts reading it on another thread: on Linux programs say it, which can take a while. The
     * first theme waits for what's left.
     */
    fun prepare() {
        thread(name = "system-accent", isDaemon = true) { val _ = color }
    }

    /** From HKCU\Software\Microsoft\Windows\DWM › AccentColor, a DWORD 0xAABBGGRR. */
    internal fun windowsColor(value: Int): Color =
        Color(red = value and 0xFF, green = value shr 8 and 0xFF, blue = value shr 16 and 0xFF)

    /**
     * The XDG settings portal's `org.freedesktop.appearance` › `accent-color`: `(r, g, b)`, each
     * 0 to 1, or out of that range when the user has none.
     */
    private fun portal(): Color? {
        val out = run(
            "gdbus", "call", "--session", "--timeout", "1",
            "--dest", "org.freedesktop.portal.Desktop", "--object-path", "/org/freedesktop/portal/desktop",
            "--method", "org.freedesktop.portal.Settings.ReadOne", "org.freedesktop.appearance", "accent-color",
        ) ?: return null
        val rgb = Regex("""\(\s*([-0-9.e]+),\s*([-0-9.e]+),\s*([-0-9.e]+)\s*\)""").find(out)?.groupValues?.drop(1)
            ?.map { it.toDoubleOrNull() ?: return null } ?: return null
        if (rgb.any { it !in 0.0..1.0 }) return null
        return Color(rgb[0].toFloat(), rgb[1].toFloat(), rgb[2].toFloat())
    }

    /** GNOME 47 and later name their accent; these are its colours (libadwaita's). */
    private val gnomeAccents = mapOf(
        "blue" to 0xFF3584E4, "teal" to 0xFF2190A4, "green" to 0xFF3A944A, "yellow" to 0xFFC88800,
        "orange" to 0xFFED5B00, "red" to 0xFFE62D42, "pink" to 0xFFD56199, "purple" to 0xFF9141AC,
        "slate" to 0xFF6F8396,
    )

    private fun gnome(): Color? {
        val out = run("gsettings", "get", "org.gnome.desktop.interface", "accent-color") ?: return null
        return gnomeAccents[out.trim().trim('\'')]?.let { Color(it) }
    }

    /** KDE Plasma: `kdeglobals` › [General] › `AccentColor=r,g,b` (0 to 255). */
    private fun kde(): Color? {
        val config = System.getenv("XDG_CONFIG_HOME")?.let(::File) ?: File(System.getProperty("user.home"), ".config")
        val file = File(config, "kdeglobals").takeIf { it.isFile } ?: return null
        var section = ""
        for (line in file.readLines()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("[")) section = trimmed
            if (section == "[General]" && trimmed.startsWith("AccentColor=")) {
                val rgb = trimmed.substringAfter('=').split(',').map { it.trim().toIntOrNull() ?: return null }
                if (rgb.size < 3 || rgb.any { it !in 0..255 }) return null
                return Color(rgb[0], rgb[1], rgb[2])
            }
        }
        return null
    }

    /** What [command] prints (a line or two), if it runs and succeeds within two seconds. */
    private fun run(vararg command: String): String? = runCatching {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        if (!process.waitFor(2, TimeUnit.SECONDS)) {
            process.destroy()
            return null
        }
        if (process.exitValue() != 0) return null
        process.inputStream.bufferedReader().readText()
    }.getOrNull()
}
