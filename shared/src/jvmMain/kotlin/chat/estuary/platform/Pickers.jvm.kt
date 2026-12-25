package chat.estuary.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import chat.estuary.resources.Res
import chat.estuary.resources.picker_choose_files
import chat.estuary.resources.picker_filter_images
import chat.estuary.resources.picker_filter_media
import chat.estuary.resources.picker_filter_videos
import chat.estuary.resources.picker_save_as
import org.jetbrains.compose.resources.stringResource
import java.awt.FileDialog
import java.awt.Frame
import java.io.File

// The desktop: the system's own file dialogs, as file: URIs. Windows: Explorer's own
// ([FileDialogs.native], set by the desktop app); elsewhere, and if that fails, AWT's
// FileDialog (GTK's on Linux, the Finder's on macOS; on Windows the old one, without filters).

private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "bmp")
private val VIDEO_EXTENSIONS = setOf("mp4", "mov", "webm", "mkv", "avi", "3gp")

/** Files of these [extensions] only, shown in the dialog as [name]. */
class FileFilter(val name: String, val extensions: Set<String>)

/** File dialogs of the platform's own that AWT doesn't give (Windows' current one). */
interface NativeFileDialogs {
    /** The files chosen (empty: cancelled), or `null` if this dialog couldn't be shown. */
    fun open(title: String, multiple: Boolean, filter: FileFilter?): List<File>?

    /** The file to save to (empty: cancelled), or `null` if this dialog couldn't be shown. */
    fun save(title: String, suggestedName: String): List<File>?
}

/** The desktop app's [NativeFileDialogs], where it has them; set before any window opens. */
object FileDialogs {
    @Volatile
    var native: NativeFileDialogs? = null

    /** The app's window: AWT's dialogs open over it, under its name and icon (Linux shows Java's otherwise). */
    @Volatile
    var owner: Frame? = null
}

/** Opens the dialog (modal) and returns the chosen files. */
private fun choose(title: String, multiple: Boolean, filter: FileFilter?, accept: (File) -> Boolean): List<String> {
    val files = FileDialogs.native?.open(title, multiple, filter) ?: run {
        val dialog = FileDialog(FileDialogs.owner, title, FileDialog.LOAD)
        dialog.isMultipleMode = multiple
        dialog.setFilenameFilter { dir, name -> accept(File(dir, name)) }
        dialog.isVisible = true
        dialog.files.orEmpty().toList()
    }
    return files.filter(accept).map { it.toURI().toString() }
}

@Composable
actual fun rememberMediaPicker(choice: MediaChoice, max: Int, onPicked: (List<String>) -> Unit): () -> Unit {
    val current = rememberUpdatedState(onPicked)
    val title = stringResource(Res.string.picker_choose_files)
    val filterName = stringResource(
        when (choice) {
            MediaChoice.Images -> Res.string.picker_filter_images
            MediaChoice.ImagesAndVideos -> Res.string.picker_filter_media
            MediaChoice.Videos -> Res.string.picker_filter_videos
        },
    )
    return remember(choice, max, title, filterName) {
        {
            val extensions = when (choice) {
                MediaChoice.Images -> IMAGE_EXTENSIONS
                MediaChoice.ImagesAndVideos -> IMAGE_EXTENSIONS + VIDEO_EXTENSIONS
                MediaChoice.Videos -> VIDEO_EXTENSIONS
            }
            val picked = choose(title, max > 1, FileFilter(filterName, extensions)) { it.extension.lowercase() in extensions }.take(max)
            if (picked.isNotEmpty()) current.value(picked)
        }
    }
}

@Composable
actual fun rememberDocumentPicker(mimeTypes: List<String>, multiple: Boolean, onPicked: (List<String>) -> Unit): () -> Unit {
    val current = rememberUpdatedState(onPicked)
    val title = stringResource(Res.string.picker_choose_files)
    return remember(multiple, title) {
        {
            val picked = choose(title, multiple, filter = null) { it.isFile }
            if (picked.isNotEmpty()) current.value(picked)
        }
    }
}

@Composable
actual fun rememberDocumentCreator(mimeType: String, onCreated: (String?) -> Unit): (suggestedName: String) -> Unit {
    val current = rememberUpdatedState(onCreated)
    val title = stringResource(Res.string.picker_save_as)
    return remember(title) {
        { name ->
            // Cancelled in the native dialog (empty) is cancelled; only `null` falls back.
            val native = FileDialogs.native?.save(title, name)
            val chosen = if (native != null) native.firstOrNull() else run {
                val dialog = FileDialog(FileDialogs.owner, title, FileDialog.SAVE)
                dialog.file = name
                dialog.isVisible = true
                dialog.file?.let { File(dialog.directory, it) }
            }
            current.value(chosen?.toURI()?.toString())
        }
    }
}

@Composable
actual fun rememberPermission(permission: AppPermission, onResult: (Boolean) -> Unit): PermissionRequest {
    val current = rememberUpdatedState(onResult)
    return remember(permission) {
        object : PermissionRequest {
            override val granted = true
            override fun request() = current.value(true)
        }
    }
}

@Composable
actual fun rememberCameraCapture(onCaptured: (String) -> Unit): CameraCapture? = null

@Composable
actual fun rememberPhoneNumberPicker(onPicked: (name: String, number: String) -> Unit): (() -> Unit)? = null
