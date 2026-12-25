package chat.estuary.ui.inbox

import chat.estuary.platform.epochMillis
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import chat.estuary.platform.toast
import chat.estuary.app.LocalApp
import chat.estuary.resources.*
import chat.estuary.ui.common.AppPopup
import chat.estuary.ui.common.ScaffoldPadding
import chat.estuary.ui.common.ScaffoldTopPadding
import chat.estuary.ui.common.UnreadFilterButton
import chat.estuary.ui.common.arrowKeysMoveFocus
import chat.estuary.ui.status.StatusStrip
import chat.estuary.ui.status.rememberStatuses
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.catch
import chat.estuary.core.activeCallsFlow
import chat.estuary.core.chatTypingFlow
import chat.estuary.prefs.SwipeAction
import chat.estuary.privacy.ChatLock
import chat.estuary.privacy.LockChatOption
import chat.estuary.privacy.LockedChatsRow
import chat.estuary.privacy.rememberChatLockAuth
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.saveable.rememberSaveable
import chat.estuary.ui.common.chatNameStyle
import kotlinx.coroutines.launch
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import chat.estuary.prefs.groupsSpace
import chat.estuary.prefs.groupsAnySpace
import chat.estuary.core.Account
import chat.estuary.core.AccountDetails
import chat.estuary.core.ChatInvite
import chat.estuary.core.ChatPreview
import chat.estuary.core.ChatRef
import chat.estuary.core.ChatSummary
import chat.estuary.core.SpaceSummary
import chat.estuary.core.ConnectionState
import chat.estuary.core.EventContent
import chat.estuary.core.MessageBody
import chat.estuary.core.NetworkKind
import chat.estuary.ui.common.InitialsAvatar
import chat.estuary.ui.home.AccountFilterChip
import chat.estuary.ui.common.LoadMoreEffect
import chat.estuary.ui.common.NetworkBadge
import chat.estuary.ui.common.AccountBadge
import chat.estuary.ui.common.accountName
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MoreVert
import chat.estuary.ui.common.networkName
import chat.estuary.ui.theme.EstuaryTheme
import chat.estuary.core.CoreException
import chat.estuary.core.ChatList
import kotlinx.coroutines.delay
import chat.estuary.ui.notices.InboxNotices
import chat.estuary.ui.notices.NoticeActions
import org.jetbrains.compose.resources.stringResource

/**
 * The Chats tab: every chat of every account, most recent first, with network and unread filters.
 * [bottomClearance] keeps the last rows above the floating tab bar.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatsTab(
    state: InboxUiState,
    selectedChat: ChatRef?,
    onOpenChat: (ChatSummary) -> Unit,
    onOpenSettings: () -> Unit,
    onToggleFilter: (ChatFilter) -> Unit,
    onClearFilters: () -> Unit,
    onRespondToInvite: (ChatSummary, Boolean) -> Unit,
    onRelinkWhatsApp: (accountId: String) -> Unit,
    bottomClearance: Dp,
    modifier: Modifier = Modifier,
    onLoadMore: () -> Unit = {},
    onSetFavourite: (ChatSummary, Boolean) -> Unit = { _, _ -> },
    onSetLowPriority: (ChatSummary, Boolean) -> Unit = { _, _ -> },
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
    onClearAccount: () -> Unit = {},
    /** A chat's info, from tapping its avatar. */
    onOpenChatInfo: ((ChatRef) -> Unit)? = null,
    /** A space's screen (its id and name), from the row of its grouped chats. */
    onOpenSpace: ((ChatRef, String) -> Unit)? = null,
    /** Only a chat list's chats (WhatsApp lists), or none. */
    onSelectList: (ChatList?) -> Unit = {},
    /** Read the chat lists again. */
    onRefreshLists: () -> Unit = {},
    /** WhatsApp status updates: someone's (account id, author id), and posting one (account id). */
    onOpenStatus: (accountId: String, authorId: String) -> Unit = { _, _ -> },
    onPostStatus: (accountId: String) -> Unit = {},
    notices: NoticeActions = NoticeActions(),
) {
    val filteredAccount = state.accounts.firstOrNull { it.id == state.account }
    // Lists change with the chats in them (here or on the phone), and when edited here.
    LaunchedEffect(state.chats) {
        delay(800)
        onRefreshLists()
    }
    LaunchedEffect(Unit) {
        ChatListChanges.changes.collect { onRefreshLists() }
    }
    var listOptionsFor by remember { mutableStateOf<ChatList?>(null) }
    listOptionsFor?.let { list -> ListOptionsSheet(list, onDismiss = { listOptionsFor = null }) }
    val app = LocalApp.current
    val appPrefs by app.prefs.prefs.collectAsState()
    // Channels are a filter only while they're shown at all (Preferences â€º WhatsApp Channels).
    val shownFilters = remember(appPrefs.whatsAppChannels) {
        ChatFilter.entries.filter { it != ChatFilter.Channels || appPrefs.whatsAppChannels }
    }
    LaunchedEffect(appPrefs.whatsAppChannels) {
        if (!appPrefs.whatsAppChannels && ChatFilter.Channels in state.filters) onToggleFilter(ChatFilter.Channels)
    }
    // Chats with a call going on (Matrix calls on): from the rooms' state, no server requests.
    val activeCalls by remember(appPrefs.matrixCalls) {
        if (appPrefs.matrixCalls) {
            flow { emitAll(app.core.get().activeCallsFlow()) }.catch { emit(emptySet()) }
        } else {
            flowOf(emptySet())
        }
    }.collectAsStateWithLifecycle(initialValue = emptySet())
    // Who's typing in each chat, shown instead of its latest message. Both followed only while
    // the inbox is on screen (not with the app in the background).
    val typing by remember {
        flow { emitAll(app.core.get().chatTypingFlow()) }.catch { emit(emptyMap()) }
    }.collectAsStateWithLifecycle(initialValue = emptyMap())
    val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()
    var optionsFor by remember { mutableStateOf<ChatSummary?>(null) }
    var groupOptionsFor by remember { mutableStateOf<SpaceGroup?>(null) }
    val desktop = app.platform.mouseAndKeyboard
    var expandedGroups by remember { mutableStateOf(emptySet<ChatRef>()) }
    // The space or community of each chat: shown on its row and after its name, and the grouped
    // spaces' chats under one row (Settings › Chat list). The list is never filtered to
    // one space (that's the space's own screen, whose rows don't show it). A chat's long-press
    // options can group its space, so they need the spaces too.
    val spaces = rememberSpaces(enabled = appPrefs.showChatSpace || appPrefs.groupsAnySpace || optionsFor != null)
    val allChatSpaces = remember(spaces) { chatSpaceMap(spaces) }
    val chatSpaces = if (appPrefs.showChatSpace) allChatSpaces else emptyMap()
    val groupedSpaces = remember(spaces, appPrefs.groupSpaceChats, appPrefs.spaceGrouping) {
        chatSpaceMap(spaces.filter { appPrefs.groupsSpace(it.space.accountId, it.space.id) })
    }
    optionsFor?.let { chat ->
        // Show the chat's current state (the list updates as tags change).
        val current = state.chats?.firstOrNull { it.chat == chat.chat } ?: chat
        ChatOptionsSheet(
            chat = current,
            onDismiss = { optionsFor = null },
            onSetFavourite = { onSetFavourite(current, it) },
            onSetLowPriority = { onSetLowPriority(current, it) },
            space = allChatSpaces.spaceOf(current),
        )
    }
    groupOptionsFor?.let { group ->
        SpaceGroupSheet(
            group,
            onDismiss = { groupOptionsFor = null },
            onOpenSpace = if (desktop && onOpenSpace != null) ({ onOpenSpace(group.space.space, group.space.name) }) else null,
        )
    }
    Scaffold(
        modifier = modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        snackbarHost = { SnackbarHost(snackbarHostState, Modifier.padding(bottom = bottomClearance)) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(Res.string.app_name),
                        style = MaterialTheme.typography.headlineSmall,
                    )
                },
                actions = {
                    if (desktop) {
                        // The desktop: the filters behind a button at the right, not a row of chips
                        // (and Settings is on the rail).
                        FilterMenu(
                            state.filters,
                            onToggleFilter,
                            onClearFilters,
                            filteredAccount,
                            onClearAccount,
                            lists = state.lists,
                            selectedList = state.list,
                            onSelectList = onSelectList,
                            onListOptions = { listOptionsFor = it },
                            modifier = Modifier.padding(end = 8.dp),
                            filters = shownFilters,
                        )
                    } else {
                        AccountButton(filteredAccount ?: state.accounts.firstOrNull(), onOpenSettings, Modifier.padding(end = 12.dp))
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(remember(padding) { ScaffoldTopPadding(padding) })) {
            ConnectionBanner(
                state.connectionIssue,
                showAccount = state.accounts.size > 1,
                onRelink = onRelinkWhatsApp,
            )
            InboxNotices(state.accounts, notices)
            if (!desktop) {
                FilterRow(
                    state.filters,
                    onToggleFilter,
                    onClearFilters,
                    filteredAccount,
                    onClearAccount,
                    lists = state.lists,
                    selectedList = state.list,
                    onSelectList = onSelectList,
                    onListOptions = { listOptionsFor = it },
                    filters = shownFilters,
                )
            }
            val chats = state.chats
            when {
                chats == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                chats.isEmpty() -> EmptyState(
                    title = stringResource(
                        if (state.filters.isEmpty() && state.account == null) Res.string.inbox_empty else Res.string.inbox_empty_filtered,
                    ),
                    body = stringResource(Res.string.inbox_empty_hint).takeIf { state.filters.isEmpty() && state.account == null },
                )
                else -> {
                    val (invites, everyJoined) = remember(chats) { chats.partition { it.invite != null } }
                    // Locked chats go under their own row, shown once unlocked.
                    val lockedKeys by app.chatLock.chats.collectAsState()
                    val chatsUnlocked by app.chatLock.unlocked.collectAsState()
                    val (lockedChats, joined) = remember(everyJoined, lockedKeys) {
                        everyJoined.partition { ChatLock.key(it.chat) in lockedKeys }
                    }
                    var lockedOpen by rememberSaveable { mutableStateOf(false) }
                    val showLocked = lockedOpen && chatsUnlocked
                    val auth = rememberChatLockAuth()
                    val openTitle = stringResource(Res.string.chat_lock_prompt_open)
                    // Swiping a chat, like mail (Settings › Gestures).
                    // Rooms with a call going on show a "join" button (Matrix calls on).
                    val joinCall = { chat: ChatSummary ->
                        if (appPrefs.matrixCalls && chat.chat in activeCalls) {
                            { app.calls.start(chat.chat, chat.name, chat.isDirect, video = false) }
                        } else {
                            null
                        }
                    }
                    val swipe = { chat: ChatSummary, action: SwipeAction ->
                        runSwipeAction(app, chat, action, onSetFavourite, onSetLowPriority)
                    }
                    // Grouped spaces only in the full list: a filter looks for single chats.
                    val grouping = state.filters.isEmpty()
                    val entries = remember(joined, groupedSpaces, grouping, expandedGroups) {
                        groupBySpace(joined, if (grouping) groupedSpaces else emptyMap()).flatMap { entry ->
                            if (entry is ChatListEntry.Group && entry.group.space.space in expandedGroups) {
                                listOf(entry) + entry.group.chats.map { ChatListEntry.Chat(it) }
                            } else {
                                listOf(entry)
                            }
                        }
                    }
                    val listState = rememberLazyListState()
                    // A chat moving to the top while the list is at its top: the list stays at the
                    // top, showing it. (By itself it keeps the chat that was first in view, and the
                    // one that moved up ends above the screen.) Runs before the new list is laid out.
                    val topKey = entries.firstOrNull()?.key
                    val lastTopKey = remember { arrayOfNulls<String>(1) }
                    SideEffect {
                        if (lastTopKey[0] != topKey) {
                            lastTopKey[0] = topKey
                            if (listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0) {
                                listState.requestScrollToItem(0)
                            }
                        }
                    }
                    // Per chat loaded, not per row: a page that only adds to groups still asks again.
                    LoadMoreEffect(listState, enabled = state.hasMore, itemCount = chats.size, onLoadMore = onLoadMore)
                    // WhatsApp status updates on top (Settings › WhatsApp), in the full list
                    // (or one WhatsApp account's). Followed here rather than in their row, which is
                    // thrown away when scrolled past: coming back up it would be empty for a moment,
                    // and the chats would jump.
                    val statusAccount = (filteredAccount ?: state.accounts.firstOrNull { it.network == NetworkKind.WHATS_APP })
                        ?.takeIf { it.network == NetworkKind.WHATS_APP }
                    val showStatuses = statusAccount != null && state.filters.isEmpty() && state.list == null && appPrefs.whatsAppStatus
                    val statuses = rememberStatuses(enabled = showStatuses)
                    LazyColumn(
                        state = listState,
                        contentPadding = remember(padding, bottomClearance) {
                            ScaffoldPadding(padding, top = 4.dp, bottom = bottomClearance, withTop = false)
                        },
                        // ↑ and ↓ go from chat to chat (Enter opens one, Shift+F10 its options).
                        modifier = Modifier.fillMaxSize().arrowKeysMoveFocus(),
                    ) {
                        if (statusAccount != null && showStatuses) {
                            item(key = "status:strip", contentType = "status") {
                                StatusStrip(
                                    authors = if (filteredAccount == null) statuses else statuses.filter { it.accountId == filteredAccount.id },
                                    onOpen = { onOpenStatus(it.accountId, it.userId) },
                                    onPost = { onPostStatus(statusAccount.id) },
                                )
                            }
                        }
                        if (invites.isNotEmpty()) {
                            item(key = "header:invites") { SectionHeader(stringResource(Res.string.invites_header)) }
                            items(invites, key = { "invite:${it.chat.accountId}:${it.chat.id}" }) { chat ->
                                InviteRow(
                                    chat = chat,
                                    responding = chat.chat in state.respondingInvites,
                                    onRespond = { accept -> onRespondToInvite(chat, accept) },
                                )
                            }
                            item(key = "header:chats") { SectionHeader(stringResource(Res.string.inbox_title)) }
                        }
                        if (lockedChats.isNotEmpty()) {
                            item(key = "locked:row") {
                                LockedChatsRow(lockedChats.size, open = showLocked) {
                                    when {
                                        showLocked -> lockedOpen = false
                                        chatsUnlocked -> lockedOpen = true
                                        else -> auth(openTitle) {
                                            app.chatLock.unlock()
                                            lockedOpen = true
                                        }
                                    }
                                }
                            }
                            if (showLocked) {
                                items(lockedChats, key = { "locked:${it.chat.accountId}:${it.chat.id}" }) { chat ->
                                    SwipeActionsRow(appPrefs.swipeLeft.availableFor(app, chat), appPrefs.swipeRight.availableFor(app, chat), { swipe(chat, it) }) {
                                        ChatRow(
                                            chat = chat,
                                            selected = chat.chat == selectedChat,
                                            onClick = { onOpenChat(chat) },
                                            onLongClick = { optionsFor = chat },
                                            space = chatSpaces.spaceOf(chat),
                                            onAvatarClick = onOpenChatInfo?.let { open -> { open(chat.chat) } },
                                            onJoinCall = joinCall(chat),
                                            typing = typing[chat.chat],
                                        )
                                    }
                                }
                            }
                        }
                        items(entries, key = { it.key }, contentType = { it::class }) { entry ->
                            // A chat moving up (a new message) glides there; new ones fade in.
                            Box(Modifier.animateItem()) {
                                when (entry) {
                                    is ChatListEntry.Chat -> {
                                        val chat = entry.chat
                                        SwipeActionsRow(appPrefs.swipeLeft.availableFor(app, chat), appPrefs.swipeRight.availableFor(app, chat), { swipe(chat, it) }) {
                                            ChatRow(
                                                chat = chat,
                                                selected = chat.chat == selectedChat,
                                                onClick = { onOpenChat(chat) },
                                                onLongClick = { optionsFor = chat },
                                                space = chatSpaces.spaceOf(chat),
                                                onAvatarClick = onOpenChatInfo?.let { open -> { open(chat.chat) } },
                                                onJoinCall = joinCall(chat),
                                                typing = typing[chat.chat],
                                            )
                                        }
                                    }
                                    is ChatListEntry.Group -> {
                                        val space = entry.group.space
                                        SpaceGroupRow(
                                            group = entry.group,
                                            onClick = {
                                                if (desktop) {
                                                    expandedGroups = if (space.space in expandedGroups) expandedGroups - space.space else expandedGroups + space.space
                                                } else {
                                                    onOpenSpace?.invoke(space.space, space.name)
                                                }
                                            },
                                            onLongClick = { groupOptionsFor = entry.group },
                                            expanded = if (desktop) space.space in expandedGroups else null,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The first account's avatar; opens Settings (where all accounts are). */
@Composable
private fun AccountButton(account: Account?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val description = stringResource(Res.string.settings_title)
    val name = account?.displayName ?: account?.userId ?: "?"
    InitialsAvatar(
        name = name,
        id = account?.userId ?: "",
        size = 36.dp,
        modifier = modifier
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
    )
}

/**
 * Element X style filter chips: a clear button once something is selected, the selected filters
 * first, then those that can still be combined with them.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FilterRow(
    selected: List<ChatFilter>,
    onToggle: (ChatFilter) -> Unit,
    onClear: () -> Unit,
    account: Account? = null,
    onClearAccount: () -> Unit = {},
    lists: List<ChatList> = emptyList(),
    selectedList: ChatList? = null,
    onSelectList: (ChatList?) -> Unit = {},
    onListOptions: (ChatList) -> Unit = {},
    /** The filters to offer (Channels only with WhatsApp Channels on). */
    filters: List<ChatFilter> = ChatFilter.entries,
) {
    val available = filters.filter {
        it !in selected && selected.none { s -> s.excludes(it) } &&
            // One account is one network already.
            !(account != null && (it == ChatFilter.Matrix || it == ChatFilter.WhatsApp))
    }
    val rowState = rememberLazyListState()
    // Selected filters move to the front: show them (and the clear button).
    LaunchedEffect(selected, account, selectedList?.id) { rowState.animateScrollToItem(0) }
    LazyRow(
        state = rowState,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
    ) {
        if (account != null) {
            item(key = "account") {
                AccountFilterChip(account, onClearAccount, Modifier.animateItem())
            }
        }
        if (selected.isNotEmpty() || selectedList != null) {
            item(key = "clear") {
                FilledTonalIconButton(
                    onClick = onClear,
                    modifier = Modifier.size(32.dp).animateItem(),
                ) {
                    Icon(Icons.Default.Close, stringResource(Res.string.filter_clear), Modifier.size(18.dp))
                }
            }
        }
        // The list filtered by, up front; the others after the filters.
        if (selectedList != null) {
            item(key = "list:${selectedList.accountId}/${selectedList.id}") {
                ListChip(selectedList, true, { onSelectList(null) }, { onListOptions(selectedList) }, Modifier.animateItem())
            }
        }
        items(selected + available, key = { it.name }) { filter ->
            FilterChip(
                selected = filter in selected,
                onClick = { onToggle(filter) },
                leadingIcon = when (filter) {
                    ChatFilter.Matrix -> { { NetworkBadge(NetworkKind.MATRIX, Modifier.size(18.dp)) } }
                    ChatFilter.WhatsApp -> { { NetworkBadge(NetworkKind.WHATS_APP, Modifier.size(18.dp)) } }
                    else -> null
                },
                label = { Text(filterLabel(filter)) },
                modifier = Modifier.animateItem(),
            )
        }
        items(
            lists.filterNot { it.accountId == selectedList?.accountId && it.id == selectedList.id },
            key = { "list:${it.accountId}/${it.id}" },
        ) { list ->
            ListChip(list, false, { onSelectList(list) }, {}, Modifier.animateItem())
        }
    }
}

/**
 * The desktop's chat filters: an [UnreadFilterButton] at the right of the title bar instead of
 * the chip row. Its filter shows unread chats at a click; its arrow opens the menu (marked while
 * other filters are on), where filters tick on and off and the menu stays open for more; a list
 * or "All chats" closes it.
 */
@Composable
private fun FilterMenu(
    selected: List<ChatFilter>,
    onToggle: (ChatFilter) -> Unit,
    onClear: () -> Unit,
    account: Account?,
    onClearAccount: () -> Unit,
    lists: List<ChatList>,
    selectedList: ChatList?,
    onSelectList: (ChatList?) -> Unit,
    onListOptions: (ChatList) -> Unit,
    modifier: Modifier = Modifier,
    /** The filters to offer (Channels only with WhatsApp Channels on). */
    filters: List<ChatFilter> = ChatFilter.entries,
) {
    var open by remember { mutableStateOf(false) }
    val shown = buildList {
        account?.let { add(accountName(it)) }
        selectedList?.let { add(it.name) }
        selected.forEach { add(filterLabel(it)) }
    }
    val allChats = stringResource(Res.string.filter_all_chats)
    val unread = ChatFilter.Unread in selected
    val unreadLabel = filterLabel(ChatFilter.Unread)
    Box(modifier) {
        // Unread at a click; the rest in the menu. With a filter on that can't go with Unread
        // (Invites), the menu opens instead.
        UnreadFilterButton(
            unread = unread,
            others = shown.filterNot { unread && it == unreadLabel },
            onUnread = {
                if (unread || selected.none { it.excludes(ChatFilter.Unread) }) onToggle(ChatFilter.Unread) else open = true
            },
            onMenu = { open = true },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            val tick: @Composable (Boolean) -> Unit = { on ->
                if (on) Icon(Icons.Default.Check, null) else Spacer(Modifier.size(24.dp))
            }
            DropdownMenuItem(
                text = { Text(allChats) },
                leadingIcon = { tick(shown.isEmpty()) },
                onClick = {
                    open = false
                    onClear()
                    if (account != null) onClearAccount()
                },
            )
            if (account != null) {
                DropdownMenuItem(
                    text = { Text(accountName(account), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    leadingIcon = { AccountBadge(account, Modifier.size(24.dp)) },
                    trailingIcon = { Icon(Icons.Default.Close, stringResource(Res.string.filter_all_accounts)) },
                    onClick = {
                        open = false
                        onClearAccount()
                    },
                )
            }
            HorizontalDivider()
            // One account is one network already.
            filters.filterNot { account != null && (it == ChatFilter.Matrix || it == ChatFilter.WhatsApp) }.forEach { filter ->
                val on = filter in selected
                DropdownMenuItem(
                    text = { Text(filterLabel(filter)) },
                    leadingIcon = { tick(on) },
                    trailingIcon = when (filter) {
                        ChatFilter.Matrix -> { { NetworkBadge(NetworkKind.MATRIX, Modifier.size(18.dp)) } }
                        ChatFilter.WhatsApp -> { { NetworkBadge(NetworkKind.WHATS_APP, Modifier.size(18.dp)) } }
                        else -> null
                    },
                    // Filters that can't go with one already on (People and Rooms, say) wait.
                    enabled = on || selected.none { it.excludes(filter) },
                    onClick = { onToggle(filter) },
                )
            }
            if (lists.isNotEmpty()) {
                HorizontalDivider()
                lists.forEach { list ->
                    val on = list.accountId == selectedList?.accountId && list.id == selectedList.id
                    DropdownMenuItem(
                        text = { Text(list.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        leadingIcon = { tick(on) },
                        trailingIcon = if (on) {
                            {
                                IconButton(onClick = {
                                    open = false
                                    onListOptions(list)
                                }) { Icon(Icons.Default.MoreVert, stringResource(Res.string.lists_options)) }
                            }
                        } else {
                            null
                        },
                        onClick = {
                            open = false
                            onSelectList(if (on) null else list)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun filterLabel(filter: ChatFilter): String = when (filter) {
    ChatFilter.Unread -> stringResource(Res.string.filter_unread)
    ChatFilter.People -> stringResource(Res.string.filter_people)
    ChatFilter.Rooms -> stringResource(Res.string.filter_rooms)
    ChatFilter.Favourites -> stringResource(Res.string.filter_favourites)
    ChatFilter.LowPriority -> stringResource(Res.string.filter_low_priority)
    ChatFilter.Invites -> stringResource(Res.string.filter_invites)
    ChatFilter.Matrix -> networkName(NetworkKind.MATRIX)
    ChatFilter.WhatsApp -> networkName(NetworkKind.WHATS_APP)
    ChatFilter.Channels -> stringResource(Res.string.filter_channels)
}

/** Long-press options of a chat: favourite, low priority, mute, lock and grouping its space. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatOptionsSheet(
    chat: ChatSummary,
    onDismiss: () -> Unit,
    onSetFavourite: (Boolean) -> Unit,
    onSetLowPriority: (Boolean) -> Unit,
    /** The space or community the chat is in, which can be grouped. */
    space: SpaceSummary? = null,
) {
    AppPopup(onDismissRequest = onDismiss, scrollable = true) {
        Column(Modifier.padding(bottom = 24.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            ) {
                InitialsAvatar(
                    chat.name,
                    chat.chat.id,
                    size = 40.dp,
                    network = chat.chat.network,
                    avatarUrl = chat.avatarUrl,
                    accountId = chat.chat.accountId,
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    chat.name,
                    style = chatNameStyle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val whatsApp = chat.chat.network == NetworkKind.WHATS_APP
            ListItem(
                supportingContent = {
                    Text(stringResource(if (whatsApp) Res.string.chat_option_favourite_whatsapp else Res.string.chat_option_favourite_matrix))
                },
                leadingContent = { Icon(Icons.Default.Star, contentDescription = null) },
                trailingContent = { Switch(checked = chat.isFavourite, onCheckedChange = onSetFavourite) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable { onSetFavourite(!chat.isFavourite) },
            ) { Text(stringResource(Res.string.chat_option_favourite)) }
            ListItem(
                supportingContent = {
                    Text(stringResource(if (whatsApp) Res.string.chat_option_low_priority_whatsapp else Res.string.chat_option_low_priority_matrix))
                },
                leadingContent = { Icon(Icons.Default.KeyboardArrowDown, contentDescription = null) },
                trailingContent = { Switch(checked = chat.isLowPriority, onCheckedChange = onSetLowPriority) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable { onSetLowPriority(!chat.isLowPriority) },
            ) { Text(stringResource(Res.string.chat_option_low_priority)) }
            AddToListOption(chat)
            MarkUnreadOption(chat, onDismiss)
            MuteOption(chat, whatsApp)
            LockChatOption(chat.chat, onDismiss)
            if (space != null) SpaceGroupingOption(space)
        }
    }
}

/** Mark as unread (or read): synced like on the phone / other Matrix clients. */
@Composable
private fun MarkUnreadOption(chat: ChatSummary, onDismiss: () -> Unit) {
    val app = LocalApp.current
    val unread = chat.isMarkedUnread || chat.unreadCount > 0u
    ListItem(
        leadingContent = { Icon(Icons.Default.Email, contentDescription = null) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable {
            onDismiss()
            app.appScope.launch {
                val _ = runCatching {
                    val core = app.core.get()
                    if (unread) {
                        // Shows as read at once; the receipts follow (both networks).
                        core.markChatRead(chat.chat)
                    } else {
                        core.setMarkedUnread(chat.chat, true)
                    }
                }
            }
        },
    ) { Text(stringResource(if (unread) Res.string.chat_option_mark_read else Res.string.chat_option_mark_unread)) }
}

/** Mute switch: asks the core for the current state, then changes it on the server / phone. */
@Composable
private fun MuteOption(chat: ChatSummary, whatsApp: Boolean) {
    val platform = LocalApp.current.platform
    val app = LocalApp.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var muted by androidx.compose.runtime.remember(chat.chat) { androidx.compose.runtime.mutableStateOf<Boolean?>(null) }
    androidx.compose.runtime.LaunchedEffect(chat.chat) {
        muted = try {
            app.core.get().isMuted(chat.chat)
        } catch (_: CoreException) {
            false
        }
    }
    val current = muted
    val toggle = {
        if (current != null) {
            scope.launch {
                try {
                    app.core.get().setMuted(chat.chat, !current)
                    muted = !current
                } catch (e: CoreException) {
                    platform.toast(e.message.orEmpty())
                }
            }
        }
    }
    ListItem(
        supportingContent = {
            Text(stringResource(if (whatsApp) Res.string.chat_option_mute_whatsapp else Res.string.chat_option_mute_matrix))
        },
        leadingContent = { Icon(Icons.Default.Notifications, contentDescription = null) },
        trailingContent = { Switch(checked = current == true, enabled = current != null, onCheckedChange = { toggle() }) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable { toggle() },
    ) { Text(stringResource(Res.string.chat_option_mute)) }
}

/**
 * Shows the connection state of [account] (the one in the worst state) unless it's connected.
 * An unlinked WhatsApp account gets a Relink action.
 */
@Composable
private fun ConnectionBanner(account: Account?, showAccount: Boolean, onRelink: (String) -> Unit) {
    val connection = account?.connection
    val status = when (connection) {
        null, ConnectionState.Connected -> return
        ConnectionState.Connecting -> stringResource(Res.string.connection_connecting)
        ConnectionState.Offline -> stringResource(Res.string.connection_offline)
        is ConnectionState.SignedOut -> stringResource(Res.string.connection_signed_out)
        is ConnectionState.Error -> stringResource(Res.string.connection_error, connection.message)
    }
    val relink = account.network == NetworkKind.WHATS_APP && connection is ConnectionState.SignedOut
    val text = if (showAccount) {
        stringResource(Res.string.connection_of_account, networkName(account.network), account.userId, status)
    } else {
        status
    }
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            NetworkBadge(account.network, Modifier.padding(start = 12.dp).size(20.dp))
            Text(
                text,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 10.dp),
            )
            if (relink) {
                TextButton(onClick = { onRelink(account.id) }, modifier = Modifier.padding(end = 4.dp)) {
                    Text(stringResource(Res.string.settings_relink))
                }
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun ChatsTabPreview() {
    val now = epochMillis().toULong()
    fun chat(id: String, name: String, text: String, unread: UInt, network: NetworkKind) = ChatSummary(
        chat = ChatRef("preview", network, id),
        name = name,
        avatarUrl = null,
        isDirect = true,
        lastActivityMs = now - 60_000u,
        unreadCount = unread,
        mentionCount = 0u,
        isMarkedUnread = false,
        isFavourite = false,
        isLowPriority = false,
        isMuted = false,
        preview = ChatPreview(
            senderName = "Alice",
            isOwn = false,
            content = EventContent.Message(MessageBody.Text(text, null)),
        ),
        invite = null,
    )
    EstuaryTheme {
        ChatsTab(
            state = InboxUiState(
                chats = listOf(
                    chat("!i", "Weekend plans", "", 0u, NetworkKind.MATRIX)
                        .copy(invite = ChatInvite(inviterId = "@bob:example.org", inviterName = "Bob"), preview = null),
                    chat("!a", "Alice", "See you tomorrow!", 2u, NetworkKind.WHATS_APP),
                    chat("!b", "Rust Android", "UniFFI 0.33 is out", 0u, NetworkKind.MATRIX),
                ),
                accounts = listOf(
                    Account(
                        id = "a",
                        network = NetworkKind.MATRIX,
                        userId = "@alice:example.org",
                        displayName = "Alice",
                        connection = ConnectionState.Connected,
                        details = AccountDetails.Matrix(deviceId = "D", homeserverUrl = "https://example.org"),
                    ),
                ),
            ),
            selectedChat = null,
            onOpenChat = {},
            onOpenSettings = {},
            onToggleFilter = {},
            onClearFilters = {},
            onRespondToInvite = { _, _ -> },
            onRelinkWhatsApp = {},
            bottomClearance = 96.dp,
        )
    }
}
