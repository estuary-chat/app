package chat.estuary.desktop

import chat.estuary.backup.AppBackup
import chat.estuary.backup.BackupException
import chat.estuary.backup.BackupFile
import chat.estuary.prefs.PropertiesFileStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.w3c.dom.Element
import java.io.File
import java.io.IOException
import java.net.URI
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.system.exitProcess

/**
 * The backup file on the desktop ([BackupFile]: the same as Android's, so a backup moves between
 * them both ways): the core's data and store key, the settings (properties files) and the app's
 * own folders. A restore is unpacked beside the current data, then put in place by
 * [applyPendingRestore] when the app starts again ([restart]). An Android backup's settings are
 * turned into the desktop's.
 */
internal class DesktopBackup(private val app: DesktopApp) : AppBackup {

    override suspend fun export(destination: String, passphrase: CharArray) = withContext(Dispatchers.IO) {
        translated {
            val snapshot = DesktopPaths.cacheDir.resolve("backup-${System.nanoTime()}")
            try {
                app.core.get().snapshotData(snapshot.resolve("core").absolutePath)
                val storeKey = DesktopStoreKey.getOrCreate(DATA)
                fileOf(destination).outputStream().use { raw ->
                    BackupFile.write(raw, passphrase) { zip ->
                        val manifest = BackupFile.manifest("desktop", desktopAppVersion(), System.currentTimeMillis())
                        BackupFile.addEntry(zip, BackupFile.MANIFEST, manifest.toByteArray())
                        BackupFile.addEntry(zip, BackupFile.STORE_KEY, storeKey)
                        BackupFile.addTree(zip, snapshot.resolve("core"), "core/")
                        // The files themselves are read: with the changes made just now.
                        app.flushStores()
                        DATA.listFiles().orEmpty()
                            .filter { it.isFile && it.name.endsWith(".properties") && it.nameWithoutExtension !in DEVICE_SETTINGS }
                            .forEach { BackupFile.addFile(zip, it, "prefs/${it.name}") }
                        DATA.listFiles().orEmpty()
                            .filter { it.isDirectory && it.name !in NOT_FILES }
                            .forEach { BackupFile.addTree(zip, it, "files/${it.name}/") }
                    }
                }
            } finally {
                snapshot.deleteRecursively()
            }
        }
    }

    override suspend fun prepareRestore(source: String, passphrase: CharArray) = withContext(Dispatchers.IO) {
        translated {
            val staging = DATA.resolve(STAGING)
            PENDING.delete()
            try {
                fileOf(source).inputStream().use { BackupFile.read(it, passphrase, staging) }
                PENDING.createNewFile()
            } catch (e: Exception) {
                staging.deleteRecursively()
                throw e
            }
        }
    }

    /** Starts Estuary again (the packaged app; a run from Gradle just ends) and quits this one. */
    override fun restart() {
        val me = ProcessHandle.current()
        DesktopPaths.launcher?.let { command ->
            // The new one waits for this one to end, which holds the single-instance lock.
            val _ = runCatching { ProcessBuilder(command, AFTER_PID, me.pid().toString()).start() }
        }
        exitProcess(0)
    }

    private inline fun translated(block: () -> Unit) {
        try {
            block()
        } catch (e: IOException) {
            throw BackupException(e.message)
        }
    }

    companion object {
        /** `--after-pid <pid>`: wait for that process to end before starting (a restart). */
        const val AFTER_PID = "--after-pid"

        private val DATA = DesktopPaths.dataDir
        private val PENDING = DATA.resolve("restore-pending")
        private const val STAGING = "restore-staging"

        /** Settings that belong to this computer: the tray hint, the passcode, the MCP server. */
        private val DEVICE_SETTINGS = setOf("desktop", "app_lock", DesktopMcpHost.STORE)

        /** Folders in the data folder that aren't the app's own files. */
        private val NOT_FILES = setOf("core", "cache", STAGING, "core.before-restore")

        private fun fileOf(location: String) = if (location.startsWith("file:")) File(URI(location)) else File(location)

        /**
         * Puts a prepared restore in place: first thing in `main`, before the core or any
         * settings are opened. The current data is kept until the restored data is in place.
         */
        fun applyPendingRestore() {
            if (!PENDING.exists()) return
            val staging = DATA.resolve(STAGING)
            try {
                val core = DATA.resolve("core")
                val old = DATA.resolve("core.before-restore")
                old.deleteRecursively()
                if (core.exists() && !core.renameTo(old)) throw IOException("cannot move the current data aside")
                if (!staging.resolve("core").renameTo(core)) {
                    old.renameTo(core)
                    throw IOException("cannot put the restored data in place")
                }
                DesktopStoreKey.replace(DATA, staging.resolve(BackupFile.STORE_KEY).readBytes())
                staging.resolve("prefs").listFiles().orEmpty().forEach { prefs ->
                    when {
                        prefs.nameWithoutExtension in DEVICE_SETTINGS -> Unit
                        prefs.name.endsWith(".properties") -> prefs.copyTo(DATA.resolve(prefs.name), overwrite = true)
                        // An Android backup: SharedPreferences, the same stores by name.
                        prefs.name.endsWith(".xml") -> importAndroidPrefs(prefs, DATA.resolve(prefs.nameWithoutExtension + ".properties"))
                    }
                }
                staging.resolve("files").listFiles().orEmpty().forEach { file ->
                    file.copyRecursively(DATA.resolve(file.name), overwrite = true)
                }
                old.deleteRecursively()
                System.err.println("Restored a backup")
            } catch (e: Exception) {
                System.err.println("Cannot restore the backup: $e")
            } finally {
                staging.deleteRecursively()
                PENDING.delete()
            }
        }

        /** An Android SharedPreferences file's values, into the desktop's properties store [into]. */
        internal fun importAndroidPrefs(xml: File, into: File) {
            val factory = DocumentBuilderFactory.newInstance().apply {
                // A settings file has no business with DTDs or outside entities.
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                isExpandEntityReferences = false
            }
            val root = factory.newDocumentBuilder().parse(xml).documentElement
            val store = PropertiesFileStore(into)
            store.edit {
                val nodes = root.childNodes
                for (i in 0 until nodes.length) {
                    val element = nodes.item(i) as? Element ?: continue
                    val key = element.getAttribute("name").takeIf { it.isNotEmpty() } ?: continue
                    when (element.tagName) {
                        "string" -> putString(key, element.textContent)
                        "boolean" -> putBoolean(key, element.getAttribute("value").toBoolean())
                        "int" -> element.getAttribute("value").toIntOrNull()?.let { putInt(key, it) }
                        "float" -> element.getAttribute("value").toFloatOrNull()?.let { putFloat(key, it) }
                        // Kept as text: the desktop's store reads numbers from text.
                        "long" -> putString(key, element.getAttribute("value"))
                        "set" -> {
                            val members = element.getElementsByTagName("string")
                            putStringSet(key, (0 until members.length).map { members.item(it).textContent }.toSet())
                        }
                    }
                }
            }
            store.flush()
        }
    }
}
