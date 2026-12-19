package chat.estuary.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import chat.estuary.app.LocalApp
import chat.estuary.core.CoreState
import chat.estuary.mcp.ClaudeDesktopBundle
import chat.estuary.mcp.ClaudePlugin
import chat.estuary.mcp.McpActivity
import chat.estuary.platform.rememberDocumentCreator
import androidx.compose.material3.Button
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import chat.estuary.mcp.McpConnection
import chat.estuary.mcp.McpHost
import chat.estuary.mcp.McpPermission
import chat.estuary.mcp.McpStatus
import chat.estuary.platform.localDayTimeText
import chat.estuary.resources.*
import chat.estuary.ui.common.SheetDialog
import chat.estuary.ui.common.UiText
import chat.estuary.ui.common.accountName
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/**
 * Settings › MCP server: lets AI apps (Claude Code, Claude Desktop, anything that speaks MCP) use
 * Estuary from this computer. Off until turned on; what they may do is chosen under Advanced.
 * Only where the app has a server ([chat.estuary.app.AppServices.mcp]).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun McpScreen(onBack: () -> Unit) {
    val app = LocalApp.current
    val mcp = app.mcp ?: return
    val settings by mcp.settings.settings.collectAsState()
    val status by mcp.status.collectAsState()
    val activity by mcp.activity.collectAsState()
    var advanced by rememberSaveable { mutableStateOf(false) }
    var askNewToken by remember { mutableStateOf(false) }
    var editPort by remember { mutableStateOf(false) }
    // Read when shown (made on first use), again after a new one.
    var tokenVersion by remember { mutableIntStateOf(0) }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.action_back)) } },
                title = { Text(stringResource(Res.string.mcp_title)) },
            )
        },
    ) { padding ->
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Text(stringResource(Res.string.mcp_intro), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 8.dp))
            SettingsCard {
                SwitchRow(
                    title = stringResource(Res.string.mcp_enable),
                    summary = when (val now = status) {
                        is McpStatus.Running -> stringResource(Res.string.mcp_status_running, now.url)
                        is McpStatus.Failed -> stringResource(Res.string.mcp_status_failed, now.reason)
                        McpStatus.Off -> stringResource(Res.string.mcp_enable_summary)
                    },
                    checked = settings.enabled,
                    onChange = { on -> mcp.settings.update { it.copy(enabled = on) } },
                )
            }
            Text(
                stringResource(Res.string.mcp_locked_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 8.dp),
            )

            if (settings.enabled) {
                val token = remember(tokenVersion) { mcp.token() }
                TokenSection(token, onNew = { askNewToken = true })
                ConnectSection(mcp, mcp.connection(), token)
            }

            // Advanced: what assistants may do, and where.
            ListItem(
                headlineContent = { Text(stringResource(Res.string.mcp_section_advanced), style = MaterialTheme.typography.titleSmall) },
                trailingContent = { Icon(if (advanced) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, contentDescription = null) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable { advanced = !advanced },
            )
            if (advanced) {
                SectionTitle(stringResource(Res.string.mcp_permissions))
                SettingsCard {
                    McpPermission.entries.forEachIndexed { index, permission ->
                        if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                        val (title, summary) = permissionLabels(permission)
                        CheckRow(stringResource(title), stringResource(summary), permission in settings.permissions) { on ->
                            mcp.settings.update { it.copy(permissions = if (on) it.permissions + permission else it.permissions - permission) }
                        }
                    }
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                    SwitchRow(
                        title = stringResource(Res.string.mcp_confirm_sends),
                        summary = stringResource(Res.string.mcp_confirm_sends_summary),
                        checked = settings.confirmSends,
                        onChange = { on -> mcp.settings.update { it.copy(confirmSends = on) } },
                    )
                }
                Text(
                    stringResource(Res.string.mcp_permissions_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
                AccountsSection(mcp)
                SettingsCard {
                    ListItem(
                        headlineContent = { Text(stringResource(Res.string.mcp_port)) },
                        supportingContent = { Text(stringResource(Res.string.mcp_port_summary, settings.port)) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.clickable { editPort = true },
                    )
                }
            }

            SectionTitle(stringResource(Res.string.mcp_section_activity))
            SettingsCard {
                if (activity.isEmpty()) {
                    Text(
                        stringResource(Res.string.mcp_activity_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(16.dp),
                    )
                }
                activity.forEach { entry -> ActivityRow(entry) }
            }
            Spacer(Modifier.height(16.dp))
        }
    }

    if (askNewToken) {
        SheetDialog(
            onDismissRequest = { askNewToken = false },
            title = { Text(stringResource(Res.string.mcp_token_new_title)) },
            text = { Text(stringResource(Res.string.mcp_token_new_text)) },
            confirmButton = {
                TextButton(onClick = {
                    askNewToken = false
                    mcp.newToken()
                    tokenVersion++
                }) { Text(stringResource(Res.string.mcp_token_new_confirm)) }
            },
            dismissButton = { TextButton(onClick = { askNewToken = false }) { Text(stringResource(Res.string.action_cancel)) } },
        )
    }
    if (editPort) {
        var text by remember { mutableStateOf(settings.port.toString()) }
        val port = text.toIntOrNull()?.takeIf { it in 1024..65535 }
        SheetDialog(
            onDismissRequest = { editPort = false },
            title = { Text(stringResource(Res.string.mcp_port)) },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { new -> text = new.filter(Char::isDigit).take(5) },
                    singleLine = true,
                    isError = port == null,
                    supportingText = { Text(stringResource(Res.string.mcp_port_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            },
            confirmButton = {
                TextButton(enabled = port != null, onClick = {
                    editPort = false
                    port?.let { chosen -> mcp.settings.update { it.copy(port = chosen) } }
                }) { Text(stringResource(Res.string.mcp_port_save)) }
            },
            dismissButton = { TextButton(onClick = { editPort = false }) { Text(stringResource(Res.string.action_cancel)) } },
        )
    }
}

@Composable
private fun TokenSection(token: String, onNew: () -> Unit) {
    val app = LocalApp.current
    val copied = stringResource(Res.string.mcp_copied)
    var shown by remember { mutableStateOf(false) }
    SectionTitle(stringResource(Res.string.mcp_section_token))
    SettingsCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(Res.string.mcp_token_summary), style = MaterialTheme.typography.bodyMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Code(if (shown) token else "•".repeat(24), Modifier.weight(1f))
                TextButton(onClick = { shown = !shown }) {
                    Text(stringResource(if (shown) Res.string.mcp_token_hide else Res.string.mcp_token_show))
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    app.platform.copyText(token, "Estuary MCP token", sensitive = true)
                    app.platform.toast(UiText.Plain(copied))
                }) { Text(stringResource(Res.string.mcp_token_copy)) }
                TextButton(onClick = onNew) { Text(stringResource(Res.string.mcp_token_new)) }
            }
        }
    }
}

@Composable
private fun ConnectSection(mcp: McpHost, connection: McpConnection, token: String) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val saved = stringResource(Res.string.mcp_claude_desktop_saved)
    // The bundle written for "Save the file", while its dialog is open.
    var bundle by remember { mutableStateOf<String?>(null) }
    val save = rememberDocumentCreator(ClaudeDesktopBundle.MIME_TYPE) { uri ->
        val path = bundle ?: return@rememberDocumentCreator
        bundle = null
        if (uri != null) {
            scope.launch {
                app.platform.copyToUri(path, uri)
                app.platform.toast(UiText.Plain(saved))
            }
        }
    }
    var manual by rememberSaveable { mutableStateOf(false) }
    SectionTitle(stringResource(Res.string.mcp_section_connect))
    SettingsCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // Claude Desktop: Estuary as one of its extensions, dragged onto its Extensions page
            // (Claude Desktop from the Microsoft Store doesn't open .mcpb files).
            Text(stringResource(Res.string.mcp_connect_claude_desktop_bundle), style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    // Picked out in the file manager, to drag from there.
                    scope.launch { app.platform.shareFile(mcp.claudeDesktopBundle(), ClaudeDesktopBundle.MIME_TYPE) }
                }) { Text(stringResource(Res.string.mcp_claude_desktop_show)) }
                OutlinedButton(onClick = {
                    scope.launch {
                        bundle = mcp.claudeDesktopBundle()
                        save(ClaudeDesktopBundle.FILE_NAME)
                    }
                }) { Text(stringResource(Res.string.mcp_claude_desktop_save)) }
            }
            Text(
                stringResource(Res.string.mcp_claude_desktop_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            // Cowork (and Claude Code): a plugin, uploaded in Claude.
            Text(stringResource(Res.string.mcp_connect_cowork), style = MaterialTheme.typography.bodyMedium)
            if (connection.launcher != null) {
                OutlinedButton(onClick = {
                    scope.launch { mcp.claudePlugin()?.let { app.platform.shareFile(it, ClaudePlugin.MIME_TYPE) } }
                }) { Text(stringResource(Res.string.mcp_cowork_show)) }
                Text(
                    stringResource(Res.string.mcp_cowork_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    stringResource(Res.string.mcp_cowork_missing),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            Text(stringResource(Res.string.mcp_connect_claude_code), style = MaterialTheme.typography.bodyMedium)
            CopyableCode(
                shown = claudeCodeCommand(connection.url, "<token>"),
                copied = claudeCodeCommand(connection.url, token),
            )
            Text(stringResource(Res.string.mcp_connect_other, connection.url), style = MaterialTheme.typography.bodyMedium)
            Text(
                stringResource(Res.string.mcp_connect_web),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // Claude Desktop by hand (its config file), for those who'd rather.
            connection.launcher?.let { launcher ->
                TextButton(onClick = { manual = !manual }) {
                    Text(stringResource(if (manual) Res.string.mcp_claude_desktop_manual_hide else Res.string.mcp_claude_desktop_manual))
                }
                if (manual) {
                    Text(stringResource(Res.string.mcp_connect_claude_desktop), style = MaterialTheme.typography.bodyMedium)
                    val config = claudeDesktopConfig(launcher)
                    CopyableCode(shown = config, copied = config)
                }
            }
        }
    }
}

@Composable
private fun AccountsSection(mcp: McpHost) {
    val app = LocalApp.current
    val settings by mcp.settings.settings.collectAsState()
    val accounts by remember(app) { app.core.state.map { (it as? CoreState.Running)?.accounts.orEmpty() } }
        .collectAsState(emptyList())
    if (accounts.isEmpty()) return
    SectionTitle(stringResource(Res.string.mcp_accounts))
    SettingsCard {
        val all = settings.accounts.isEmpty()
        CheckRow(
            stringResource(Res.string.mcp_accounts_all),
            if (all) "" else stringResource(Res.string.mcp_accounts_some, accounts.count { it.id in settings.accounts }, accounts.size),
            all,
        ) { on -> mcp.settings.update { it.copy(accounts = if (on) emptySet() else accounts.mapTo(HashSet()) { a -> a.id }) } }
        accounts.forEach { account ->
            HorizontalDivider(Modifier.padding(horizontal = 16.dp))
            CheckRow(accountName(account), account.userId, all || account.id in settings.accounts) { on ->
                mcp.settings.update {
                    val chosen = if (it.accounts.isEmpty()) accounts.mapTo(HashSet()) { a -> a.id } else it.accounts.toHashSet()
                    if (on) chosen += account.id else chosen -= account.id
                    // Every account again: "all", which takes in accounts added later.
                    it.copy(accounts = if (accounts.all { a -> a.id in chosen }) emptySet() else chosen)
                }
            }
        }
    }
}

@Composable
private fun ActivityRow(entry: McpActivity) {
    val who = entry.client ?: stringResource(Res.string.mcp_client_unknown)
    val outcome = when (entry.outcome) {
        McpActivity.Outcome.Done -> null
        McpActivity.Outcome.Denied -> stringResource(Res.string.mcp_activity_denied)
        McpActivity.Outcome.Failed -> stringResource(Res.string.mcp_activity_failed)
    }
    ListItem(
        headlineContent = { Text(listOfNotNull(entry.tool, entry.chat).joinToString(" · ")) },
        supportingContent = { Text(listOfNotNull(who, localDayTimeText(entry.atMs), outcome).joinToString(" · ")) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

@Composable
private fun CheckRow(title: String, summary: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = if (summary.isEmpty()) null else { { Text(summary) } },
        trailingContent = { Checkbox(checked = checked, onCheckedChange = onChange) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable { onChange(!checked) },
    )
}

/** A command or a config to copy: [shown] (the token left out), [copied] (with it). */
@Composable
private fun CopyableCode(shown: String, copied: String) {
    val app = LocalApp.current
    val done = stringResource(Res.string.mcp_copied)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Code(shown, Modifier.fillMaxWidth())
        OutlinedButton(onClick = {
            app.platform.copyText(copied, "Estuary MCP", sensitive = copied != shown)
            app.platform.toast(UiText.Plain(done))
        }) { Text(stringResource(Res.string.mcp_copy)) }
    }
}

@Composable
private fun Code(text: String, modifier: Modifier = Modifier) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHighest, shape = RoundedCornerShape(8.dp), modifier = modifier) {
        SelectionContainer {
            Text(text, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(12.dp))
        }
    }
}

private fun permissionLabels(permission: McpPermission): Pair<StringResource, StringResource> = when (permission) {
    McpPermission.ReadChats -> Res.string.mcp_perm_read_chats to Res.string.mcp_perm_read_chats_summary
    McpPermission.ReadMessages -> Res.string.mcp_perm_read_messages to Res.string.mcp_perm_read_messages_summary
    McpPermission.ReadPeople -> Res.string.mcp_perm_read_people to Res.string.mcp_perm_read_people_summary
    McpPermission.SendMessages -> Res.string.mcp_perm_send_messages to Res.string.mcp_perm_send_messages_summary
    McpPermission.React -> Res.string.mcp_perm_react to Res.string.mcp_perm_react_summary
    McpPermission.MarkRead -> Res.string.mcp_perm_mark_read to Res.string.mcp_perm_mark_read_summary
    McpPermission.ManageChats -> Res.string.mcp_perm_manage_chats to Res.string.mcp_perm_manage_chats_summary
    McpPermission.EditMessages -> Res.string.mcp_perm_edit_messages to Res.string.mcp_perm_edit_messages_summary
}

/** Claude Code's command for an HTTP server, for every project (`--scope user`). */
private fun claudeCodeCommand(url: String, token: String) =
    "claude mcp add --scope user --transport http estuary $url --header \"Authorization: Bearer $token\""

/** Claude Desktop's `mcpServers` entry: it runs the app with `--mcp` (no token: the app reads its own). */
private fun claudeDesktopConfig(launcher: String): String = prettyJson.encodeToString(
    kotlinx.serialization.json.JsonObject.serializer(),
    buildJsonObject {
        putJsonObject("mcpServers") {
            putJsonObject("estuary") {
                put("command", launcher)
                putJsonArray("args") { add(JsonPrimitive("--mcp")) }
            }
        }
    },
)

private val prettyJson = Json { prettyPrint = true }
