package chat.estuary.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import chat.estuary.app.LocalApp
import chat.estuary.mcp.McpAction
import chat.estuary.resources.Res
import chat.estuary.resources.mcp_approval_allow
import chat.estuary.resources.mcp_approval_delete
import chat.estuary.resources.mcp_approval_deny
import chat.estuary.resources.mcp_approval_edit
import chat.estuary.resources.mcp_approval_new_text
import chat.estuary.resources.mcp_approval_send
import chat.estuary.resources.mcp_client_unknown
import chat.estuary.resources.mcp_title
import chat.estuary.ui.theme.EstuaryTheme
import org.jetbrains.compose.resources.stringResource

/**
 * An assistant asking to send (or edit, or delete) a message, when the user wants to be asked
 * (Settings › MCP server): a small window over the others, whether or not Estuary's own is
 * open, with the message and Allow / Don't allow. Closing it is a no.
 */
@Composable
internal fun McpApprovalWindow(app: DesktopApp, icon: Painter) {
    val approval by app.mcp.approval.collectAsState()
    val asked = approval ?: return
    Window(
        onCloseRequest = { asked.answer(false) },
        state = rememberWindowState(size = DpSize(440.dp, 360.dp), position = WindowPosition(Alignment.Center)),
        title = stringResource(Res.string.mcp_title),
        icon = icon,
        alwaysOnTop = true,
        resizable = false,
    ) {
        LaunchedEffect(asked) { window.toFront() }
        CompositionLocalProvider(LocalApp provides app) {
            EstuaryTheme {
                WindowFrameColors()
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface, contentColor = MaterialTheme.colorScheme.onSurface) {
                    Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        val who = asked.client ?: stringResource(Res.string.mcp_client_unknown)
                        Text(
                            stringResource(
                                when (asked.action) {
                                    McpAction.Send -> Res.string.mcp_approval_send
                                    McpAction.Edit -> Res.string.mcp_approval_edit
                                    McpAction.Delete -> Res.string.mcp_approval_delete
                                },
                                who,
                                asked.chat,
                            ),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        asked.text?.let { text ->
                            if (asked.action == McpAction.Edit) Text(stringResource(Res.string.mcp_approval_new_text), style = MaterialTheme.typography.labelLarge)
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 180.dp),
                            ) {
                                Text(text, Modifier.verticalScroll(rememberScrollState()).padding(12.dp), style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                        Spacer(Modifier.weight(1f, fill = false))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.align(Alignment.End)) {
                            OutlinedButton(onClick = { asked.answer(false) }) { Text(stringResource(Res.string.mcp_approval_deny)) }
                            Button(onClick = { asked.answer(true) }) { Text(stringResource(Res.string.mcp_approval_allow)) }
                        }
                    }
                }
            }
        }
    }
}
