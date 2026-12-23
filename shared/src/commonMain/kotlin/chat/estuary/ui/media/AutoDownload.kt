package chat.estuary.ui.media

import chat.estuary.platform.sha256
import chat.estuary.platform.hex
import chat.estuary.app.AppServices
import chat.estuary.app.LocalApp
import androidx.compose.runtime.getValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.estuary.core.MediaInfo
import chat.estuary.prefs.AutoDownload
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Which of the auto-download settings applies to a file. */
enum class MediaCategory { Photo, Video, File }

/** Bigger files wait for a tap even when the setting allows downloading by themselves. */
private const val AUTO_PHOTO_BYTES = 16L * 1024 * 1024
private const val AUTO_VIDEO_BYTES = 32L * 1024 * 1024
private const val AUTO_FILE_BYTES = 32L * 1024 * 1024

/**
 * Whether [media] downloads by itself now: Settings' auto-download choice for its [category],
 * the network (Wi-Fi only = unmetered), and its size.
 */
@Composable
fun rememberAutoDownload(category: MediaCategory, media: MediaInfo): Boolean {
    val app = LocalApp.current
    val prefs by app.prefs.prefs.collectAsStateWithLifecycle()
    val unmetered by app.platform.unmeteredNetwork.collectAsStateWithLifecycle()
    val (rule, limit) = when (category) {
        MediaCategory.Photo -> prefs.autoDownloadPhotos to AUTO_PHOTO_BYTES
        MediaCategory.Video -> prefs.autoDownloadVideos to AUTO_VIDEO_BYTES
        MediaCategory.File -> prefs.autoDownloadFiles to AUTO_FILE_BYTES
    }
    if ((media.size?.toLong() ?: 0L) > limit) return false
    return when (rule) {
        AutoDownload.Never -> false
        AutoDownload.WifiOnly -> unmetered
        AutoDownload.Always -> true
    }
}

/** Received photos and videos copied to the gallery (Settings › Save to gallery), each once. */
private object GallerySaver {
    private const val PREFS = "gallery_saved"
    private const val KEY = "saved"
    /** How many saved files are remembered (oldest forgotten first). */
    private const val REMEMBERED = 2000

    /** Main thread only (composition's effects). */
    fun saveOnce(app: AppServices, accountId: String, media: MediaInfo, file: String, fallbackMime: String) {
        if (!app.prefs.current.saveToGallery) return
        val mime = media.mimetype?.takeIf { it.startsWith("image/") || it.startsWith("video/") } ?: fallbackMime
        val id = digest("$accountId|${media.source}")
        val prefs = app.preferences(PREFS)
        val saved = prefs.getString(KEY)?.split('\n')?.filter { it.isNotEmpty() }.orEmpty()
        if (id in saved) return
        prefs.edit { putString(KEY, (saved + id).takeLast(REMEMBERED).joinToString("\n")) }
        app.appScope.launch {
            val _ = runCatching { app.platform.saveToDevice(file, mime, media.filename) }
        }
    }

    private fun digest(text: String): String = hex(sha256(text.encodeToByteArray()).copyOf(12))
}

/**
 * Copies a received photo or video to the gallery once [handle] has downloaded it (not when it
 * was on the device already), if the user wants that.
 */
@Composable
fun SaveToGalleryWhenDownloaded(handle: MediaHandle?, accountId: String, media: MediaInfo, received: Boolean, fallbackMime: String) {
    val app = LocalApp.current
    val file = handle?.path
    val fresh = handle?.fresh == true
    LaunchedEffect(file, fresh, received) {
        if (received && fresh && file != null) GallerySaver.saveOnce(app, accountId, media, file, fallbackMime)
    }
}
