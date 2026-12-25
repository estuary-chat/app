package chat.estuary.build

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import javax.inject.Inject

/**
 * Packs Compose's AppImage folder (`packageAppImage`, a jpackage app image) into one `.AppImage`
 * file, on Linux: an AppDir (the folder plus AppRun, the .desktop entry, the icon and the
 * runtime's licence) packed by appimagetool with AppImage's type-2 runtime. Both are downloaded at
 * pinned releases and checked against their SHA-256 ([TOOLS]); see "Desktop installers" in
 * decisions.md.
 */
@DisableCachingByDefault(because = "Packs one large file from files that are already built")
abstract class AppImageTask @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {

    /** Compose's app image: `bin/<appName>` and `lib/`. */
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val appImageDir: DirectoryProperty

    /** The app's icon, a PNG. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val icon: RegularFileProperty

    /** The type-2 runtime's licence and its libraries' (the runtime goes into the file). */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val runtimeLicense: RegularFileProperty

    /** The launcher's name in `bin/`, and the name menus show. */
    @get:Input
    abstract val appName: Property<String>

    /** The icon's and the .desktop entry's name. */
    @get:Input
    abstract val id: Property<String>

    @get:Input
    abstract val comment: Property<String>

    /** The .desktop entry's categories, e.g. `Network;InstantMessaging;`. */
    @get:Input
    abstract val categories: Property<String>

    /** The class of the app's windows ([LinuxMenuTask.windowClass]). */
    @get:Input
    abstract val windowClass: Property<String>

    @get:Input
    abstract val version: Property<String>

    /** `x86_64` or `aarch64`: this computer's (no cross-packing). */
    @get:Input
    abstract val arch: Property<String>

    /** Where the tools are kept between builds. */
    @get:Internal
    abstract val toolsDir: DirectoryProperty

    /** Where the AppDir is put together. */
    @get:Internal
    abstract val workDir: DirectoryProperty

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @TaskAction
    fun pack() {
        if (!System.getProperty("os.name").orEmpty().startsWith("Linux")) {
            throw GradleException("AppImages are packed on Linux (jpackage makes the app image only for the system it runs on).")
        }
        val arch = arch.get()
        val tools = toolsDir.get().asFile.apply { mkdirs() }
        val appimagetool = fetch(tools, "appimagetool-$arch.AppImage", "https://github.com/AppImage/appimagetool/releases/download/$APPIMAGETOOL_VERSION/appimagetool-$arch.AppImage")
        val runtime = fetch(tools, "runtime-$arch", "https://github.com/AppImage/type2-runtime/releases/download/$RUNTIME_VERSION/runtime-$arch")
        appimagetool.setExecutable(true)

        val work = workDir.get().asFile
        work.deleteRecursively()
        work.mkdirs()
        val appDir = File(work, "${appName.get()}.AppDir")
        // cp -a: the app image's permissions and links as they are.
        execOperations.exec { commandLine("cp", "-a", appImageDir.get().asFile.absolutePath, appDir.absolutePath) }

        File(appDir, "AppRun").apply {
            writeText(
                """
                |#!/bin/sh
                |# Starts the app from the AppImage's folder (mounted read-only while it runs).
                |HERE="${'$'}(dirname "${'$'}(readlink -f "${'$'}0")")"
                |exec "${'$'}HERE/bin/${appName.get()}" "${'$'}@"
                |
                """.trimMargin(),
            )
            setExecutable(true, false)
        }
        File(appDir, "${id.get()}.desktop").writeText(
            listOf(
                "[Desktop Entry]",
                "Type=Application",
                "Name=${appName.get()}",
                "Comment=${comment.get()}",
                "Exec=${appName.get()}",
                "Icon=${id.get()}",
                "Categories=${categories.get()}",
                "Terminal=false",
                "StartupWMClass=${windowClass.get()}",
                "X-AppImage-Version=${version.get()}",
            ).joinToString("\n", postfix = "\n"),
        )
        icon.get().asFile.copyTo(File(appDir, "${id.get()}.png"))
        icon.get().asFile.copyTo(File(appDir, ".DirIcon"))
        runtimeLicense.get().asFile.copyTo(File(appDir, "usr/share/doc/appimage-runtime/LICENSE"))

        val output = outputFile.get().asFile
        output.parentFile.mkdirs()
        output.delete()
        execOperations.exec {
            executable = appimagetool.absolutePath
            // No FUSE needed to run appimagetool itself (CI runners, WSL, containers).
            environment("APPIMAGE_EXTRACT_AND_RUN", "1")
            environment("ARCH", arch)
            args("--no-appstream", "--runtime-file", runtime.absolutePath, appDir.absolutePath, output.absolutePath)
        }
    }

    /** [name] from [url] into [dir], once; refused unless its SHA-256 is the pinned one. */
    private fun fetch(dir: File, name: String, url: String): File {
        val expected = TOOLS[name] ?: throw GradleException("No pinned checksum for $name")
        val file = File(dir, name)
        if (file.isFile && sha256(file) == expected) return file
        val partial = File(dir, "$name.part")
        URI(url).toURL().openStream().use { Files.copy(it, partial.toPath(), StandardCopyOption.REPLACE_EXISTING) }
        val actual = sha256(partial)
        if (actual != expected) {
            partial.delete()
            throw GradleException("$name: SHA-256 $actual, expected $expected")
        }
        Files.move(partial.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        return file
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** appimagetool (MIT): packs the file; not part of it. */
        const val APPIMAGETOOL_VERSION = "1.9.1"

        /**
         * AppImage's type-2 runtime (MIT, with musl, libfuse (LGPL-2.1), squashfuse, zstd and
         * zlib linked in): the start of every AppImage, so it's shipped, with its licence.
         */
        const val RUNTIME_VERSION = "20251108"

        private val TOOLS = mapOf(
            "appimagetool-x86_64.AppImage" to "ed4ce84f0d9caff66f50bcca6ff6f35aae54ce8135408b3fa33abfc3cb384eb0",
            "appimagetool-aarch64.AppImage" to "f0837e7448a0c1e4e650a93bb3e85802546e60654ef287576f46c71c126a9158",
            "runtime-x86_64" to "2fca8b443c92510f1483a883f60061ad09b46b978b2631c807cd873a47ec260d",
            "runtime-aarch64" to "00cbdfcf917cc6c0ff6d3347d59e0ca1f7f45a6df1a428a0d6d8a78664d87444",
        )
    }
}
