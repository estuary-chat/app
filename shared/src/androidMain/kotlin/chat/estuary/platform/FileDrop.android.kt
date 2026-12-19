package chat.estuary.platform

import android.app.Activity
import android.content.ClipDescription
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.platform.LocalContext

/**
 * Files dragged in from other apps: DeX's or the desktop mode's file manager, a split-screen
 * gallery. Their `content:` URIs can be read once the activity has asked for the drag's
 * permission, which lasts while the activity does (long enough to send them).
 */
@Composable
actual fun Modifier.fileDropTarget(onHover: (Boolean) -> Unit, onFiles: (List<String>) -> Unit): Modifier {
    val hover by rememberUpdatedState(onHover)
    val files by rememberUpdatedState(onFiles)
    val activity = LocalContext.current.findActivity()
    val target = remember(activity) {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) = hover(true)
            override fun onExited(event: DragAndDropEvent) = hover(false)
            override fun onEnded(event: DragAndDropEvent) = hover(false)
            override fun onDrop(event: DragAndDropEvent): Boolean {
                hover(false)
                val drag = event.toAndroidDragEvent()
                activity?.requestDragAndDropPermissions(drag)
                val clip = drag.clipData ?: return false
                val uris = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri?.toString() }
                if (uris.isEmpty()) return false
                files(uris)
                return true
            }
        }
    }
    return dragAndDropTarget(
        // Files (any type that isn't text: text dragged in goes to the message box itself).
        shouldStartDragAndDrop = { event ->
            val description = event.toAndroidDragEvent().clipDescription
            description != null && (0 until description.mimeTypeCount).any { i ->
                val type = description.getMimeType(i)
                !type.startsWith("text/") && type != ClipDescription.MIMETYPE_TEXT_INTENT
            }
        },
        target = target,
    )
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
