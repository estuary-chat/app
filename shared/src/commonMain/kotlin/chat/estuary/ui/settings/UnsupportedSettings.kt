package chat.estuary.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import chat.estuary.prefs.AppPrefs
import chat.estuary.prefs.AppPrefsStore
import chat.estuary.resources.*
import chat.estuary.ui.common.SheetDialog
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/**
 * Which messages Estuary can't show leave a note in the chat (Settings › Messages): per network,
 * without what widgets keep in the room, and without the kinds in a list the user can change.
 * Messages that couldn't be decrypted, and WhatsApp's that only the phone can show, always do.
 */
@Composable
internal fun UnsupportedRows(prefs: AppPrefs, store: AppPrefsStore) {
    var editing by remember { mutableStateOf(false) }
    SwitchRow(
        title = stringResource(Res.string.prefs_unsupported_whatsapp),
        summary = stringResource(Res.string.prefs_unsupported_whatsapp_summary),
        checked = prefs.showUnsupportedWhatsApp,
        onChange = { on -> store.update { it.copy(showUnsupportedWhatsApp = on) } },
    )
    SwitchRow(
        title = stringResource(Res.string.prefs_unsupported_matrix),
        summary = stringResource(Res.string.prefs_unsupported_matrix_summary),
        checked = prefs.showUnsupportedMatrix,
        onChange = { on -> store.update { it.copy(showUnsupportedMatrix = on) } },
    )
    if (prefs.showUnsupportedMatrix) {
        SwitchRow(
            title = stringResource(Res.string.prefs_hide_widget_data),
            summary = stringResource(Res.string.prefs_hide_widget_data_summary),
            checked = prefs.hideWidgetData,
            onChange = { on -> store.update { it.copy(hideWidgetData = on) } },
        )
        ListItem(
            supportingContent = {
                Text(pluralStringResource(Res.plurals.prefs_hidden_types_summary, prefs.hiddenEventTypes.size, prefs.hiddenEventTypes.size))
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.clickable { editing = true },
        ) { Text(stringResource(Res.string.prefs_hidden_types)) }
    }
    if (editing) {
        HiddenTypesDialog(
            types = prefs.hiddenEventTypes,
            onChange = { types -> store.update { it.copy(hiddenEventTypes = types) } },
            onDismiss = { editing = false },
        )
    }
}

/** The kinds of Matrix messages never shown: remove, add, or go back to Estuary's own list. */
@Composable
private fun HiddenTypesDialog(types: List<String>, onChange: (List<String>) -> Unit, onDismiss: () -> Unit) {
    val field = rememberTextFieldState()
    val typed = field.text.trim().toString()
    // A type has no spaces; the store keeps them in a set, one per entry.
    val valid = typed.isNotEmpty() && typed.none { it.isWhitespace() || it.isISOControl() } && typed !in types
    val add = {
        if (valid) {
            onChange((types + typed).sorted())
            field.clearText()
        }
    }
    SheetDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.prefs_hidden_types)) },
        text = {
            Column {
                Text(stringResource(Res.string.prefs_hidden_types_about), modifier = Modifier.padding(bottom = 8.dp))
                Column(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState())) {
                    types.forEach { type ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Text(
                                type,
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(onClick = { onChange(types - type) }) {
                                Icon(Icons.Default.Close, stringResource(Res.string.prefs_hidden_types_remove, type))
                            }
                        }
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                ) {
                    OutlinedTextField(
                        state = field,
                        label = { Text(stringResource(Res.string.prefs_hidden_types_add)) },
                        lineLimits = TextFieldLineLimits.SingleLine,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Uri,
                        ),
                        onKeyboardAction = { add() },
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = add, enabled = valid) {
                        Icon(Icons.Default.Add, stringResource(Res.string.prefs_hidden_types_add_action))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.prefs_hidden_types_done)) } },
        dismissButton = {
            TextButton(
                onClick = { onChange(AppPrefs.DEFAULT_HIDDEN_TYPES) },
                enabled = types.toSet() != AppPrefs.DEFAULT_HIDDEN_TYPES.toSet(),
            ) { Text(stringResource(Res.string.prefs_hidden_types_reset)) }
        },
    )
}
