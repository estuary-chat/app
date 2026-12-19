package chat.estuary.build

import org.gradle.api.GradleException
import org.gradle.api.logging.Logger
import org.gradle.process.ExecOperations
import java.io.File

/**
 * Fixes up jpackage's DEB. Its maintainer scripts add and remove the app-menu entry with
 * `xdg-desktop-menu` under `set -e`, and that fails ("No writable system menu directory found")
 * on systems without the menu folders desktop environments bring (`/etc/xdg/menus`,
 * `/usr/share/desktop-directories`: WSL, minimal installs, Sway or i3). The install then stops
 * half-configured, and removing or updating the package fails too. Estuary works without the
 * menu entry, so those commands may fail: the package is unpacked, the lines get `|| true`, and
 * it's packed again (xz, which every dpkg reads; owned by root, as jpackage's is).
 *
 * jpackage's scripts aren't copied into this repository (they're the JDK's, GPL); the change is
 * made to what it writes. Needs `dpkg-deb`, which a machine that builds DEBs has.
 */
object DebPackage {
    fun allowMenuFailures(exec: ExecOperations, logger: Logger, deb: File) {
        val work = File(deb.parentFile, ".${deb.nameWithoutExtension}.unpacked")
        work.deleteRecursively()
        try {
            exec.exec { commandLine("dpkg-deb", "--raw-extract", deb.absolutePath, work.absolutePath) }
            var changed = 0
            for (name in listOf("postinst", "prerm")) {
                val script = File(work, "DEBIAN/$name")
                if (!script.isFile) continue
                val text = script.readText()
                val fixed = text.lines().joinToString("\n") { line ->
                    val command = line.trim()
                    if (!command.startsWith("#") && "xdg-desktop-menu " in command && !command.endsWith("|| true")) {
                        changed++
                        "$line || true"
                    } else {
                        line
                    }
                }
                // writeText keeps the file's mode (the scripts must stay executable).
                if (fixed != text) script.writeText(fixed)
            }
            if (changed == 0) {
                // jpackage wrote its scripts differently: look at them again rather than ship unchecked.
                throw GradleException("${deb.name}: no xdg-desktop-menu line in its postinst or prerm to allow to fail")
            }
            exec.exec {
                commandLine("dpkg-deb", "--root-owner-group", "-Zxz", "--build", work.absolutePath, deb.absolutePath)
            }
            logger.lifecycle("${deb.name}: $changed app-menu command(s) may fail now (no menu folders)")
        } finally {
            work.deleteRecursively()
        }
    }
}
