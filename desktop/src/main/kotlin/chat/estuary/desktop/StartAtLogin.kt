package chat.estuary.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import com.sun.jna.ptr.IntByReference
import java.io.File

/**
 * Estuary starting when the user signs in to the computer, in the tray ([BACKGROUND]): a value
 * under Windows' per-user Run key, or an XDG autostart entry on Linux. Only for the installed app,
 * whose launcher it names (not runs from Gradle, which are Java itself).
 *
 * From the MSIX ([byWindows]) the package's startup task does it instead (a packaged app's Run
 * key is its own copy, which Windows doesn't read): Windows keeps its switch, in Settings › Apps ›
 * Startup, and only Windows' own API (WinRT) could flip it, so the app shows it and opens there.
 */
internal object StartAtLogin {
    /** Started this way: in the tray, no window. */
    const val BACKGROUND = "--background"

    private const val RUN_KEY = "Software\\Microsoft\\Windows\\CurrentVersion\\Run"
    private const val NAME = "Estuary"

    /** The MSIX's startup task (MsixTask.STARTUP_LAUNCHER in buildSrc). */
    private const val STARTUP_TASK = "EstuaryAtLogin"

    val available: Boolean get() = byWindows || (DesktopPaths.launcher != null && (DesktopPaths.isWindows || DesktopPaths.isLinux))

    /** Running from the MSIX: Windows holds the switch. */
    val byWindows: Boolean get() = WindowsPackage.family != null

    /** Where Windows keeps the startup task's state: State 2 is on, 4 on by policy. */
    private fun startupTaskKey(family: String) =
        "Software\\Classes\\Local Settings\\Software\\Microsoft\\Windows\\CurrentVersion\\AppModel\\SystemAppData\\$family\\$STARTUP_TASK"

    private fun autostartFile(): File {
        val config = System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() }
            ?: File(System.getProperty("user.home"), ".config").path
        return File(config, "autostart/estuary.desktop")
    }

    fun isOn(): Boolean = runCatching {
        val family = WindowsPackage.family
        when {
            family != null -> {
                val key = startupTaskKey(family)
                Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, key, "State") &&
                    Advapi32Util.registryGetIntValue(WinReg.HKEY_CURRENT_USER, key, "State") in setOf(2, 4)
            }
            DesktopPaths.isWindows -> Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, RUN_KEY, NAME)
            DesktopPaths.isLinux -> autostartFile().isFile
            else -> false
        }
    }.getOrDefault(false)

    /** Turns it on or off; `false` if that failed, or if Windows' settings opened instead ([byWindows]). */
    fun set(on: Boolean): Boolean = runCatching {
        if (byWindows) {
            ProcessBuilder("cmd", "/c", "start", "", "ms-settings:startupapps").start()
            return false
        }
        val launcher = DesktopPaths.launcher ?: return false
        when {
            DesktopPaths.isWindows ->
                if (on) {
                    Advapi32Util.registrySetStringValue(WinReg.HKEY_CURRENT_USER, RUN_KEY, NAME, "\"$launcher\" $BACKGROUND")
                } else if (Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, RUN_KEY, NAME)) {
                    Advapi32Util.registryDeleteValue(WinReg.HKEY_CURRENT_USER, RUN_KEY, NAME)
                }
            DesktopPaths.isLinux -> {
                val file = autostartFile()
                if (on) {
                    file.parentFile.mkdirs()
                    file.writeText(
                        listOfNotNull(
                            "[Desktop Entry]",
                            "Type=Application",
                            "Name=Estuary",
                            "Exec=\"$launcher\" $BACKGROUND",
                            // Installed from the DEB or the RPM (an AppImage is one file).
                            File(launcher).resolveSibling("../lib/Estuary.png").normalize()
                                .takeIf { it.isFile }?.let { "Icon=${it.path}" },
                            "X-GNOME-Autostart-enabled=true",
                        ).joinToString("\n", postfix = "\n"),
                    )
                } else {
                    file.delete()
                }
            }
        }
        true
    }.getOrDefault(false)

    /**
     * Points an entry whose launcher is gone at this one: the entry keeps the path it was made
     * with, and 0.7.2's installer moved the app (to %LOCALAPPDATA%\Estuary App), as a newer
     * AppImage is often a new file. An entry naming a launcher that's still there (another copy
     * of Estuary) is left alone. Not for the MSIX, whose startup task names no path.
     */
    fun refresh() {
        if (byWindows || !isOn() || DesktopPaths.launcher == null) return
        val command = runCatching {
            when {
                DesktopPaths.isWindows -> Advapi32Util.registryGetStringValue(WinReg.HKEY_CURRENT_USER, RUN_KEY, NAME)
                DesktopPaths.isLinux -> autostartFile().readLines().firstOrNull { it.startsWith("Exec=") }?.removePrefix("Exec=")
                else -> null
            }
        }.getOrNull() ?: return
        // "<launcher>" --background
        val launcher = command.substringAfter('"', "").substringBefore('"')
        if (launcher.isEmpty() || !File(launcher).exists()) set(true)
    }
}

/** The MSIX package Estuary runs from, if it does (Windows). */
internal object WindowsPackage {
    private interface AppModel : Library {
        fun GetCurrentPackageFamilyName(length: IntByReference, name: CharArray?): Int
    }

    private const val ERROR_INSUFFICIENT_BUFFER = 122

    /**
     * Running in another app's package: started by an MSIX app (Claude Desktop from the Microsoft
     * Store), whose container would keep what's written to AppData in its own folder. Estuary's
     * own MSIX runs from WindowsApps.
     */
    val foreign: Boolean by lazy {
        family != null && DesktopPaths.launcher?.contains("\\WindowsApps\\", ignoreCase = true) != true
    }

    /** The package's family name (its name and its publisher's hash), or `null` outside one. */
    val family: String? by lazy {
        if (!DesktopPaths.isWindows) return@lazy null
        runCatching {
            val kernel = Native.load("kernel32", AppModel::class.java)
            val length = IntByReference(0)
            // Outside a package the answer is APPMODEL_ERROR_NO_PACKAGE.
            if (kernel.GetCurrentPackageFamilyName(length, null) != ERROR_INSUFFICIENT_BUFFER) return@runCatching null
            val name = CharArray(length.value)
            if (kernel.GetCurrentPackageFamilyName(length, name) != 0) null else String(name, 0, length.value - 1)
        }.getOrNull()
    }
}
