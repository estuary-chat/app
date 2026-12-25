package chat.estuary.ui.settings

import androidx.compose.runtime.getValue
import chat.estuary.app.AppServices
import chat.estuary.app.LocalApp
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import androidx.compose.runtime.setValue
import chat.estuary.resources.*
import chat.estuary.ui.common.SheetDialog
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.estuary.ui.common.BrandMark
import chat.estuary.ui.updates.AboutUpdates
import chat.estuary.ui.updates.AboutWhatsNew
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BackScaffold(title: String, onBack: () -> Unit, content: @Composable (PaddingValues) -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.action_back)) } },
                title = { Text(title) },
            )
        },
        content = content,
    )
}

/** Estuary's privacy policy (also in its Google Play listing). */
const val PRIVACY_POLICY_URL = "https://estuary.devs.surf/privacy"

/** The app's version, what it keeps where, its privacy policy, and the open-source libraries it is built from. */
@Composable
fun AboutScreen(onBack: () -> Unit, onOpenLicenses: () -> Unit, onReport: () -> Unit) {
    val version = LocalApp.current.appVersion
    BackScaffold(stringResource(Res.string.about_title), onBack) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth().padding(24.dp)) {
                BrandMark()
                Text(stringResource(Res.string.app_name), style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(top = 12.dp))
                Text(stringResource(Res.string.about_version, version), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(
                stringResource(Res.string.about_privacy),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            Text(
                stringResource(Res.string.about_whatsapp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            AboutUpdates()
            AboutWhatsNew()
            ListItem(
                supportingContent = { Text(stringResource(Res.string.report_summary)) },
                modifier = Modifier.clickable(onClick = onReport),
            ) { Text(stringResource(Res.string.report_title)) }
            val links = LocalUriHandler.current
            ListItem(
                supportingContent = { Text(PRIVACY_POLICY_URL.removePrefix("https://")) },
                modifier = Modifier.clickable { links.openUri(PRIVACY_POLICY_URL) },
            ) { Text(stringResource(Res.string.about_privacy_policy)) }
            ListItem(
                supportingContent = { Text(stringResource(Res.string.licenses_summary)) },
                modifier = Modifier.clickable(onClick = onOpenLicenses),
            ) { Text(stringResource(Res.string.licenses_title)) }
        }
    }
}

private class Library(val name: String, val version: String, val license: String, val url: String, val texts: List<String>)

private class Notices(val libraries: List<Library>, val texts: Map<String, String>)

/** Reads the list made by tools/gen_licenses.py. */
private suspend fun loadNotices(app: AppServices): Notices? = withContext(Dispatchers.Default) {
    val json = Json.parseToJsonElement(app.openSourceNotices() ?: return@withContext null).jsonObject
    val texts = json["texts"]?.jsonObject.orEmpty().mapValues { it.value.jsonPrimitive.content }
    val libraries = json["libraries"]?.jsonArray.orEmpty().map { element ->
        val item = element.jsonObject
        Library(
            name = item["name"]?.jsonPrimitive?.content.orEmpty(),
            version = item["version"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            license = item["license"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            url = item["url"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            texts = item["texts"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content },
        )
    }
    Notices(libraries, texts)
}

/** Every open-source library in the app with its licence; tap one for the full text. */
@Composable
fun LicensesScreen(onBack: () -> Unit) {
    val app = LocalApp.current
    val notices by produceState<Notices?>(null) { value = runCatching { loadNotices(app) }.getOrNull() }
    var query by remember { mutableStateOf("") }
    var open by remember { mutableStateOf<Library?>(null) }
    BackScaffold(stringResource(Res.string.licenses_title), onBack) { padding ->
        val all = notices
        if (all == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return@BackScaffold
        }
        val shown = all.libraries.filter { query.isBlank() || it.name.contains(query.trim(), ignoreCase = true) }
        LazyColumn(contentPadding = padding) {
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text(stringResource(Res.string.licenses_search, all.libraries.size)) },
                    singleLine = true,
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            items(shown, key = { it.name + it.version }) { library ->
                ListItem(
                    supportingContent = { Text(library.license) },
                    modifier = Modifier.clickable { open = library },
                ) { Text(if (library.version.isEmpty()) library.name else "${library.name} ${library.version}") }
            }
        }
        open?.let { library ->
            SheetDialog(
                onDismissRequest = { open = null },
                title = { Text(library.name) },
                text = {
                    Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                        if (library.url.isNotEmpty()) Text(library.url, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        library.texts.mapNotNull { all.texts[it] }.forEach { text ->
                            Text(text, fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.padding(top = 12.dp))
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { open = null }) { Text(stringResource(Res.string.action_close)) } },
            )
        }
    }
}
