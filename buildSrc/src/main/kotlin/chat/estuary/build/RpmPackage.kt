package chat.estuary.build

import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

/**
 * What the RPM requires of the system. jpackage looks up the packages that provide the libraries
 * the app's native files link against only when the package is the build system's own kind: on
 * Ubuntu (CI) it does that for the DEB, but leaves the RPM with no library requirements at all, so
 * on a Fedora without ALSA or some X11 libraries Estuary installed and then couldn't start. The
 * RPM gets them as RPM capabilities instead (`libX11.so.6()(64bit)`), which every RPM system's
 * packages provide whatever they're called: the libraries named in the app folder's ELF files
 * (`DT_NEEDED`) that the app doesn't bring itself. jpackage adds its own `xdg-utils`.
 *
 * Only the files in the folder, as jpackage reads for the DEB: libraries inside jars (MapLibre's,
 * JNA's) unpack at run time and load only when used.
 */
object RpmPackage {
    /** The requirements as one `--linux-package-deps` value: comma-separated, no spaces (Compose's argfile splits on them). */
    fun requires(appDir: File): String {
        val files = appDir.walk().filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }.toList()
        val bundled = files.mapTo(HashSet()) { it.name }
        val needed = sortedSetOf<String>()
        var elfFiles = 0
        for (file in files) {
            val libraries = neededLibraries(file) ?: continue
            elfFiles++
            libraries.filterNotTo(needed) { it in bundled }
        }
        if (elfFiles == 0 || needed.isEmpty()) {
            throw GradleException("$appDir: no native files that need system libraries, so nothing for the RPM to require; look at the folder")
        }
        return needed.joinToString(",") { "$it()(64bit)" }
    }

    /**
     * [requires] as a value read when the RPM task runs, after createDistributable made the folder.
     * (A `map` on the folder's provider is read when the configuration cache is stored, before.)
     */
    abstract class Requires : ValueSource<String, Requires.Parameters> {
        interface Parameters : ValueSourceParameters {
            val appDir: DirectoryProperty
        }

        override fun obtain(): String = requires(parameters.appDir.get().asFile)
    }

    /** The libraries an ELF file names as needed; null if it isn't a dynamically linked ELF file. */
    private fun neededLibraries(file: File): List<String>? = RandomAccessFile(file, "r").use { elf ->
        if (elf.length() < 64) return null
        val ident = ByteArray(6)
        elf.readFully(ident)
        if (ident[0] != 0x7f.toByte() || ident[1] != 'E'.code.toByte() || ident[2] != 'L'.code.toByte() || ident[3] != 'F'.code.toByte()) {
            return null
        }
        // 64-bit little-endian only: the app is built for x86_64 and aarch64, and the "(64bit)" marker says so.
        if (ident[4] != 2.toByte() || ident[5] != 1.toByte()) throw GradleException("$file: an ELF file that isn't 64-bit little-endian")
        val read = { offset: Long, size: Int ->
            val bytes = ByteArray(size)
            elf.seek(offset)
            elf.readFully(bytes)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        }
        val header = read(0, 64)
        val sectionsAt = header.getLong(0x28)
        val sectionSize = header.getShort(0x3A).toInt() and 0xffff
        var sectionCount = header.getShort(0x3C).toInt() and 0xffff
        if (sectionsAt == 0L) throw GradleException("$file: an ELF file without section headers")
        // More sections than the header's field holds: the count is in the first section's size.
        if (sectionCount == 0) sectionCount = read(sectionsAt + 0x20, 8).getLong(0).toInt()
        val sections = read(sectionsAt, sectionSize * sectionCount)
        fun type(index: Int) = sections.getInt(index * sectionSize + 4)
        fun offset(index: Int) = sections.getLong(index * sectionSize + 0x18)
        fun size(index: Int) = sections.getLong(index * sectionSize + 0x20)
        fun link(index: Int) = sections.getInt(index * sectionSize + 0x28)

        val dynamic = (0 until sectionCount).firstOrNull { type(it) == 6 } ?: return null // SHT_DYNAMIC: none in a static file
        val strings = read(offset(link(dynamic)), size(link(dynamic)).toInt())
        val entries = read(offset(dynamic), size(dynamic).toInt())
        buildList {
            for (at in 0 until entries.limit() step 16) {
                val tag = entries.getLong(at)
                if (tag == 0L) break // DT_NULL
                if (tag == 1L) { // DT_NEEDED: an offset into the string table
                    var end = entries.getLong(at + 8).toInt()
                    val start = end
                    while (strings.get(end) != 0.toByte()) end++
                    add(String(ByteArray(end - start) { strings.get(start + it) }, Charsets.UTF_8))
                }
            }
        }
    }
}
