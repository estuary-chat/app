package chat.estuary.ui.reports

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.estuary.app.AppServices
import chat.estuary.app.LocalApp
import chat.estuary.core.CoreException
import chat.estuary.core.CoreState
import chat.estuary.core.NetworkKind
import chat.estuary.core.userMessage
import chat.estuary.notifications.ChatTarget
import chat.estuary.platform.rememberDocumentCreator
import chat.estuary.platform.toast
import chat.estuary.platform.writeText
import chat.estuary.reports.ProblemReport
import chat.estuary.reports.ReportAddress
import chat.estuary.reports.ReportKind
import chat.estuary.resources.*
import chat.estuary.ui.common.SheetDialog
import chat.estuary.ui.timeline.Drafts
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/**
 * After a failure, at the next start: whether to report it. Asked once; [onReport] opens the report
 * with what the app noted about it.
 */
@Composable
fun CrashPrompt(onReport: (crash: String) -> Unit) {
    val crashes = LocalApp.current.crashes
    val crash = crashes.pending.collectAsState().value ?: return
    SheetDialog(
        onDismissRequest = crashes::answered,
        title = { Text(stringResource(Res.string.crash_title)) },
        text = { Text(stringResource(Res.string.crash_text)) },
        dismissButton = { TextButton(onClick = crashes::answered) { Text(stringResource(Res.string.crash_no)) } },
        confirmButton = {
            Button(onClick = {
                crashes.answered()
                onReport(crash)
            }) { Text(stringResource(Res.string.crash_yes)) }
        },
    )
}

/**
 * Settings › About › Report a problem: a problem or an idea goes to a filled-in GitHub issue, a
 * security problem to an email or a Matrix chat. The user sees and sends each themselves; the app
 * sends nothing. [crash]: what it noted about a failure it offered to report.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReportScreen(crash: String?, onBack: () -> Unit) {
    val app = LocalApp.current
    var kind by rememberSaveable { mutableStateOf(ReportKind.Problem) }
    val crashTitle = stringResource(Res.string.report_crash_title)
    var title by rememberSaveable { mutableStateOf(if (crash != null) crashTitle else "") }
    var text by rememberSaveable { mutableStateOf("") }
    var logShown by rememberSaveable { mutableStateOf(false) }
    val report = ProblemReport(title, text, appLine(app), crash.takeIf { kind == ReportKind.Problem })
    if (logShown) LogSheet(crash, onDismiss = { logShown = false })

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.action_back)) } },
                title = { Text(stringResource(Res.string.report_title)) },
            )
        },
    ) { padding ->
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(padding).imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 8.dp),
        ) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ReportKind.entries.forEach { option ->
                    FilterChip(selected = kind == option, onClick = { kind = option }, label = { Text(kindName(option)) })
                }
            }
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                label = { Text(stringResource(Res.string.report_field_title)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text(stringResource(Res.string.report_field_text)) },
                supportingText = {
                    Text(
                        stringResource(
                            when (kind) {
                                ReportKind.Problem -> Res.string.report_hint_problem
                                ReportKind.Idea -> Res.string.report_hint_idea
                                ReportKind.Security -> Res.string.report_hint_security
                            },
                        ),
                    )
                },
                minLines = 5,
                modifier = Modifier.fillMaxWidth(),
            )
            Note(stringResource(Res.string.report_included, report.app))
            report.crash?.let { trace ->
                Note(stringResource(Res.string.report_included_crash))
                Trace(trace, maxHeight = 160)
            }
            if (kind == ReportKind.Security) {
                SecurityWays(report, enabled = title.isNotBlank())
            } else {
                Note(stringResource(Res.string.report_public))
                Button(
                    onClick = { app.platform.openInBrowser(report.issueUrl()) },
                    enabled = title.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(Res.string.report_open_github)) }
            }
            if (kind != ReportKind.Idea) {
                OutlinedButton(onClick = { logShown = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(Res.string.report_log))
                }
                Note(stringResource(Res.string.report_log_summary))
            }
        }
    }
}

/** An email, or a Matrix chat if the user has an account there: the message waits in it, unsent. */
@Composable
private fun SecurityWays(report: ProblemReport, enabled: Boolean) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val links = LocalUriHandler.current
    val state by app.core.state.collectAsStateWithLifecycle()
    val account = (state as? CoreState.Running)?.accounts?.firstOrNull { it.network == NetworkKind.MATRIX }
    var opening by remember { mutableStateOf(false) }
    Button(
        onClick = {
            // No email app: the address, to write to from elsewhere.
            if (runCatching { links.openUri(report.emailUrl()) }.isFailure) {
                app.platform.copyText(ReportAddress.EMAIL)
                app.platform.toast(Res.string.report_email_copied, ReportAddress.EMAIL, long = true)
            }
        },
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(Res.string.report_email)) }
    if (account != null) {
        OutlinedButton(
            onClick = {
                opening = true
                scope.launch {
                    try {
                        val direct = app.core.get().openDirectChat(account.id, ReportAddress.MATRIX)
                        app.drafts.set(Drafts.key(direct.chat), report.message())
                        app.requestOpenChat(ChatTarget(direct.chat, direct.name, direct.isDirect))
                    } catch (e: CoreException) {
                        app.platform.toast(e.userMessage(), long = true)
                    } finally {
                        opening = false
                    }
                }
            },
            enabled = enabled && !opening,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(Res.string.report_matrix)) }
        Note(stringResource(Res.string.report_matrix_summary, ReportAddress.MATRIX))
    }
}

/** What the log says, cleaned, to read before saving it. */
@Composable
private fun LogSheet(crash: String?, onDismiss: () -> Unit) {
    val app = LocalApp.current
    var failure by remember { mutableStateOf<String?>(null) }
    val log by produceState<String?>(null) {
        try {
            value = app.core.get().problemLog(crash)
        } catch (e: CoreException) {
            failure = e.userMessage()
        }
    }
    val scope = rememberCoroutineScope()
    val save = rememberDocumentCreator("text/plain") { uri ->
        val text = log
        if (uri != null && text != null) {
            scope.launch {
                val saved = runCatching {
                    val temp = app.platform.tempFile("report", "txt")
                    try {
                        writeText(temp, appLine(app) + "\n\n" + text)
                        app.platform.copyToUri(temp, uri)
                    } finally {
                        app.platform.deleteFile(temp)
                    }
                }.isSuccess
                app.platform.toast(if (saved) Res.string.report_log_saved else Res.string.media_save_failed)
                if (saved) onDismiss()
            }
        }
    }
    SheetDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.report_log)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(Res.string.report_log_text))
                val text = log
                when {
                    failure != null -> Text(failure.orEmpty(), color = MaterialTheme.colorScheme.error)
                    text == null -> CircularProgressIndicator()
                    text.isBlank() -> Text(stringResource(Res.string.report_log_empty))
                    else -> Trace(text, maxHeight = 360)
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.action_close)) } },
        confirmButton = {
            Button(onClick = { save("estuary-log.txt") }, enabled = !log.isNullOrBlank()) { Text(stringResource(Res.string.report_log_save)) }
        },
    )
}

@Composable
private fun Note(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Trace(text: String, maxHeight: Int) {
    SelectionContainer(Modifier.heightIn(max = maxHeight.dp).verticalScroll(rememberScrollState())) {
        Text(text, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp)
    }
}

@Composable
private fun kindName(kind: ReportKind): String = stringResource(
    when (kind) {
        ReportKind.Problem -> Res.string.report_kind_problem
        ReportKind.Idea -> Res.string.report_kind_idea
        ReportKind.Security -> Res.string.report_kind_security
    },
)

/** "Estuary 0.10.0, Android 17 (Motorola …), Matrix and WhatsApp": what every report says about the app. */
private fun appLine(app: AppServices): String {
    val networks = (app.core.state.value as? CoreState.Running)?.accounts.orEmpty().map { it.network }.distinct().map(::networkLabel)
    return (listOf("Estuary ${app.appVersion}", app.platform.systemName) + networks).joinToString(", ")
}

/** In English, as the project reads it. */
private fun networkLabel(network: NetworkKind): String = when (network) {
    NetworkKind.MATRIX -> "Matrix"
    NetworkKind.WHATS_APP -> "WhatsApp"
}
