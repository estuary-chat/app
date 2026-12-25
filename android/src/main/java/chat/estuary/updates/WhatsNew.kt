package chat.estuary.updates

import chat.estuary.updates.ReleaseNotes
import android.app.NotificationManager
import android.content.Context
import androidx.core.content.edit
import chat.estuary.EstuaryApplication
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * This version's notes ("what's new", bundled from `changelog/<version>.md`): shown once after
 * updating, and from Settings › About. (Newer versions are [UpdateChecks].)
 */
class WhatsNew(private val app: EstuaryApplication) : ReleaseNotes {
    private val stored = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val packageInfo = app.packageManager.getPackageInfo(app.packageName, 0)
    override val versionName: String = packageInfo.versionName.orEmpty()
    private val versionCode: Int = packageInfo.longVersionCode.toInt()

    private val _pending = MutableStateFlow<String?>(null)

    /** This version's notes until the user has seen them once after updating; `null` otherwise. */
    override val pending: StateFlow<String?> = _pending.asStateFlow()

    init {
        forgetUpdateChecks()
        var seen = stored.getInt(KEY_SEEN, -1)
        // A fresh install has nothing new to tell.
        if (seen < 0 && packageInfo.firstInstallTime == packageInfo.lastUpdateTime) {
            seen = versionCode
            stored.edit { putInt(KEY_SEEN, seen) }
        }
        _pending.value = if (seen < versionCode) notes() else null
    }

    /** This version's notes, if there are any. */
    override fun notes(): String? =
        runCatching { app.assets.open(ASSET).bufferedReader().use { it.readText() } }.getOrNull()?.takeIf { it.isNotBlank() }

    override fun seen() {
        stored.edit { putInt(KEY_SEEN, versionCode) }
        _pending.value = null
    }

    /**
     * What 0.3's update checks left behind: the usage-numbers choice and random id, the releases
     * last seen, downloaded updates and their notification channel.
     */
    private fun forgetUpdateChecks() {
        if (OLD_KEYS.any(stored::contains)) stored.edit { OLD_KEYS.forEach(::remove) }
        app.getSystemService(NotificationManager::class.java).deleteNotificationChannel(OLD_CHANNEL)
        app.appScope.launch(Dispatchers.IO) { File(app.cacheDir, OLD_DOWNLOADS).deleteRecursively() }
    }

    companion object {
        const val ASSET = "whats_new.md"
        private const val PREFS = "updates"
        private const val KEY_SEEN = "whats_new_seen"
        private val OLD_KEYS = listOf(
            "usage_choice",
            "install_id",
            "forget_id",
            "last_check_ms",
            "dismissed_code",
            "notified_code",
            "releases",
        )
        private const val OLD_CHANNEL = "updates"
        private const val OLD_DOWNLOADS = "updates"
    }
}
