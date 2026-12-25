package chat.estuary.updates

import chat.estuary.core.CoreException
import chat.estuary.core.CoreHolder
import chat.estuary.platform.epochMillis
import chat.estuary.prefs.KeyValueStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Telling the user that a newer Estuary is out, if they want that ([choice]): GitHub is asked for
 * the project's releases at most once a day, while the app is in front. Only a notice; getting it
 * stays with the download page. Not in apps that a store updates
 * ([chat.estuary.app.AppServices.updates] is `null` there).
 */
class UpdateChecks(
    private val store: KeyValueStore,
    private val current: String,
    private val now: () -> Long = ::epochMillis,
    /** The newest version for this system if it's newer than the one given; throws [CoreException]. */
    private val ask: suspend (current: String) -> String?,
) {
    constructor(store: KeyValueStore, current: String, core: CoreHolder) :
        this(store, current, ask = { core.get().newerVersion(it) })

    private val _choice = MutableStateFlow(if (CHOICE in store) store.getBoolean(CHOICE, false) else null)

    /** Whether to check; `null` until the user was asked. */
    val choice: StateFlow<Boolean?> = _choice.asStateFlow()

    private val _newer = MutableStateFlow(toTell())

    /** The newer version to tell the user about, until they dismiss it. */
    val newer: StateFlow<String?> = _newer.asStateFlow()

    fun choose(on: Boolean) {
        store.edit { putBoolean(CHOICE, on) }
        _choice.value = on
        _newer.value = toTell()
    }

    /** "Later": nothing more about [version] (a newer one is told again). */
    fun dismiss(version: String) {
        store.edit { putString(DISMISSED, version) }
        _newer.value = toTell()
    }

    /** Asks now, whatever the choice: the newer version, or `null` if this is the newest. */
    suspend fun checkNow(): String? {
        val version = ask(current)
        store.edit {
            putString(CHECKED_AT, now().toString())
            // For which version it was asked: after updating, the answer is out of date.
            putString(CHECKED_FOR, current)
            if (version == null) remove(NEWEST) else putString(NEWEST, version)
        }
        _newer.value = toTell()
        return version
    }

    /** Checks once a day while it runs and the user wants it. */
    suspend fun run() {
        while (true) {
            if (_choice.value == true && isDue()) {
                try {
                    val _ = checkNow()
                } catch (_: CoreException) {
                    // Offline, or GitHub is busy: later.
                }
            }
            delay(LOOK_AGAIN_MS)
        }
    }

    private fun isDue(): Boolean {
        val checked = store.getString(CHECKED_AT)?.toLongOrNull() ?: return true
        // (A clock set back doesn't stop the checks.)
        return store.getString(CHECKED_FOR) != current || now() - checked !in 0..<DAY_MS
    }

    private fun toTell(): String? = store.getString(NEWEST)
        ?.takeIf { _choice.value == true && store.getString(CHECKED_FOR) == current && it != store.getString(DISMISSED) }

    companion object {
        /** The store's name ([chat.estuary.app.AppServices.preferences]). */
        const val STORE = "update_checks"

        /** Where the newest version is for every system. */
        const val DOWNLOAD_URL = "https://estuary.devs.surf/#download"
        private const val CHOICE = "check"
        private const val CHECKED_AT = "checked_at"
        private const val CHECKED_FOR = "checked_for"
        private const val NEWEST = "newest"
        private const val DISMISSED = "dismissed"
        private const val DAY_MS = 24 * 60 * 60 * 1000L
        private const val LOOK_AGAIN_MS = 60 * 60 * 1000L
    }
}
