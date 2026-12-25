package chat.estuary.ui.search

import chat.estuary.app.AppServices
import chat.estuary.app.LocalApp
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import chat.estuary.platform.toast
import chat.estuary.resources.*
import chat.estuary.ui.inbox.rememberPinWithLimit
import chat.estuary.privacy.ChatLock
import androidx.compose.runtime.collectAsState
import chat.estuary.ui.common.chatNameStyle
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.border
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import chat.estuary.core.ChatRef
import chat.estuary.core.ChatSummary
import chat.estuary.core.CoreException
import chat.estuary.core.CoreHolder
import chat.estuary.core.InboxQuery
import chat.estuary.core.MessageSearchHit
import chat.estuary.core.SpaceSummary
import chat.estuary.core.inboxFlow
import chat.estuary.core.userMessage
import chat.estuary.ui.common.InitialsAvatar
import chat.estuary.ui.common.LoadMoreEffect
import chat.estuary.ui.common.coreViewModel
import chat.estuary.ui.common.formatChatTimestamp
import chat.estuary.ui.inbox.ChatOptionsSheet
import chat.estuary.ui.inbox.ChatRow
import chat.estuary.ui.inbox.SwipeActionsRow
import chat.estuary.ui.inbox.availableFor
import chat.estuary.ui.inbox.runSwipeAction
import chat.estuary.core.EstuaryCore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import chat.estuary.ui.inbox.EmptyState
import chat.estuary.ui.inbox.SectionHeader
import chat.estuary.ui.inbox.rememberChatSpaces
import chat.estuary.ui.inbox.spaceOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/** Message results for one query, newest first. */
data class MessageResults(
    val query: String = "",
    val hits: List<MessageSearchHit> = emptyList(),
    /** Where the next (older) page starts; `null` when there are no more. */
    val nextBeforeMs: ULong? = null,
    val loading: Boolean = false,
    val error: String? = null,
)

/**
 * Search across all accounts: chats by name or number (live, from the inbox index) and messages
 * by their words (from each account's message index, a page at a time).
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class SearchViewModel(private val holder: CoreHolder) : ViewModel() {

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val settledQuery = _query.map { it.trim() }.debounce(250).distinctUntilChanged()

    val chats: StateFlow<List<ChatSummary>> = settledQuery
        .flatMapLatest { query ->
            if (query.isEmpty()) {
                flowOf(emptyList())
            } else {
                flow { emitAll(holder.get().inboxFlow(InboxQuery(name = query), CHAT_RESULTS).map { it.chats }) }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _messages = MutableStateFlow(MessageResults())
    val messages: StateFlow<MessageResults> = _messages.asStateFlow()

    private var moreJob: Job? = null

    init {
        viewModelScope.launch {
            // The latest one only: a slow search for a word since changed is dropped, not waited for.
            settledQuery.collectLatest { query ->
                moreJob?.cancel()
                if (query.isEmpty()) {
                    _messages.value = MessageResults()
                    return@collectLatest
                }
                _messages.value = MessageResults(query = query, loading = true)
                _messages.value = try {
                    val page = holder.get().searchMessages(query, null, MESSAGE_PAGE.toUInt())
                    MessageResults(query, page.hits, page.nextBeforeMs)
                } catch (e: CoreException) {
                    MessageResults(query, error = e.userMessage())
                }
            }
        }
    }

    fun setQuery(value: String) {
        _query.value = value
    }

    /** The tab's last opening seen by [opened]. */
    private var opening = -1

    /**
     * The Search tab was opened (its [opening]-th time): a new opening starts with an empty box,
     * while coming back to the same one (from a chat opened from the results) keeps the search.
     */
    fun opened(opening: Int) {
        if (opening == this.opening) return
        this.opening = opening
        setQuery("")
    }

    /** Loads the next page of message results. */
    fun loadMoreMessages() {
        val current = _messages.value
        val before = current.nextBeforeMs ?: return
        if (current.loading) return
        _messages.value = current.copy(loading = true)
        moreJob = viewModelScope.launch {
            try {
                val page = holder.get().searchMessages(current.query, before, MESSAGE_PAGE.toUInt())
                _messages.update {
                    if (it.query != current.query) it
                    else it.copy(hits = it.hits + page.hits, nextBeforeMs = page.nextBeforeMs, loading = false)
                }
            } catch (e: CoreException) {
                _messages.update { if (it.query != current.query) it else it.copy(loading = false, error = e.userMessage()) }
            }
        }
    }

    private companion object {
        const val CHAT_RESULTS = 20
        const val MESSAGE_PAGE = 40
    }
}

@Composable
fun SearchTab(
    selectedChat: ChatRef?,
    onOpenChat: (ChatSummary) -> Unit,
    bottomClearance: Dp,
    modifier: Modifier = Modifier,
    /** A chat's info, from tapping its avatar. */
    onOpenChatInfo: ((ChatRef) -> Unit)? = null,
    /** How many times the tab has been switched to: each time starts a new search. */
    opening: Int = 0,
) {
    val viewModel = coreViewModel { SearchViewModel(it) }
    LaunchedEffect(opening) { viewModel.opened(opening) }
    val query by viewModel.query.collectAsStateWithLifecycle()
    val chats by viewModel.chats.collectAsStateWithLifecycle()
    val messages by viewModel.messages.collectAsStateWithLifecycle()
    val focus = remember { FocusRequester() }
    // Each opening, also while the tab is already shown (Ctrl+K from the composer).
    LaunchedEffect(opening) { focus.requestFocus() }
    val app = LocalApp.current
    val lockedKeys by app.chatLock.chats.collectAsState()
    val chatsUnlocked by app.chatLock.unlocked.collectAsState()
    val showChat = { chat: ChatRef -> chatsUnlocked || ChatLock.key(chat) !in lockedKeys }
    // Locked chats stay out of search until they're unlocked.
    val shownChats = chats.filter { showChat(it.chat) }
    val shownHits = messages.hits.filter { showChat(it.chat.chat) }
    // The desktop: ↑ and ↓ in the box move through the results (chats, then messages) while
    // typing goes on, and Enter opens the highlighted one (the first to start with).
    val desktop = app.platform.mouseAndKeyboard
    var highlighted by remember(query) { mutableIntStateOf(0) }
    val openers: List<() -> Unit> = shownChats.map { chat -> { onOpenChat(chat) } } +
        shownHits.map { hit ->
            {
                app.pendingFocus.value = hit.chat.chat to hit.eventId
                onOpenChat(hit.chat)
            }
        }

    Column(modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars)) {
        TextField(
            value = query,
            onValueChange = viewModel::setQuery,
            placeholder = { Text(stringResource(Res.string.search_placeholder)) },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { viewModel.setQuery("") }) {
                        Icon(Icons.Default.Clear, stringResource(Res.string.search_clear))
                    }
                }
            },
            singleLine = true,
            shape = CircleShape,
            colors = TextFieldDefaults.colors(
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            ),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .focusRequester(focus)
                .onPreviewKeyEvent { event ->
                    if (!desktop || query.isBlank() || openers.isEmpty()) return@onPreviewKeyEvent false
                    val down = event.type == KeyEventType.KeyDown
                    when (event.key) {
                        Key.DirectionDown, Key.DirectionUp -> {
                            val step = if (event.key == Key.DirectionDown) 1 else -1
                            if (down) highlighted = (highlighted + step).coerceIn(0, openers.lastIndex)
                            true
                        }
                        Key.Enter, Key.NumPadEnter -> {
                            if (down) openers.getOrNull(highlighted)?.invoke()
                            true
                        }
                        else -> false
                    }
                },
        )
        val appPrefs by app.prefs.prefs.collectAsState()
        val chatSpaces = rememberChatSpaces(enabled = appPrefs.showChatSpace)
        when {
            query.isBlank() -> EmptyState(
                title = stringResource(Res.string.search_hint_title),
                body = stringResource(Res.string.search_hint_body),
            )
            // Before the first results for this query, show nothing rather than "no results".
            messages.query.isEmpty() -> Unit
            chats.isEmpty() && messages.hits.isEmpty() && !messages.loading && messages.error == null ->
                EmptyState(
                    title = stringResource(Res.string.search_no_results),
                    body = stringResource(Res.string.search_messages_scope),
                )
            else -> SearchResults(
                chats = shownChats,
                messages = messages.copy(hits = shownHits),
                highlighted = if (desktop) highlighted else -1,
                selectedChat = selectedChat,
                spaceOf = { chatSpaces.spaceOf(it) },
                onOpenChat = onOpenChat,
                onOpenChatInfo = onOpenChatInfo,
                onLoadMore = viewModel::loadMoreMessages,
                bottomClearance = bottomClearance,
            )
        }
    }
}

@Composable
private fun SearchResults(
    chats: List<ChatSummary>,
    messages: MessageResults,
    selectedChat: ChatRef?,
    spaceOf: (ChatSummary) -> SpaceSummary?,
    onOpenChat: (ChatSummary) -> Unit,
    onOpenChatInfo: ((ChatRef) -> Unit)?,
    onLoadMore: () -> Unit,
    bottomClearance: Dp,
    /** The result the keyboard is on (chats, then messages); -1: none. */
    highlighted: Int = -1,
) {
    var optionsFor by remember { mutableStateOf<ChatSummary?>(null) }
    val pinApp = LocalApp.current
    val pin = rememberPinWithLimit { c, on -> changeChat(pinApp) { setFavourite(c.chat, on) } }
    // A chat's long-press options, as in the Chats list (the row stays current as its
    // tags change).
    optionsFor?.let { held ->
        val app = LocalApp.current
        val current = chats.firstOrNull { it.chat == held.chat } ?: held
        ChatOptionsSheet(
            chat = current,
            onDismiss = { optionsFor = null },
            onSetFavourite = { on -> pin(current, on) },
            onSetLowPriority = { on -> changeChat(app) { setLowPriority(current.chat, on) } },
            space = spaceOf(current),
        )
    }
    val listState = rememberLazyListState()
    // A list keeps its first visible row in place when rows are added above it, so chats arriving
    // after the messages (or moving as new messages come in) would push the top out of sight. At
    // the top it stays at the top, and a new search starts there. (Runs before the list measures
    // the new rows.)
    val shownQuery = remember { arrayOf(messages.query) }
    SideEffect {
        val newSearch = shownQuery[0] != messages.query
        shownQuery[0] = messages.query
        val atTop = listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
        if (newSearch || atTop) listState.requestScrollToItem(0)
    }
    // The highlighted result stays in view (its place in the list counts the section headers).
    LaunchedEffect(highlighted) {
        if (highlighted < 0) return@LaunchedEffect
        val chatRows = if (chats.isEmpty()) 0 else 1 + chats.size
        val index = if (highlighted < chats.size) 1 + highlighted else chatRows + 1 + (highlighted - chats.size)
        val visible = listState.layoutInfo.visibleItemsInfo
        val first = visible.firstOrNull()?.index ?: 0
        val last = visible.lastOrNull()?.index ?: 0
        if (index <= first || index >= last) listState.animateScrollToItem((index - 1).coerceAtLeast(0))
    }
    val outline = MaterialTheme.colorScheme.primary
    val rowShape = MaterialTheme.shapes.large
    fun Modifier.highlightedIf(on: Boolean) = if (on) border(2.dp, outline, rowShape) else this
    LoadMoreEffect(
        listState,
        enabled = messages.nextBeforeMs != null && !messages.loading,
        itemCount = messages.hits.size,
        onLoadMore = onLoadMore,
        threshold = 5,
    )
    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(bottom = bottomClearance + 16.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        if (chats.isNotEmpty()) {
            item(key = "header:chats") { SectionHeader(stringResource(Res.string.inbox_title)) }
            itemsIndexed(chats, key = { _, it -> "chat:${it.chat.accountId}:${it.chat.id}" }) { index, chat ->
                // The same swipe actions as in the Chats list.
                val app = LocalApp.current
                val prefs by app.prefs.prefs.collectAsStateWithLifecycle()
                SwipeActionsRow(
                    prefs.swipeLeft.availableFor(app, chat),
                    prefs.swipeRight.availableFor(app, chat),
                    { action ->
                        runSwipeAction(
                            app,
                            chat,
                            action,
                            onSetFavourite = pin,
                            onSetLowPriority = { c, on -> changeChat(app) { setLowPriority(c.chat, on) } },
                        )
                    },
                ) {
                    Box(Modifier.padding(horizontal = 4.dp).highlightedIf(index == highlighted)) {
                        ChatRow(
                            chat,
                            selected = chat.chat == selectedChat,
                            onClick = { onOpenChat(chat) },
                            onLongClick = { optionsFor = chat },
                            space = spaceOf(chat),
                            onAvatarClick = onOpenChatInfo?.let { open -> { open(chat.chat) } },
                        )
                    }
                }
            }
        }
        item(key = "header:messages") { SectionHeader(stringResource(Res.string.search_messages)) }
        itemsIndexed(messages.hits, key = { _, it -> "message:${it.chat.chat.accountId}:${it.chat.chat.id}:${it.eventId}" }) { index, hit ->
            val app = LocalApp.current
            Box(Modifier.padding(horizontal = 4.dp).highlightedIf(chats.size + index == highlighted)) {
                MessageHitRow(hit, onClick = {
                    app.pendingFocus.value = hit.chat.chat to hit.eventId
                    onOpenChat(hit.chat)
                })
            }
        }
        item { // Unkeyed: a keyed footer would hold the scroll position as items load above it.
            val error = messages.error
            when {
                messages.loading -> Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                }
                error != null -> Note(error, color = MaterialTheme.colorScheme.error)
                messages.hits.isEmpty() -> Note(stringResource(Res.string.search_no_messages))
                messages.nextBeforeMs == null -> Note(stringResource(Res.string.search_messages_scope))
            }
        }
    }
}

@Composable
private fun Note(text: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = color,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
    )
}

/** A found message: its chat, when it was sent, and the matching words highlighted. */
@Composable
private fun MessageHitRow(hit: MessageSearchHit, onClick: () -> Unit) {
    val chat = hit.chat
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp)
            .clip(MaterialTheme.shapes.large)
            .background(MaterialTheme.colorScheme.surface)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 10.dp),
    ) {
        InitialsAvatar(
            name = chat.name,
            id = chat.chat.id,
            network = chat.chat.network,
            avatarUrl = chat.avatarUrl,
            accountId = chat.chat.accountId,
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    chat.name,
                    style = chatNameStyle,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                val time = remember(hit.timestampMs) { formatChatTimestamp(hit.timestampMs) }
                Text(
                    time,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
            Spacer(Modifier.height(2.dp))
            Text(
                snippetText(hit),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** "Sender: …snippet…" with the matched words bold in the accent colour. */
@Composable
fun snippetText(hit: MessageSearchHit): AnnotatedString {
    // Localised "You: %s" / "%1$s: %2$s", split around a marker to slot the styled snippet in.
    val marker = "\u0000"
    val sender = hit.senderName
    val template = when {
        hit.isOwn -> stringResource(Res.string.preview_own, marker)
        !hit.chat.isDirect && sender != null -> stringResource(Res.string.preview_sender, sender, marker)
        else -> marker
    }
    val before = template.substringBefore(marker)
    val after = template.substringAfter(marker, "")
    val highlight = SpanStyle(fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
    return buildAnnotatedString {
        append(before)
        for (span in hit.snippet) {
            if (span.highlighted) withStyle(highlight) { append(span.text) } else append(span.text)
        }
        append(after)
    }
}

/** Changes a chat through the core (a swipe on a search result); a failure shows as a toast. */
private fun changeChat(app: AppServices, change: suspend EstuaryCore.() -> Unit) {
    app.appScope.launch {
        try {
            app.core.get().change()
        } catch (e: CoreException) {
            withContext(Dispatchers.Main) { app.platform.toast(e.userMessage(), long = true) }
        }
    }
}
