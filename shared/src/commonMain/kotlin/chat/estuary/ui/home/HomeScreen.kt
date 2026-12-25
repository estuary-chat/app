package chat.estuary.ui.home

import chat.estuary.ui.theme.LocalAppearance
import androidx.compose.runtime.rememberUpdatedState
import chat.estuary.ui.common.nearest
import chat.estuary.ui.common.neighbour
import chat.estuary.ui.common.Shortcut
import chat.estuary.ui.common.focusRegion
import chat.estuary.ui.common.AppBackHandler
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import chat.estuary.app.LocalApp
import chat.estuary.resources.*
import chat.estuary.ui.inbox.rememberPinWithLimit
import chat.estuary.ui.common.AppPopup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddCircle
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.clickable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.estuary.core.EstuaryCore
import chat.estuary.core.ChatRef
import chat.estuary.core.ChatSummary
import chat.estuary.prefs.StartTab
import chat.estuary.ui.common.coreViewModel
import chat.estuary.ui.inbox.ChatsTab
import chat.estuary.ui.inbox.InboxViewModel
import chat.estuary.ui.create.ShareLinkSheet
import chat.estuary.ui.search.SearchTab
import chat.estuary.ui.spaces.SpacesTab
import kotlinx.coroutines.flow.map
import chat.estuary.ui.notices.NoticeActions
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.compose.resources.vectorResource

/**
 * The list pane of the app: Chats, Spaces and Search tabs under a floating tab bar, whose New
 * button offers starting a chat or adding an account. On the desktop the tabs (and Settings) are
 * on a rail down the left instead ([HomeRail]).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    selectedChat: ChatRef?,
    onOpenChat: (ChatSummary) -> Unit,
    onOpenSpace: (ChatRef, String) -> Unit,
    onOpenSettings: () -> Unit,
    onRelinkWhatsApp: (accountId: String) -> Unit,
    onNewChat: () -> Unit,
    onCreateRoom: (isSpace: Boolean) -> Unit,
    onScanQr: () -> Unit,
    onRoomDirectory: () -> Unit,
    modifier: Modifier = Modifier,
    /** A chat's info, from tapping its avatar in a list. */
    onOpenChatInfo: ((ChatRef) -> Unit)? = null,
    /** WhatsApp status updates: someone's (account id, author id), and posting one (account id). */
    onOpenStatus: (accountId: String, authorId: String) -> Unit = { _, _ -> },
    onPostStatus: (accountId: String) -> Unit = {},
    notices: NoticeActions = NoticeActions(),
) {
    val app = LocalApp.current
    val inbox = coreViewModel { InboxViewModel(it, app.prefs.prefs.map { prefs -> prefs.pinFavourites }) }
    val inboxState by inbox.state.collectAsStateWithLifecycle()
    val core by produceState<EstuaryCore?>(null) { value = app.core.get() }
    // The tab the app opens on (Settings › Chat list › Start); back leads to it.
    val prefs by app.prefs.prefs.collectAsStateWithLifecycle()
    val home = when (prefs.startTab) {
        StartTab.Chats -> HomeTab.Chats
        StartTab.Spaces -> HomeTab.Spaces
    }
    var tab by rememberSaveable { mutableStateOf(home) }
    // One account's spaces only (the Chats tab's account is in the inbox view model).
    var spacesAccount by rememberSaveable { mutableStateOf<String?>(null) }
    // The tab just filtered to one account shows a cross that undoes it, until another tab opens.
    var crossed by rememberSaveable { mutableStateOf<HomeTab?>(null) }
    // Switching to Search starts a new search (an empty box).
    var searchOpenings by rememberSaveable { mutableIntStateOf(0) }
    var pickAccountFor by rememberSaveable { mutableStateOf<HomeTab?>(null) }
    fun accountOf(t: HomeTab): String? = when (t) {
        HomeTab.Chats -> inboxState.account
        HomeTab.Spaces -> spacesAccount
        HomeTab.Search -> null
    }
    fun setAccount(t: HomeTab, id: String?) {
        when (t) {
            HomeTab.Chats -> inbox.setAccount(id)
            HomeTab.Spaces -> spacesAccount = id
            HomeTab.Search -> Unit
        }
    }
    fun selectTab(t: HomeTab) {
        if (t != tab) {
            if (t == HomeTab.Search) searchOpenings++
            tab = t
            crossed = null
        } else if (crossed == t) {
            setAccount(t, null)
            crossed = null
        }
    }
    // Keyboard shortcuts (desktop): the Search tab, and the chats around the open one.
    val shownChats by rememberUpdatedState(inboxState.chats)
    val openChat by rememberUpdatedState(selectedChat)
    val open by rememberUpdatedState(onOpenChat)
    LaunchedEffect(Unit) {
        app.shortcuts.collect { shortcut ->
            when (shortcut) {
                Shortcut.SearchChats -> {
                    searchOpenings++
                    tab = HomeTab.Search
                    crossed = null
                }
                // In a chat, its own search (TimelineScreen).
                Shortcut.SearchInChat -> if (openChat == null) {
                    searchOpenings++
                    tab = HomeTab.Search
                    crossed = null
                }
                Shortcut.NextChat, Shortcut.PreviousChat -> {
                    val step = if (shortcut == Shortcut.NextChat) 1 else -1
                    neighbour(shownChats.orEmpty(), { it.chat == openChat }, step)?.let { open(it) }
                }
                Shortcut.NextUnreadChat, Shortcut.PreviousUnreadChat -> {
                    val step = if (shortcut == Shortcut.NextUnreadChat) 1 else -1
                    nearest(shownChats.orEmpty(), { it.chat == openChat }, step) { it.unreadCount > 0u || it.isMarkedUnread }
                        ?.let { open(it) }
                }
                Shortcut.ChatsTab -> selectTab(HomeTab.Chats)
                Shortcut.SpacesTab -> selectTab(HomeTab.Spaces)
                Shortcut.SearchTab -> {
                    searchOpenings++
                    tab = HomeTab.Search
                    crossed = null
                }
                else -> Unit
            }
        }
    }
    // Filters on an account that's gone (signed out) are dropped.
    LaunchedEffect(inboxState.accounts) {
        val ids = inboxState.accounts.map { it.id }
        if (ids.isEmpty()) return@LaunchedEffect
        if (inboxState.account != null && inboxState.account !in ids) inbox.setAccount(null)
        if (spacesAccount != null && spacesAccount !in ids) spacesAccount = null
    }
    var showNew by rememberSaveable { mutableStateOf(false) }
    var showShare by rememberSaveable { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(inbox) { inbox.openChat.collect(onOpenChat) }
    LaunchedEffect(inbox) {
        inbox.messages.collect { snackbar.showSnackbar(it) }
    }
    // Back from another tab returns to the start tab; from there it leaves the app.
    AppBackHandler(enabled = tab != home) { selectTab(home) }

    // The desktop: a rail down the left instead of the floating bar (with Settings on it).
    val rail = app.platform.mouseAndKeyboard
    val clearance = if (rail) 0.dp else FloatingTabBarClearance
    // Settings › Appearance › Hide the tab bar: the rail slides in over the list from the edge.
    val railHides = rail && LocalAppearance.current.autoHideRail
    val railReveal = remember { RailReveal() }
    val railHidden = rememberRailHidden(railReveal)
    Row(modifier.fillMaxSize().then(if (railHides) Modifier.revealsRail(railReveal, railHidden) else Modifier)) {
    if (rail) {
        HomeRail(
            selected = tab,
            onSelect = ::selectTab,
            onNew = { showNew = true },
            onSettings = onOpenSettings,
            onPickAccount = { pickAccountFor = it },
            crossed = crossed?.takeIf { it == tab && accountOf(it) != null },
            filtered = HomeTab.entries.filter { accountOf(it) != null }.toSet(),
            railHides = railHides,
            onToggleRail = { app.appearance.update { it.copy(autoHideRail = !it.autoHideRail) } },
            // F6 goes from here to the chat list, then to the open chat.
            modifier = Modifier.focusRegion(0).then(if (railHides) Modifier.hidingRail(railReveal, railHidden) else Modifier),
        )
    }
    Box(Modifier.weight(1f).fillMaxHeight().focusRegion(1)) {
        when (tab) {
            HomeTab.Chats -> ChatsTab(
                state = inboxState,
                selectedChat = selectedChat,
                onOpenChat = onOpenChat,
                onOpenSettings = onOpenSettings,
                onToggleFilter = inbox::toggleFilter,
                onClearFilters = inbox::clearFilters,
                onClearAccount = { inbox.setAccount(null) },
                onRespondToInvite = inbox::respondToInvite,
                onRelinkWhatsApp = onRelinkWhatsApp,
                bottomClearance = clearance,
                onLoadMore = inbox::loadMore,
                onSetFavourite = rememberPinWithLimit(inbox::setFavourite),
                onSetLowPriority = inbox::setLowPriority,
                snackbarHostState = snackbar,
                onOpenChatInfo = onOpenChatInfo,
                onOpenSpace = onOpenSpace,
                onOpenStatus = onOpenStatus,
                onPostStatus = onPostStatus,
                notices = notices,
                onSelectList = inbox::selectList,
                onRefreshLists = inbox::refreshLists,
            )
            HomeTab.Spaces -> SpacesTab(
                onOpenSpace = onOpenSpace,
                account = inboxState.accounts.firstOrNull { it.id == spacesAccount },
                accountId = spacesAccount,
                onClearAccount = { spacesAccount = null },
                bottomClearance = clearance,
            )
            HomeTab.Search -> SearchTab(
                selectedChat = selectedChat,
                // The desktop: the chat opens beside the chat list, which comes back for it.
                onOpenChat = { chat ->
                    onOpenChat(chat)
                    if (rail) selectTab(HomeTab.Chats)
                },
                bottomClearance = clearance,
                onOpenChatInfo = onOpenChatInfo,
                opening = searchOpenings,
            )
        }
        if (!rail) {
            FloatingTabBar(
                selected = tab,
                onSelect = ::selectTab,
                onNew = { showNew = true },
                onLongPress = { pickAccountFor = it },
                // Only while that tab still shows one account (its chip may have cleared it).
                crossed = crossed?.takeIf { it == tab && accountOf(it) != null },
                filtered = HomeTab.entries.filter { accountOf(it) != null }.toSet(),
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }
    }

    if (showNew) {
        AppPopup(onDismissRequest = { showNew = false }, scrollable = true) {
            Column(Modifier.padding(bottom = 24.dp)) {
                Text(
                    stringResource(Res.string.tab_new),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                )
                val close = { action: () -> Unit -> { showNew = false; action() } }
                NewAction(Icons.Default.Create, stringResource(Res.string.new_chat), stringResource(Res.string.new_chat_summary), close(onNewChat))
                NewAction(Icons.Default.AddCircle, stringResource(Res.string.new_room), stringResource(Res.string.new_room_summary), close { onCreateRoom(false) })
                NewAction(Icons.Default.Add, stringResource(Res.string.new_space), stringResource(Res.string.new_space_summary), close { onCreateRoom(true) })
                NewAction(Icons.Default.Search, stringResource(Res.string.room_directory), stringResource(Res.string.room_directory_summary), close(onRoomDirectory))
                NewAction(vectorResource(Res.drawable.ic_qr_scan), stringResource(Res.string.scan_title), stringResource(Res.string.scan_summary), close(onScanQr))
                NewAction(Icons.Default.Share, stringResource(Res.string.share_title), stringResource(Res.string.share_summary), close { showShare = true })
            }
        }
    }
    pickAccountFor?.let { forTab ->
        AccountFilterSheet(
            title = stringResource(if (forTab == HomeTab.Spaces) Res.string.filter_account_spaces else Res.string.filter_account_chats),
            accounts = inboxState.accounts,
            current = accountOf(forTab),
            onDismiss = { pickAccountFor = null },
            onPick = { id ->
                pickAccountFor = null
                setAccount(forTab, id)
                tab = forTab
                crossed = if (id != null) forTab else null
            },
        )
    }
    if (showShare) {
        ShareLinkSheet(core = core, accounts = inboxState.accounts, onDismiss = { showShare = false })
    }
}

@Composable
private fun NewAction(icon: ImageVector, title: String, summary: String, onClick: () -> Unit) {
    ListItem(
        supportingContent = { Text(summary) },
        leadingContent = { Icon(icon, contentDescription = null) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(onClick = onClick).padding(horizontal = 8.dp),
    ) { Text(title) }
}
