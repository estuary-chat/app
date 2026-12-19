package chat.estuary.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import chat.estuary.resources.Res
import chat.estuary.resources.shortcuts_walk
import chat.estuary.resources.shortcuts_walk_menu
import chat.estuary.resources.shortcuts_walk_commands
import chat.estuary.resources.shortcuts_page
import chat.estuary.resources.shortcuts_regions
import chat.estuary.resources.shortcuts_viewer
import chat.estuary.resources.shortcuts_section_anywhere
import chat.estuary.resources.shortcuts_section_chat
import chat.estuary.resources.shortcuts_escape
import chat.estuary.resources.shortcuts_list
import chat.estuary.resources.shortcuts_new_chat
import chat.estuary.resources.shortcuts_next_chat
import chat.estuary.resources.shortcuts_next_unread
import chat.estuary.resources.shortcuts_paste
import chat.estuary.resources.shortcuts_results
import chat.estuary.resources.shortcuts_row_options
import chat.estuary.resources.shortcuts_search
import chat.estuary.resources.shortcuts_search_chat
import chat.estuary.resources.shortcuts_send
import chat.estuary.resources.shortcuts_settings
import chat.estuary.resources.shortcuts_tabs
import chat.estuary.resources.shortcuts_title
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** The keys and what they do, by section, in the order the sheet lists them (see [Shortcut], [shortcutFor]). */
private val shortcuts: List<Pair<StringResource, List<Pair<String, StringResource>>>> = listOf(
    Res.string.shortcuts_section_anywhere to listOf(
        "Ctrl+K" to Res.string.shortcuts_search,
        "Ctrl+F" to Res.string.shortcuts_search_chat,
        "Ctrl+N" to Res.string.shortcuts_new_chat,
        "Ctrl+," to Res.string.shortcuts_settings,
        "Ctrl+1 · 2 · 3" to Res.string.shortcuts_tabs,
        "Alt+↑ · Alt+↓" to Res.string.shortcuts_next_chat,
        "Alt+Shift+↑ · ↓" to Res.string.shortcuts_next_unread,
        "F6 · Shift+F6" to Res.string.shortcuts_regions,
        "↑ · ↓ · Enter" to Res.string.shortcuts_results,
        "Shift+F10 · Menu" to Res.string.shortcuts_row_options,
        "← → · + − · 0" to Res.string.shortcuts_viewer,
        "Ctrl+/ · F1" to Res.string.shortcuts_list,
    ),
    Res.string.shortcuts_section_chat to listOf(
        "Enter" to Res.string.shortcuts_send,
        "↑ · ↓" to Res.string.shortcuts_walk,
        "Enter" to Res.string.shortcuts_walk_menu,
        "/react · /edit · /pin …" to Res.string.shortcuts_walk_commands,
        "Page Up · Page Down" to Res.string.shortcuts_page,
        "Esc" to Res.string.shortcuts_escape,
        "Ctrl+V" to Res.string.shortcuts_paste,
    ),
)

/** The keyboard shortcuts (the desktop's), listed: Ctrl+/ or F1. */
@Composable
fun ShortcutsSheet(onDismiss: () -> Unit) {
    AppPopup(onDismissRequest = onDismiss, scrollable = true) {
        Text(
            stringResource(Res.string.shortcuts_title),
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.padding(horizontal = 24.dp).padding(bottom = 12.dp),
        )
        shortcuts.forEach { (section, keysList) ->
            Text(
                stringResource(section),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 24.dp).padding(top = 12.dp, bottom = 4.dp),
            )
        keysList.forEach { (keys, what) ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 6.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier.widthIn(min = 132.dp),
                ) {
                    Text(
                        keys,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
                Text(stringResource(what), style = MaterialTheme.typography.bodyMedium)
            }
        }
        }
    }
}
