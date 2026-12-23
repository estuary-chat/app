package chat.estuary.calls

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.estuary.core.ScreenShareSource
import chat.estuary.resources.Res
import chat.estuary.resources.action_cancel
import chat.estuary.resources.call_share_pick_title
import chat.estuary.resources.call_share_screen_n
import chat.estuary.resources.call_share_whole_screen
import chat.estuary.resources.call_share_windows
import chat.estuary.resources.ic_screen_share
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * What to share in a call (the desktop): the screens, then the windows by their titles. A
 * dialog, as it asks one thing over the call.
 */
@Composable
fun ScreenSharePicker(sources: List<ScreenShareSource>, onPick: (ScreenShareSource) -> Unit, onDismiss: () -> Unit) {
    val screens = sources.filter { !it.window }
    val windows = sources.filter { it.window && it.title.isNotBlank() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.call_share_pick_title)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(screens.size) { i ->
                    val source = screens[i]
                    Source(
                        if (screens.size == 1) {
                            stringResource(Res.string.call_share_whole_screen)
                        } else {
                            stringResource(Res.string.call_share_screen_n, i + 1)
                        },
                        screen = true,
                    ) { onPick(source) }
                }
                if (windows.isNotEmpty()) {
                    item {
                        Text(
                            stringResource(Res.string.call_share_windows),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
                        )
                    }
                    items(windows, key = { "window:${it.id}" }) { source ->
                        Source(source.title, screen = false) { onPick(source) }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.action_cancel)) } },
    )
}

@Composable
private fun Source(label: String, screen: Boolean, onClick: () -> Unit) {
    ListItem(
        leadingContent = if (screen) {
            { Icon(painterResource(Res.drawable.ic_screen_share), contentDescription = null) }
        } else {
            null
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(onClick = onClick),
    ) { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
}
