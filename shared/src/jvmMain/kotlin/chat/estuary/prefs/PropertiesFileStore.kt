package chat.estuary.prefs

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * [KeyValueStore] in a properties file, for the desktop. Values are kept as text; a set is its
 * members joined by [SEPARATOR] (a control character nobody types).
 *
 * An [edit] is readable at once, and saved in the background: edits come from the UI thread (a
 * draft, as it's typed), which must not wait for a disk. The file is written whole (preference
 * files are small) and atomically, straight away; edits made while a write waits for its turn go
 * into that one. Whoever ends the process, or reads the file itself, calls [flush] first.
 */
class PropertiesFileStore(private val file: File) : KeyValueStore {
    // All guarded by `values`' lock.
    private val values = Properties()

    /** [values] has changes the file doesn't. */
    private var changed = false

    /** A write is waiting for its turn on [writer]: it will take every change made until then. */
    private var queued = false

    init {
        // Another store may have just changed this file: its changes are read, not lost.
        writer.submit(Runnable {}).get()
        if (file.isFile) file.inputStream().use(values::load)
    }

    override fun contains(key: String) = read(key) != null

    override fun getBoolean(key: String, default: Boolean) =
        read(key)?.toBooleanStrictOrNull() ?: default

    override fun getInt(key: String, default: Int) = read(key)?.toIntOrNull() ?: default

    override fun getFloat(key: String, default: Float) = read(key)?.toFloatOrNull() ?: default

    override fun getString(key: String): String? = read(key)

    override fun getStringSet(key: String): Set<String>? =
        read(key)?.let { if (it.isEmpty()) emptySet() else it.split(SEPARATOR).toSet() }

    override fun allStrings(): Map<String, String> =
        synchronized(values) { values.stringPropertyNames().associateWith { values.getProperty(it) } }

    override fun keys(): Set<String> = synchronized(values) { values.stringPropertyNames().toSet() }

    override fun edit(changes: KeyValueStore.Editor.() -> Unit) {
        synchronized(values) {
            object : KeyValueStore.Editor {
                override fun putBoolean(key: String, value: Boolean) { values.setProperty(key, value.toString()) }
                override fun putInt(key: String, value: Int) { values.setProperty(key, value.toString()) }
                override fun putFloat(key: String, value: Float) { values.setProperty(key, value.toString()) }
                override fun putString(key: String, value: String) { values.setProperty(key, value) }
                override fun putStringSet(key: String, value: Set<String>) {
                    values.setProperty(key, value.joinToString(SEPARATOR))
                }
                override fun remove(key: String) { values.remove(key) }
            }.changes()
            changed = true
            if (!queued) {
                queued = true
                writer.execute { save() }
            }
        }
    }

    /** Waits until every change made so far is in the file. */
    fun flush() {
        writer.submit(Runnable { save() }).get()
    }

    private fun read(key: String): String? = synchronized(values) { values.getProperty(key) }

    /** Writes the changes not in the file yet, if any. Only on [writer]. */
    private fun save() {
        val content = synchronized(values) {
            queued = false
            if (!changed) return
            changed = false
            ByteArrayOutputStream().also { values.store(it, null) }.toByteArray()
        }
        try {
            file.parentFile?.mkdirs()
            val partial = File(file.path + ".partial")
            partial.writeBytes(content)
            Files.move(partial.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            // Written with the next change, or by the next flush.
            synchronized(values) { changed = true }
            System.err.println("Cannot save ${file.name}: $e")
        }
    }

    private companion object {
        const val SEPARATOR = "\u001F"

        /** Writes every store's file, one at a time. A daemon: it doesn't keep the process alive. */
        val writer: ExecutorService = Executors.newSingleThreadExecutor { work ->
            Thread(work, "settings-writer").apply { isDaemon = true }
        }
    }
}
