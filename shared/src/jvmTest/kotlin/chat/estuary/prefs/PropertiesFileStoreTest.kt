package chat.estuary.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Properties

class PropertiesFileStoreTest {

    @Test
    fun aChangeIsReadableAtOnceAndOnDiskAfterAFlush() = withFile { file ->
        val store = PropertiesFileStore(file)
        store.edit {
            putString("name", "Zoë")
            putInt("count", 3)
        }
        assertEquals("Zoë", store.getString("name"))
        assertEquals(3, store.getInt("count", 0))

        store.flush()
        assertEquals(mapOf("name" to "Zoë", "count" to "3"), onDisk(file))

        store.edit { remove("name") }
        assertNull(store.getString("name"))
        store.flush()
        assertEquals(mapOf("count" to "3"), onDisk(file))
    }

    /** Edits made faster than they're written share writes; the last one always gets there. */
    @Test
    fun theLastOfManyChangesIsSaved() = withFile { file ->
        val store = PropertiesFileStore(file)
        repeat(500) { i -> store.edit { putInt("value", i) } }
        store.flush()
        assertEquals(mapOf("value" to "499"), onDisk(file))
        assertFalse(File(file.path + ".partial").exists())
    }

    /** From several threads: no change is lost to another one's write. */
    @Test
    fun changesFromSeveralThreadsAreAllSaved() = withFile { file ->
        val store = PropertiesFileStore(file)
        val threads = (0 until 4).map { t ->
            Thread { repeat(50) { i -> store.edit { putInt("$t.$i", i) } } }.apply { start() }
        }
        threads.forEach { it.join() }
        store.flush()
        assertEquals(200, onDisk(file).size)
    }

    @Test
    fun aStoreOpenedNextReadsTheChange() = withFile { file ->
        PropertiesFileStore(file).edit { putBoolean("on", true) }
        assertEquals(true, PropertiesFileStore(file).getBoolean("on", false))
    }

    /** What the file has, read without the store. */
    private fun onDisk(file: File): Map<String, String> {
        val saved = Properties().apply { file.inputStream().use(::load) }
        return saved.stringPropertyNames().associateWith { saved.getProperty(it) }
    }

    private fun withFile(test: (File) -> Unit) {
        val dir = Files.createTempDirectory("estuary-store-test").toFile()
        try {
            // In a folder that doesn't exist yet, as on the first start.
            test(dir.resolve("data/store.properties"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
