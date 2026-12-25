package chat.estuary.build

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

/**
 * The icon and the app-menu entry of the DEB and the RPM. jpackage drops the `--icon` it's given
 * when it packs an app folder that's already made (as Compose does since 1.13) and installs its
 * own, Java's mascot (0.9.0 went out with it). It does take both files from its resource folder
 * (`--resource-dir`), but Compose passes an empty one of its own, after anything the build can add.
 * So this makes a Java home for Compose's packaging tasks whose `jpackage` runs the real one with
 * our folder last, which wins:
 *
 * - `bin/jpackage`
 * - `resources/<launcher>.png`
 * - `resources/<launcher>.desktop`, jpackage's own entry (it fills in the capitals) plus
 *   `StartupWMClass`, by which docks know that the app's windows belong to it.
 */
@DisableCachingByDefault(because = "Writes three small files")
abstract class LinuxMenuTask : DefaultTask() {
    /** The Java whose jpackage makes the packages. */
    @get:Input
    abstract val javaHome: Property<String>

    /** The launcher's name in the app's folder. */
    @get:Input
    abstract val launcher: Property<String>

    /** The class of the app's windows ([windowClass]). */
    @get:Input
    abstract val windowClass: Property<String>

    /** A PNG. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val icon: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun write() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        val resources = File(out, "resources").apply { mkdirs() }
        icon.get().asFile.copyTo(File(resources, "${launcher.get()}.png"))
        File(resources, "${launcher.get()}.desktop").writeText(
            """
            |[Desktop Entry]
            |Name=APPLICATION_NAME
            |Comment=APPLICATION_DESCRIPTION
            |Exec=APPLICATION_LAUNCHER
            |Icon=APPLICATION_ICON
            |Terminal=false
            |Type=Application
            |Categories=DEPLOY_BUNDLE_CATEGORY
            |StartupWMClass=${windowClass.get()}
            |DESKTOP_MIMES
            |
            """.trimMargin(),
        )
        val jpackage = File(javaHome.get(), "bin/jpackage")
        if (!jpackage.isFile) throw GradleException("No jpackage in ${javaHome.get()}")
        File(out, "bin/jpackage").apply {
            parentFile.mkdirs()
            writeText("#!/bin/sh\nexec \"$jpackage\" \"\$@\" --resource-dir \"$resources\"\n")
            setExecutable(true, false)
        }
    }

    companion object {
        /** What AWT names the windows' class on Linux (WM_CLASS): the main class, with dashes. */
        fun windowClass(mainClass: String): String = mainClass.replace('.', '-')
    }
}
