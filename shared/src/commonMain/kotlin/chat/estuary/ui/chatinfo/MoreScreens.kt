package chat.estuary.ui.chatinfo

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import chat.estuary.app.LocalApp
import chat.estuary.resources.*
import chat.estuary.ui.common.SheetDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.estuary.core.AccountPrefs
import chat.estuary.core.BlockedPerson
import chat.estuary.core.ChatRef
import chat.estuary.core.CoreException
import chat.estuary.core.GalleryItem
import chat.estuary.core.GalleryKind
import chat.estuary.core.MediaKind
import chat.estuary.core.MessageBody
import chat.estuary.core.NetworkKind
import chat.estuary.core.PrivacyChoice
import chat.estuary.core.PrivacyKey
import chat.estuary.core.PrivacySetting
import chat.estuary.core.StarredMessage
import chat.estuary.core.ThreadSummary
import chat.estuary.core.userMessage
import chat.estuary.ui.common.formatChatTimestamp
import chat.estuary.ui.common.messageBodyText
import chat.estuary.ui.media.LoadBadge
import chat.estuary.ui.media.MediaLoad
import chat.estuary.ui.media.PdfListPreview
import chat.estuary.ui.media.formatSize
import chat.estuary.ui.media.rememberTile
import chat.estuary.ui.timeline.PreviewPrefs
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SimpleScaffold(title: String, onBack: () -> Unit, snackbar: SnackbarHostState? = null, content: @Composable (PaddingValues) -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.action_back)) } },
                title = { Text(title) },
            )
        },
        snackbarHost = { snackbar?.let { SnackbarHost(it) } },
        content = content,
    )
}

@Composable
private fun Loading(padding: PaddingValues) {
    Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
}

@Composable
private fun Empty(text: String, padding: PaddingValues = PaddingValues()) {
    Box(Modifier.fillMaxWidth().padding(padding).padding(32.dp), contentAlignment = Alignment.Center) {
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// --- Media, links and docs ---------------------------------------------------------------

/** A chat's pictures and videos, files and links; tapping one shows it in the chat. */
@Composable
fun GalleryScreen(chat: ChatRef, onBack: () -> Unit, onJump: (String) -> Unit) {
    val app = LocalApp.current
    var tab by remember { mutableIntStateOf(0) }
    val kinds = listOf(GalleryKind.MEDIA, GalleryKind.FILES, GalleryKind.LINKS)
    SimpleScaffold(stringResource(Res.string.gallery_title), onBack) { padding ->
        Column(Modifier.padding(padding)) {
            PrimaryTabRow(selectedTabIndex = tab) {
                listOf(Res.string.gallery_media, Res.string.gallery_files, Res.string.gallery_links).forEachIndexed { i, label ->
                    Tab(selected = tab == i, onClick = { tab = i }, text = { Text(stringResource(label)) })
                }
            }
            val kind = kinds[tab]
            val items = remember(kind) { mutableStateListOf<GalleryItem>() }
            var next by remember(kind) { mutableStateOf<String?>(null) }
            var done by remember(kind) { mutableStateOf(false) }
            var loading by remember(kind) { mutableStateOf(false) }
            var error by remember(kind) { mutableStateOf<String?>(null) }
            val scope = rememberCoroutineScope()
            val loadMore: () -> Unit = {
                if (!loading && !done) {
                    loading = true
                    scope.launch {
                        try {
                            val page = app.core.get().chatGallery(chat, kind, next, 60u)
                            items += page.items.filter { new -> items.none { it.eventId == new.eventId } }
                            next = page.next
                            done = page.next == null
                        } catch (e: CoreException) {
                            error = e.userMessage()
                            done = true
                        } finally {
                            loading = false
                        }
                    }
                }
            }
            LaunchedEffect(kind) { loadMore() }
            LazyVerticalGrid(
                columns = if (kind == GalleryKind.MEDIA) GridCells.Adaptive(110.dp) else GridCells.Fixed(1),
                contentPadding = PaddingValues(4.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(items, key = { it.eventId }) { item ->
                    when (kind) {
                        GalleryKind.MEDIA -> MediaCell(item, chat.accountId) { onJump(item.eventId) }
                        else -> GalleryRow(item, kind, chat.accountId) { onJump(item.eventId) }
                    }
                }
                item(span = { GridItemSpan(maxLineSpan) }) {
                    when {
                        loading -> Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                        error != null && items.isEmpty() -> Empty(error!!)
                        done && items.isEmpty() -> Empty(stringResource(Res.string.gallery_empty))
                        !done -> TextButton(onClick = loadMore, modifier = Modifier.fillMaxWidth()) { Text(stringResource(Res.string.gallery_more)) }
                        else -> Unit
                    }
                }
            }
        }
    }
}

@Composable
private fun MediaCell(item: GalleryItem, accountId: String, onClick: () -> Unit) {
    val body = (item.body as? MessageBody.Media)
    val media = body?.media
    val video = body?.kind == MediaKind.VIDEO
    val handle = media?.let { rememberTile(accountId, it, video) }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .padding(2.dp)
            .aspectRatio(1f)
            .background(if (video) Color.Black else MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick),
    ) {
        val file = handle?.path
        when {
            file != null ->
                coil3.compose.AsyncImage(model = file, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            // A video without a preview: only its play icon.
            media == null || handle == null -> Unit
            // The photo itself can be big, or not downloaded by itself; and a failure can be retried.
            media.thumbnail == null || handle.state is MediaLoad.Failed -> LoadBadge(handle, media)
            else -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        }
        if (video) {
            Icon(Icons.Default.PlayArrow, null, tint = Color.White, modifier = Modifier.size(36.dp))
        }
    }
}

@Composable
private fun GalleryRow(item: GalleryItem, kind: GalleryKind, accountId: String, onClick: () -> Unit) {
    val media = (item.body as? MessageBody.Media)?.media
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp)) {
        if (kind == GalleryKind.FILES) PdfListPreview(accountId, media)
        val title = if (kind == GalleryKind.FILES) media?.filename ?: messageBodyText(item.body) else messageBodyText(item.body)
        Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
        val details = listOfNotNull(
            if (item.isOwn) stringResource(Res.string.timeline_you) else item.senderName,
            formatChatTimestamp(item.timestampMs),
            if (kind == GalleryKind.FILES) formatSize(media?.size) else null,
        )
        Text(details.joinToString(" · "), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// --- Starred messages --------------------------------------------------------------------

/** Starred messages of one chat, or of all chats (`chat` `null`). */
@Composable
fun StarredScreen(chat: ChatRef?, onBack: () -> Unit, onOpen: (StarredMessage) -> Unit) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var messages by remember { mutableStateOf<List<StarredMessage>?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(reload) {
        messages = try {
            app.core.get().starredMessages(chat)
        } catch (_: CoreException) {
            emptyList()
        }
    }
    SimpleScaffold(stringResource(Res.string.starred_title), onBack) { padding ->
        val list = messages
        when {
            list == null -> Loading(padding)
            list.isEmpty() -> Empty(stringResource(Res.string.starred_empty), padding)
            else -> LazyColumn(contentPadding = padding) {
                items(list, key = { "${it.chat.accountId}/${it.chat.id}/${it.eventId}" }) { message ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable { onOpen(message) }.padding(start = 16.dp, top = 8.dp, bottom = 8.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            val who = if (message.isOwn) stringResource(Res.string.timeline_you) else message.senderName.orEmpty()
                            val where = if (chat == null) message.chatName else null
                            Text(
                                listOfNotNull(who.takeIf { it.isNotEmpty() }, where).joinToString(" · "),
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                            )
                            Text(messageBodyText(message.body), style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
                            Text(formatChatTimestamp(message.timestampMs), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(onClick = {
                            scope.launch {
                                val _ = runCatching { app.core.get().unstarMessage(message.chat, message.eventId) }
                                reload++
                            }
                        }) { Icon(Icons.Default.Star, stringResource(Res.string.message_unstar), tint = MaterialTheme.colorScheme.primary) }
                    }
                }
            }
        }
    }
}

// --- Threads -----------------------------------------------------------------------------

/** A Matrix room's threads, most recently active first. */
@Composable
fun ThreadsScreen(chat: ChatRef, onBack: () -> Unit, onOpenThread: (String) -> Unit) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val threads = remember { mutableStateListOf<ThreadSummary>() }
    var next by remember { mutableStateOf<String?>(null) }
    var done by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val loadMore: () -> Unit = {
        if (!loading && !done) {
            loading = true
            scope.launch {
                try {
                    val page = app.core.get().threadList(chat, next)
                    threads += page.threads.filter { new -> threads.none { it.rootEventId == new.rootEventId } }
                    next = page.next
                    done = page.next == null
                } catch (e: CoreException) {
                    error = e.userMessage()
                    done = true
                } finally {
                    loading = false
                }
            }
        }
    }
    LaunchedEffect(Unit) { loadMore() }
    SimpleScaffold(stringResource(Res.string.threads_title), onBack) { padding ->
        LazyColumn(contentPadding = padding) {
            items(threads, key = { it.rootEventId }) { thread ->
                Column(Modifier.fillMaxWidth().clickable { onOpenThread(thread.rootEventId) }.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Text(thread.rootSenderName ?: "", style = MaterialTheme.typography.labelLarge, maxLines = 1)
                    Text(
                        thread.rootBody?.let { messageBodyText(it) } ?: stringResource(Res.string.threads_unreadable),
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val count = thread.replyCount.toInt()
                    val latest = listOfNotNull(thread.latestSenderName, thread.latestBody?.let { messageBodyText(it) }).joinToString(": ")
                    Text(
                        listOfNotNull(
                            pluralStringResource(Res.plurals.threads_replies, count, count),
                            thread.latestMs?.let { formatChatTimestamp(it) },
                            latest.takeIf { it.isNotEmpty() },
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            item {
                when {
                    loading -> Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    error != null && threads.isEmpty() -> Empty(error!!)
                    done && threads.isEmpty() -> Empty(stringResource(Res.string.threads_empty))
                    !done -> TextButton(onClick = loadMore, modifier = Modifier.fillMaxWidth()) { Text(stringResource(Res.string.gallery_more)) }
                    else -> Unit
                }
            }
        }
    }
}

// --- Privacy -----------------------------------------------------------------------------

/**
 * One account's privacy: read receipts and typing; WhatsApp's who-sees-what settings; link
 * previews in encrypted Matrix rooms; and the people blocked.
 */
@Composable
fun PrivacyScreen(accountId: String, network: NetworkKind, onBack: () -> Unit) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var prefs by remember { mutableStateOf<AccountPrefs?>(null) }
    var settings by remember { mutableStateOf<List<PrivacySetting>>(emptyList()) }
    var blocked by remember { mutableStateOf<List<BlockedPerson>?>(null) }
    var choosing by remember { mutableStateOf<PrivacySetting?>(null) }
    var previews by remember { mutableStateOf(PreviewPrefs.inEncrypted(app)) }
    // WhatsApp: the timer new chats start with (seconds; 0 = off), and its dialog.
    var defaultTimer by remember { mutableStateOf<UInt?>(null) }
    var choosingTimer by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(reload) {
        val core = app.core.get()
        try {
            prefs = core.accountPrefs(accountId)
            if (network == NetworkKind.WHATS_APP) {
                settings = core.privacySettings(accountId)
                defaultTimer = runCatching { core.whatsappDefaultTimer(accountId) }.getOrNull()
            }
            blocked = core.blockedPeople(accountId)
        } catch (e: CoreException) {
            snackbar.showSnackbar(e.userMessage())
            if (blocked == null) blocked = emptyList()
        }
    }
    fun run(action: suspend () -> Unit) {
        scope.launch {
            try {
                action()
            } catch (e: CoreException) {
                snackbar.showSnackbar(e.userMessage())
            }
            reload++
        }
    }
    SimpleScaffold(stringResource(Res.string.privacy_title), onBack, snackbar) { padding ->
        LazyColumn(contentPadding = padding) {
            item {
                Card(stringResource(Res.string.privacy_section_activity)) {
                    val current = prefs
                    SwitchRow(
                        stringResource(Res.string.privacy_read_receipts),
                        stringResource(if (network == NetworkKind.MATRIX) Res.string.privacy_read_receipts_matrix else Res.string.privacy_read_receipts_wa),
                        current?.sendReadReceipts ?: true,
                        current != null,
                    ) { on -> current?.let { run { app.core.get().setAccountPrefs(accountId, it.copy(sendReadReceipts = on)) } } }
                    SwitchRow(
                        stringResource(Res.string.privacy_typing),
                        stringResource(Res.string.privacy_typing_hint),
                        current?.sendTyping ?: true,
                        current != null,
                    ) { on -> current?.let { run { app.core.get().setAccountPrefs(accountId, it.copy(sendTyping = on)) } } }
                    if (network == NetworkKind.MATRIX) {
                        SwitchRow(
                            stringResource(Res.string.privacy_previews_encrypted),
                            stringResource(Res.string.privacy_previews_encrypted_hint),
                            previews,
                            true,
                        ) { on ->
                            PreviewPrefs.setInEncrypted(app, on)
                            previews = on
                        }
                    }
                }
            }
            val visible = settings.filter { it.key != PrivacyKey.READ_RECEIPTS }
            if (visible.isNotEmpty()) {
                item {
                    Card(stringResource(Res.string.privacy_section_who)) {
                        visible.forEach { setting ->
                            InfoRow(title = privacyKeyLabel(setting.key), subtitle = privacyChoiceLabel(setting.value)) { choosing = setting }
                        }
                    }
                }
            }
            if (network == NetworkKind.WHATS_APP && defaultTimer != null) {
                item {
                    Card(stringResource(Res.string.ci_disappearing)) {
                        InfoRow(
                            title = stringResource(Res.string.privacy_default_timer),
                            subtitle = timerLabel(defaultTimer ?: 0u),
                        ) { choosingTimer = true }
                    }
                }
            }
            item {
                Card(stringResource(Res.string.privacy_section_blocked)) {
                    val list = blocked
                    when {
                        list == null -> Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                        list.isEmpty() -> Text(
                            stringResource(Res.string.privacy_blocked_none),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                        else -> list.forEach { person ->
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp)) {
                                Column(Modifier.weight(1f)) {
                                    Text(person.name ?: person.userId, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
                                    if (person.name != null) {
                                        Text(person.userId, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                    }
                                }
                                TextButton(onClick = { run { app.core.get().block(accountId, person.userId, false) } }) {
                                    Text(stringResource(Res.string.ci_unblock))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (choosingTimer) {
        val values = listOf(0u, 86_400u, 604_800u, 7_776_000u)
        ChoiceDialog(
            title = stringResource(Res.string.privacy_default_timer),
            options = values.map { timerLabel(it) },
            selected = values.indexOf(defaultTimer ?: 0u).coerceAtLeast(0),
            onDismiss = { choosingTimer = false },
        ) { i ->
            choosingTimer = false
            run { app.core.get().setWhatsappDefaultTimer(accountId, values[i]) }
        }
    }
    choosing?.let { setting ->
        SheetDialog(
            onDismissRequest = { choosing = null },
            title = { Text(privacyKeyLabel(setting.key)) },
            text = {
                Column {
                    setting.options.forEach { option ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectable(selected = option == setting.value) {
                                    choosing = null
                                    run { app.core.get().setPrivacy(accountId, setting.key, option) }
                                }
                                .padding(vertical = 4.dp),
                        ) {
                            RadioButton(selected = option == setting.value, onClick = null)
                            Spacer(Modifier.width(8.dp))
                            Text(privacyChoiceLabel(option))
                        }
                    }
                    if (setting.options.contains(PrivacyChoice.CONTACTS_EXCEPT)) {
                        Text(
                            stringResource(Res.string.privacy_except_hint),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { choosing = null }) { Text(stringResource(Res.string.action_cancel)) } },
        )
    }
}

@Composable
private fun privacyKeyLabel(key: PrivacyKey): String = stringResource(
    when (key) {
        PrivacyKey.LAST_SEEN -> Res.string.privacy_last_seen
        PrivacyKey.ONLINE -> Res.string.privacy_online
        PrivacyKey.PROFILE_PHOTO -> Res.string.privacy_photo
        PrivacyKey.ABOUT -> Res.string.privacy_about
        PrivacyKey.GROUPS -> Res.string.privacy_groups
        PrivacyKey.READ_RECEIPTS -> Res.string.privacy_read_receipts
        PrivacyKey.CALLS -> Res.string.privacy_calls
    },
)

@Composable
private fun privacyChoiceLabel(choice: PrivacyChoice): String = stringResource(
    when (choice) {
        PrivacyChoice.EVERYONE -> Res.string.privacy_everyone
        PrivacyChoice.CONTACTS -> Res.string.privacy_contacts
        PrivacyChoice.CONTACTS_EXCEPT -> Res.string.privacy_contacts_except
        PrivacyChoice.NOBODY -> Res.string.privacy_nobody
        PrivacyChoice.MATCH_LAST_SEEN -> Res.string.privacy_match_last_seen
        PrivacyChoice.KNOWN -> Res.string.privacy_known
        PrivacyChoice.ON -> Res.string.privacy_on
        PrivacyChoice.OFF -> Res.string.privacy_off
        PrivacyChoice.UNKNOWN -> Res.string.privacy_unknown
    },
)

/** "Off", "24 hours", "7 days" or "90 days" for a disappearing-messages timer in seconds. */
@Composable
private fun timerLabel(seconds: UInt): String = stringResource(
    when {
        seconds == 0u -> Res.string.ci_disappearing_off
        seconds <= 86_400u -> Res.string.ci_disappearing_24h
        seconds <= 604_800u -> Res.string.ci_disappearing_7d
        else -> Res.string.ci_disappearing_90d
    },
)
