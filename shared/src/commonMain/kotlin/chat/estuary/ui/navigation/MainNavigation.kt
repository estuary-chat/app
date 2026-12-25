package chat.estuary.ui.navigation

import chat.estuary.ui.common.Shortcut
import chat.estuary.ui.common.FocusRegions
import androidx.compose.runtime.CompositionLocalProvider
import chat.estuary.ui.common.LocalFocusRegions
import chat.estuary.ui.common.ShortcutsSheet
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.estuary.platform.rememberChangingConfiguration
import chat.estuary.app.LocalApp
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.AnimatedContentTransitionScope.SlideDirection
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.navigation3.ListDetailSceneStrategy
import androidx.compose.material3.adaptive.navigation3.rememberListDetailSceneStrategy
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.EntryProviderScope
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import chat.estuary.core.ChatRef
import chat.estuary.core.ChatSummary
import chat.estuary.resources.*
import chat.estuary.ui.accounts.AddAccountScreen
import chat.estuary.ui.diagnostics.CoreDiagnosticsScreen
import chat.estuary.ui.create.CreateRoomScreen
import chat.estuary.ui.create.NewChatScreen
import chat.estuary.ui.create.RoomDirectoryScreen
import chat.estuary.ui.create.ScanQrScreen
import chat.estuary.ui.home.HomeScreen
import chat.estuary.ui.security.IncomingVerificationPrompt
import chat.estuary.ui.security.SecurityScreen
import chat.estuary.ui.settings.AppearanceScreen
import chat.estuary.ui.login.LoginScreen
import chat.estuary.ui.matrix.NotificationSettingsScreen
import chat.estuary.ui.matrix.QrLoginScreen
import chat.estuary.ui.matrix.SessionsScreen
import chat.estuary.ui.matrix.VerifyUserScreen
import chat.estuary.ui.settings.SettingsScreen
import chat.estuary.ui.spaces.SpaceScreen
import chat.estuary.ui.timeline.TimelineScreen
import chat.estuary.ui.whatsapp.WhatsAppLinkScreen
import kotlinx.coroutines.flow.filterNotNull
import chat.estuary.core.NetworkKind
import chat.estuary.ui.chatinfo.AccessScreen
import chat.estuary.ui.chatinfo.ChatInfoNavigation
import chat.estuary.ui.chatinfo.ChatInfoScreen
import chat.estuary.ui.chatinfo.GalleryScreen
import chat.estuary.ui.chatinfo.InviteScreen
import chat.estuary.ui.chatinfo.MembersScreen
import chat.estuary.ui.chatinfo.PermissionsScreen
import chat.estuary.ui.chatinfo.PrivacyScreen
import chat.estuary.ui.chatinfo.ProfileScreen
import chat.estuary.ui.chatinfo.SpaceRoomsScreen
import chat.estuary.ui.chatinfo.StarredScreen
import chat.estuary.ui.chatinfo.ThreadsScreen
import chat.estuary.app.takeNewMatrixAccount
import chat.estuary.ui.notices.NoticeActions
import chat.estuary.ui.reports.CrashPrompt
import chat.estuary.ui.reports.ReportScreen
import chat.estuary.ui.updates.UpdatePrompt
import kotlinx.coroutines.flow.combine
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.estuary.ui.settings.AboutScreen
import chat.estuary.ui.settings.PreferenceSection
import chat.estuary.ui.settings.PreferencesScreen
import chat.estuary.ui.settings.LicensesScreen
import chat.estuary.ui.share.ShareScreen
import chat.estuary.ui.status.StatusComposerScreen
import chat.estuary.ui.status.StatusViewerScreen
import chat.estuary.ui.share.deliverToChat
import chat.estuary.ui.timeline.EventsScreen
import chat.estuary.ui.settings.PacksScreen
import org.jetbrains.compose.resources.stringResource

/** Destinations of the app. */
sealed interface Route {
    /** Chats, Spaces and Search tabs. */
    data object Home : Route

    /** The chats of one space. */
    data class Space(val space: ChatRef, val name: String) : Route

    data object NewChat : Route

    data object Appearance : Route

    /** Verification and recovery of a Matrix account's device. */
    data class MatrixSecurity(val accountId: String) : Route

    /** The last step of signing in to a Matrix account: verifying this device. */
    data class VerifyAfterSignIn(val accountId: String) : Route

    /** A Matrix account's sessions (devices); [signOut]: one to ask about signing out. */
    data class MatrixSessions(val accountId: String, val signOut: String? = null) : Route

    /** A Matrix account's notification settings (push rules). */
    data class MatrixNotifications(val accountId: String) : Route

    /** Verify another Matrix user [userId] from account [accountId]. */
    data class VerifyUser(val accountId: String, val userId: String, val name: String?) : Route

    data class CreateRoom(val isSpace: Boolean, val parent: ChatRef? = null) : Route

    /** The rooms (groups) of a space (community). */
    data class SpaceRooms(val space: ChatRef) : Route

    data object RoomDirectory : Route

    data object ScanQr : Route

    /** Pick chats for what another app shared ([chat.estuary.app.AppRequests.activeShare]). */
    data object Share : Route

    data class Gallery(val chat: ChatRef) : Route

    /** Upcoming events in every chat. */
    data object Events : Route

    /** The user's Matrix emoji and sticker packs. */
    data object Packs : Route

    /** Starred messages of a chat, or of all (`null`). */
    data class Starred(val chat: ChatRef?) : Route

    data class Threads(val chat: ChatRef, val name: String) : Route

    data class Privacy(val accountId: String, val network: NetworkKind) : Route

    data object About : Route

    /** Settings › About › Report a problem; [crash]: what the app noted about a failure. */
    data class Report(val crash: String? = null) : Route

    /** One page of the preferences in Settings. */
    data class Preferences(val section: PreferenceSection) : Route
    data object Backup : Route

    /** Settings › MCP server (where the app has one). */
    data object Mcp : Route

    /** Settings › Storage, and one chat's downloads (`chatId` null: files of no known chat). */
    data object Storage : Route
    data class ChatStorage(val accountId: String, val chatId: String?, val title: String) : Route

    data object Licenses : Route

    /** WhatsApp status updates full screen, from [authorId]'s (of account [accountId]) on. */
    data class StatusViewer(val accountId: String, val authorId: String) : Route

    /** Posting a WhatsApp status update from account [accountId]. */
    data class StatusComposer(val accountId: String) : Route
    data class Chat(val chat: ChatRef, val name: String, val isDirect: Boolean) : Route
    data class Thread(val chat: ChatRef, val name: String, val rootEventId: String) : Route
    data class ChatInfo(val chat: ChatRef) : Route
    data class ChatMembers(val chat: ChatRef) : Route
    data class ChatPermissions(val chat: ChatRef) : Route
    data class ChatAccess(val chat: ChatRef) : Route
    data class ChatInvite(val chat: ChatRef) : Route
    data class Profile(val accountId: String, val network: NetworkKind) : Route
    data object Settings : Route
    data object Diagnostics : Route

    /** Choose which kind of account to add. */
    data object AddAccount : Route
    data object MatrixLogin : Route

    /** Sign in to Matrix with the QR code of another signed-in session. */
    data object MatrixQrLogin : Route

    /** Link a new WhatsApp account, or relink [relinkAccountId] after the phone unlinked it. */
    data class WhatsAppLink(val relinkAccountId: String? = null) : Route
}

/** A back stack. Kept in a ViewModel so it survives configuration changes. */
/** [then]: a screen on top of [startRoute] from the start (the share picker, when opened for a share). */
class NavViewModel(private val startRoute: Route, then: Route? = null) : ViewModel() {
    val backStack = mutableStateListOf(*listOfNotNull(startRoute, then).toTypedArray())

    /** Back to the start, e.g. when the navigation graph is shown again later. */
    fun reset() {
        backStack.clear()
        backStack.add(startRoute)
    }

    fun openChat(chat: ChatSummary) = openChat(Route.Chat(chat.chat, chat.name, chat.isDirect))

    /** Opening another chat replaces the open one instead of stacking chats. */
    fun openChat(route: Route.Chat) {
        // Coming from elsewhere (e.g. Settings): back to the chat list it was opened from.
        while (backStack.size > 1 && backStack.last().let { it !is Route.Chat && !it.isChatList }) {
            backStack.removeAt(backStack.lastIndex)
        }
        if (backStack.lastOrNull() is Route.Chat) {
            backStack[backStack.lastIndex] = route
        } else {
            backStack.add(route)
        }
    }

    /** A chat's info straight from a chat list (its avatar), in place of an open chat like [openChat]. */
    fun openChatInfo(chat: ChatRef) {
        while (backStack.size > 1 && !backStack.last().isChatList) backStack.removeAt(backStack.lastIndex)
        backStack.add(Route.ChatInfo(chat))
    }

    fun push(route: Route) {
        backStack.add(route)
    }

    /** [route] on top, brought there if it's open already (each screen is in the stack once). */
    fun show(route: Route) {
        if (backStack.lastOrNull() == route) return
        backStack.remove(route)
        backStack.add(route)
    }

    fun pop() {
        if (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
    }

    /** Leaves the add-account flow, back to where it was started. */
    fun finishAddAccount() {
        backStack.removeAll {
            it == Route.AddAccount || it == Route.MatrixLogin || it == Route.MatrixQrLogin || it is Route.WhatsAppLink
        }
        if (backStack.isEmpty()) backStack.add(startRoute)
    }
}

/**
 * The back stack for one navigation graph. It survives configuration changes, but starts afresh
 * when the graph leaves the screen for real (e.g. main → onboarding after signing out of the last
 * account), so coming back never lands on a stale screen.
 */
@Composable
private fun rememberNav(key: String, startRoute: Route, then: () -> Route? = { null }): NavViewModel {
    val nav: NavViewModel = viewModel(key = key) { NavViewModel(startRoute, then()) }
    val changingConfiguration = rememberChangingConfiguration()
    DisposableEffect(nav) {
        onDispose { if (!changingConfiguration()) nav.reset() }
    }
    return nav
}

/**
 * The app with at least one account. Inbox (list pane) + chat (detail pane): side by side on
 * large screens and unfolded foldables, one at a time on phones, with predictive back.
 */
@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
fun MainNavigation(modifier: Modifier = Modifier) {
    val app = LocalApp.current
    // Opened for a share from another app: the chat picker straight away, without drawing the
    // chat list first.
    val nav = rememberNav("nav:main", Route.Home) {
        val share = app.shareRequests.value
        if (share != null && share.target == null && app.consumeShare(share)) {
            app.activeShare = share
            Route.Share
        } else {
            // The first account, just signed in to: its verification, before anything else.
            app.takeNewMatrixAccount(app.core.state.value)?.let(Route::VerifyAfterSignIn)
        }
    }

    // Another Matrix account, just signed in to.
    LaunchedEffect(nav) {
        combine(app.core.state, app.matrixAccountsBefore) { state, _ -> state }.collect { state ->
            app.takeNewMatrixAccount(state)?.let {
                nav.finishAddAccount()
                nav.push(Route.VerifyAfterSignIn(it))
            }
        }
    }
    // Keyboard shortcuts (desktop) for screens of their own, and the list of them all.
    var shortcutsShown by remember { mutableStateOf(false) }
    // The parts of the window F6 goes between.
    val regions = remember { FocusRegions() }
    LaunchedEffect(nav) {
        app.shortcuts.collect { shortcut ->
            when (shortcut) {
                Shortcut.NewChat -> nav.push(Route.NewChat)
                Shortcut.Settings -> if (nav.backStack.lastOrNull() != Route.Settings) nav.push(Route.Settings)
                Shortcut.ShowShortcuts -> shortcutsShown = true
                Shortcut.NextRegion -> regions.cycle(1)
                Shortcut.PreviousRegion -> regions.cycle(-1)
                else -> Unit
            }
        }
    }
    if (shortcutsShown) ShortcutsSheet(onDismiss = { shortcutsShown = false })
    // Chats opened from notifications and conversation shortcuts.
    LaunchedEffect(nav) {
        app.openChatRequests.filterNotNull().collect { target ->
            if (app.consumeOpenChat(target)) {
                nav.openChat(Route.Chat(target.chat, target.name, target.isDirect))
            }
        }
    }
    // Shares from other apps: straight to the chat for Direct Share, else pick chats.
    LaunchedEffect(nav) {
        app.shareRequests.filterNotNull().collect { share ->
            if (!app.consumeShare(share)) return@collect
            val target = share.target
            if (target != null) {
                deliverToChat(app, target.chat, share)
                nav.openChat(Route.Chat(target.chat, target.name, target.isDirect))
            } else {
                app.activeShare = share
                nav.backStack.removeAll { it == Route.Share }
                nav.push(Route.Share)
            }
        }
    }
    // Questions of the app's own, one after another: not over signing in.
    if (nav.backStack.none { it is Route.VerifyAfterSignIn }) {
        app.platformSettings.StartupPrompts()
        val whatsNew by app.releaseNotes.pending.collectAsStateWithLifecycle()
        val crash by app.crashes.pending.collectAsStateWithLifecycle()
        when {
            whatsNew != null -> Unit
            crash != null -> CrashPrompt(onReport = { nav.show(Route.Report(it)) })
            else -> UpdatePrompt()
        }
    }
    // The screen that follows a verification: the one after signing in, if that's where the user is.
    val openSecurity = { accountId: String ->
        val afterSignIn = Route.VerifyAfterSignIn(accountId)
        nav.show(if (afterSignIn in nav.backStack) afterSignIn else Route.MatrixSecurity(accountId))
    }
    IncomingVerificationPrompt(
        onOpen = { accountId, otherUserId ->
            if (otherUserId == null) openSecurity(accountId) else nav.push(Route.VerifyUser(accountId, otherUserId, null))
        },
    )
    val noticeActions = remember(nav) {
        NoticeActions(
            openSecurity = openSecurity,
            signOutDevice = { accountId, deviceId -> nav.push(Route.MatrixSessions(accountId, signOut = deviceId)) },
        )
    }
    val listDetail = rememberListDetailSceneStrategy<Route>(
        paneExpansionDragHandle = if (app.platform.mouseAndKeyboard) {
            { state ->
                val interactionSource = remember { MutableInteractionSource() }
                val hovered by interactionSource.collectIsHoveredAsState()
                val dragWidth = 8.dp
                Box(
                    modifier = Modifier
                        .width(dragWidth)
                        .fillMaxHeight()
                        .pointerHoverIcon(app.platform.horizontalResizeCursor)
                        .hoverable(interactionSource)
                        .paneExpansionDraggable(
                            state = state,
                            minTouchTargetSize = dragWidth,
                            interactionSource = interactionSource,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (hovered) 0.75f else 0.3f))
                }
            }
        } else {
            null
        },
    )
    // The desktop: every other screen opens beside the list (in the detail pane), so the list and
    // its rail stay on the left (a phone or a narrow window shows one at a time either way).
    val pane: Map<String, Any> = if (app.platform.mouseAndKeyboard) ListDetailSceneStrategy.detailPane() else emptyMap()
    val selectedChat = (nav.backStack.lastOrNull { it is Route.Chat } as Route.Chat?)?.chat

    CompositionLocalProvider(LocalFocusRegions provides regions) {
    NavDisplay(
        backStack = nav.backStack,
        onBack = nav::pop,
        sceneStrategies = listOf(listDetail),
        entryDecorators = listOf(
            rememberSaveableStateHolderNavEntryDecorator(),
            rememberViewModelStoreNavEntryDecorator(),
        ),
        transitionSpec = { forward() },
        popTransitionSpec = { backward() },
        modifier = modifier,
        entryProvider = entryProvider {
            entry<Route.Home>(
                metadata = ListDetailSceneStrategy.listPane(detailPlaceholder = { NoChatSelected() }),
            ) {
                HomeScreen(
                    selectedChat = selectedChat,
                    onOpenChat = nav::openChat,
                    onOpenSpace = { space, name -> nav.push(Route.Space(space, name)) },
                    onOpenSettings = { nav.push(Route.Settings) },
                    onRelinkWhatsApp = { nav.push(Route.WhatsAppLink(it)) },
                    onNewChat = { nav.push(Route.NewChat) },
                    onCreateRoom = { nav.push(Route.CreateRoom(it)) },
                    onScanQr = { nav.push(Route.ScanQr) },
                    onRoomDirectory = { nav.push(Route.RoomDirectory) },
                    onOpenChatInfo = nav::openChatInfo,
                    onOpenStatus = { accountId, authorId -> nav.push(Route.StatusViewer(accountId, authorId)) },
                    onPostStatus = { nav.push(Route.StatusComposer(it)) },
                    notices = noticeActions,
                )
            }
            entry<Route.StatusViewer>(metadata = pane) { route ->
                StatusViewerScreen(route.accountId, route.authorId, onBack = nav::pop)
            }
            entry<Route.StatusComposer>(metadata = pane) { route ->
                StatusComposerScreen(route.accountId, onBack = nav::pop)
            }
            entry<Route.Space>(
                metadata = ListDetailSceneStrategy.listPane(detailPlaceholder = { NoChatSelected() }),
            ) { route ->
                SpaceScreen(
                    space = route.space,
                    name = route.name,
                    selectedChat = selectedChat,
                    onOpenChat = nav::openChat,
                    onOpenSpace = { space, name -> nav.push(Route.Space(space, name)) },
                    onBack = nav::pop,
                    onOpenInfo = { nav.push(Route.ChatInfo(route.space)) },
                    onOpenChatInfo = nav::openChatInfo,
                )
            }
            entry<Route.SpaceRooms>(metadata = pane) { route ->
                SpaceRoomsScreen(
                    space = route.space,
                    onBack = nav::pop,
                    onCreateRoom = { nav.push(Route.CreateRoom(isSpace = false, parent = route.space)) },
                )
            }
            entry<Route.NewChat>(metadata = pane) {
                NewChatScreen(onBack = nav::pop, onOpenChat = nav::openChat)
            }
            entry<Route.CreateRoom>(metadata = pane) { route ->
                CreateRoomScreen(
                    isSpace = route.isSpace,
                    parent = route.parent,
                    onBack = nav::pop,
                    onCreated = { created ->
                        if (route.isSpace) {
                            nav.pop()
                            nav.push(Route.Space(created.chat, created.name))
                        } else {
                            nav.openChat(created)
                        }
                    },
                )
            }
            entry<Route.RoomDirectory>(metadata = pane) {
                RoomDirectoryScreen(
                    onBack = nav::pop,
                    onOpenChat = nav::openChat,
                    onOpenSpace = { space, name ->
                        nav.pop()
                        nav.push(Route.Space(space, name))
                    },
                )
            }
            entry<Route.ScanQr>(metadata = pane) {
                ScanQrScreen(onBack = nav::pop, onOpenChat = nav::openChat)
            }
            entry<Route.Share>(metadata = pane) {
                ShareScreen(onBack = nav::pop, onOpenChat = nav::openChat)
            }
            entry<Route.Chat>(metadata = ListDetailSceneStrategy.detailPane()) { route ->
                TimelineScreen(
                    chat = route.chat,
                    name = route.name,
                    isDirect = route.isDirect,
                    onBack = nav::pop,
                    onOpenThread = { root -> nav.push(Route.Thread(route.chat, route.name, root)) },
                    onOpenInfo = { nav.push(Route.ChatInfo(route.chat)) },
                    onOpenThreads = { nav.push(Route.Threads(route.chat, route.name)) },
                    onVerifyUser = { userId, name -> nav.push(Route.VerifyUser(route.chat.accountId, userId, name)) },
                    onVerifyDevice = { openSecurity(route.chat.accountId) },
                )
            }
            entry<Route.ChatInfo>(metadata = ListDetailSceneStrategy.detailPane()) { route ->
                ChatInfoScreen(
                    route.chat,
                    object : ChatInfoNavigation {
                        override fun members(chat: ChatRef) = nav.push(Route.ChatMembers(chat))
                        override fun permissions(chat: ChatRef) = nav.push(Route.ChatPermissions(chat))
                        override fun access(chat: ChatRef) = nav.push(Route.ChatAccess(chat))
                        override fun invite(chat: ChatRef) = nav.push(Route.ChatInvite(chat))
                        override fun rooms(chat: ChatRef) = nav.push(Route.SpaceRooms(chat))
                        override fun createIn(chat: ChatRef) = nav.push(Route.CreateRoom(isSpace = false, parent = chat))
                        override fun gallery(chat: ChatRef) = nav.push(Route.Gallery(chat))
                        override fun storage(chat: ChatRef, title: String) = nav.push(Route.ChatStorage(chat.accountId, chat.id, title))
                        override fun starred(chat: ChatRef) = nav.push(Route.Starred(chat))
                        override fun threads(chat: ChatRef) = nav.push(Route.Threads(chat, ""))
                        override fun verifyUser(accountId: String, userId: String, name: String) =
                            nav.push(Route.VerifyUser(accountId, userId, name))
                        override fun back() = nav.pop()
                        override fun left() {
                            nav.pop()
                            // And the chat or space it was opened from (not a chat list, where
                            // it opens from a chat's avatar).
                            val from = nav.backStack.last()
                            if ((from is Route.Chat && from.chat == route.chat) || (from is Route.Space && from.space == route.chat)) nav.pop()
                        }
                    },
                )
            }
            entry<Route.ChatMembers>(metadata = ListDetailSceneStrategy.detailPane()) { route ->
                MembersScreen(route.chat, onBack = nav::pop, onInvite = { nav.push(Route.ChatInvite(route.chat)) })
            }
            entry<Route.ChatPermissions>(metadata = ListDetailSceneStrategy.detailPane()) { route ->
                if (route.chat.network == NetworkKind.WHATS_APP) {
                    chat.estuary.ui.chatinfo.WhatsAppPermissionsScreen(route.chat, onBack = nav::pop)
                } else {
                    PermissionsScreen(route.chat, onBack = nav::pop)
                }
            }
            entry<Route.ChatAccess>(metadata = ListDetailSceneStrategy.detailPane()) { route ->
                AccessScreen(route.chat, onBack = nav::pop)
            }
            entry<Route.ChatInvite>(metadata = ListDetailSceneStrategy.detailPane()) { route ->
                InviteScreen(route.chat, onDone = nav::pop)
            }
            entry<Route.Profile>(metadata = pane) { route ->
                ProfileScreen(route.accountId, route.network, onBack = nav::pop)
            }
            entry<Route.Thread>(metadata = ListDetailSceneStrategy.detailPane()) { route ->
                TimelineScreen(
                    chat = route.chat,
                    name = route.name,
                    isDirect = false,
                    onBack = nav::pop,
                    threadRoot = route.rootEventId,
                    onVerifyUser = { userId, name -> nav.push(Route.VerifyUser(route.chat.accountId, userId, name)) },
                    onVerifyDevice = { openSecurity(route.chat.accountId) },
                )
            }
            entry<Route.Settings>(metadata = pane) {
                SettingsScreen(
                    onBack = nav::pop,
                    onAddAccount = { nav.push(Route.AddAccount) },
                    onRelinkWhatsApp = { nav.push(Route.WhatsAppLink(it)) },
                    onOpenDiagnostics = { nav.push(Route.Diagnostics) },
                    onOpenAppearance = { nav.push(Route.Appearance) },
                    onOpenSecurity = { nav.push(Route.MatrixSecurity(it)) },
                    onOpenProfile = { id, network -> nav.push(Route.Profile(id, network)) },
                    onOpenPrivacy = { id, network -> nav.push(Route.Privacy(id, network)) },
                    onOpenNotifications = { nav.push(Route.MatrixNotifications(it)) },
                    onOpenStarred = { nav.push(Route.Starred(null)) },
                    onOpenEvents = { nav.push(Route.Events) },
                    onOpenPacks = { nav.push(Route.Packs) },
                    onOpenAbout = { nav.push(Route.About) },
                    onOpenPreferences = { nav.push(Route.Preferences(it)) },
                    onOpenBackup = { nav.push(Route.Backup) },
                    onOpenStorage = { nav.push(Route.Storage) },
                    onOpenMcp = { nav.push(Route.Mcp) },
                )
            }
            entry<Route.Mcp>(metadata = pane) {
                chat.estuary.ui.settings.McpScreen(onBack = nav::pop)
            }
            entry<Route.Storage>(metadata = pane) {
                chat.estuary.ui.settings.StorageScreen(
                    onBack = nav::pop,
                    onOpenChat = { account, chatId, title -> nav.push(Route.ChatStorage(account, chatId, title)) },
                )
            }
            entry<Route.ChatStorage>(metadata = pane) { route ->
                chat.estuary.ui.settings.ChatStorageScreen(route.accountId, route.chatId, route.title, onBack = nav::pop)
            }
            entry<Route.Preferences>(metadata = pane) { route ->
                PreferencesScreen(route.section, onBack = nav::pop)
            }
            entry<Route.About>(metadata = pane) {
                AboutScreen(onBack = nav::pop, onOpenLicenses = { nav.push(Route.Licenses) }, onReport = { nav.push(Route.Report()) })
            }
            entry<Route.Report>(metadata = pane) { route ->
                ReportScreen(route.crash, onBack = nav::pop)
            }
            entry<Route.Licenses>(metadata = pane) {
                LicensesScreen(onBack = nav::pop)
            }
            entry<Route.Privacy>(metadata = pane) { route ->
                PrivacyScreen(route.accountId, route.network, onBack = nav::pop)
            }
            entry<Route.Gallery>(metadata = ListDetailSceneStrategy.detailPane()) { route ->
                GalleryScreen(
                    route.chat,
                    onBack = nav::pop,
                    onJump = { eventId ->
                        // Back to the chat, at that message.
                        while (nav.backStack.size > 1 && nav.backStack.last() !is Route.Chat) nav.pop()
                        app.pendingFocus.value = route.chat to eventId
                    },
                )
            }
            entry<Route.Packs>(metadata = ListDetailSceneStrategy.detailPane()) {
                PacksScreen(onBack = nav::pop)
            }
            entry<Route.Events>(metadata = ListDetailSceneStrategy.detailPane()) {
                EventsScreen(
                    onBack = nav::pop,
                    onOpen = { item ->
                        nav.openChat(Route.Chat(item.chat, item.chatName, !item.chat.id.endsWith("@g.us")))
                        app.pendingFocus.value = item.chat to item.eventId
                    },
                )
            }
            entry<Route.Starred>(metadata = ListDetailSceneStrategy.detailPane()) { route ->
                StarredScreen(
                    route.chat,
                    onBack = nav::pop,
                    onOpen = { message ->
                        if (route.chat != null) {
                            while (nav.backStack.size > 1 && nav.backStack.last() !is Route.Chat) nav.pop()
                        } else {
                            nav.openChat(Route.Chat(message.chat, message.chatName ?: message.chat.id, false))
                        }
                        app.pendingFocus.value = message.chat to message.eventId
                    },
                )
            }
            entry<Route.Threads>(metadata = ListDetailSceneStrategy.detailPane()) { route ->
                ThreadsScreen(
                    route.chat,
                    onBack = nav::pop,
                    onOpenThread = { root -> nav.push(Route.Thread(route.chat, route.name, root)) },
                )
            }
            entry<Route.Appearance>(metadata = pane) {
                AppearanceScreen(onBack = nav::pop)
            }
            entry<Route.MatrixSecurity>(metadata = pane) { route ->
                SecurityScreen(
                    accountId = route.accountId,
                    onBack = nav::pop,
                    onOpenSessions = { nav.push(Route.MatrixSessions(route.accountId)) },
                )
            }
            entry<Route.VerifyAfterSignIn>(metadata = pane) { route ->
                SecurityScreen(accountId = route.accountId, onBack = nav::pop, afterSignIn = true)
            }
            entry<Route.MatrixSessions>(metadata = pane) { route ->
                SessionsScreen(
                    accountId = route.accountId,
                    onBack = nav::pop,
                    onVerify = { openSecurity(route.accountId) },
                    signOut = route.signOut,
                )
            }
            entry<Route.MatrixNotifications>(metadata = pane) { route ->
                NotificationSettingsScreen(accountId = route.accountId, onBack = nav::pop)
            }
            entry<Route.VerifyUser>(metadata = ListDetailSceneStrategy.detailPane()) { route ->
                VerifyUserScreen(accountId = route.accountId, userId = route.userId, name = route.name, onBack = nav::pop)
            }
            entry<Route.Diagnostics>(metadata = pane) {
                CoreDiagnosticsScreen(onBack = nav::pop)
            }
            addAccountEntries(nav, canLeave = true, pane)
        },
    )
    }
}

/** The app without accounts: choose a network and sign in. */
@Composable
fun OnboardingNavigation(modifier: Modifier = Modifier) {
    val nav = rememberNav("nav:onboarding", Route.AddAccount)

    NavDisplay(
        backStack = nav.backStack,
        onBack = nav::pop,
        entryDecorators = listOf(
            rememberSaveableStateHolderNavEntryDecorator(),
            rememberViewModelStoreNavEntryDecorator(),
        ),
        transitionSpec = { forward() },
        popTransitionSpec = { backward() },
        modifier = modifier,
        // Once an account exists the app root switches to MainNavigation by itself.
        entryProvider = entryProvider { addAccountEntries(nav, canLeave = false, emptyMap()) },
    )
}

/** The add-account flow. [canLeave]: whether there is somewhere to go back to from its start. */
private fun EntryProviderScope<Route>.addAccountEntries(nav: NavViewModel, canLeave: Boolean, pane: Map<String, Any>) {
    entry<Route.AddAccount>(metadata = pane) {
        // First run: a backup from the old device can be restored instead (where there are backups).
        val backups = LocalApp.current.backup != null
        AddAccountScreen(
            onBack = if (canLeave) nav::pop else null,
            onMatrix = { nav.push(Route.MatrixLogin) },
            onWhatsApp = { nav.push(Route.WhatsAppLink()) },
            onRestore = if (canLeave || !backups) null else { { nav.push(Route.Backup) } },
        )
    }
    entry<Route.Backup>(metadata = pane) {
        chat.estuary.ui.settings.BackupScreen(onBack = nav::pop)
    }
    entry<Route.MatrixLogin>(metadata = pane) {
        LoginScreen(
            onBack = nav::pop,
            onSignedIn = nav::finishAddAccount,
            onQrLogin = { nav.push(Route.MatrixQrLogin) },
        )
    }
    entry<Route.MatrixQrLogin>(metadata = pane) {
        QrLoginScreen(onBack = nav::pop, onSignedIn = nav::finishAddAccount)
    }
    entry<Route.WhatsAppLink>(metadata = pane) { route ->
        WhatsAppLinkScreen(
            onBack = nav::pop,
            onLinked = nav::finishAddAccount,
            relinkAccountId = route.relinkAccountId,
        )
    }
}

@Composable
private fun NoChatSelected() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(
            stringResource(Res.string.inbox_no_selection),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Routes that show a list of chats (chats opened from them go next to them). */
private val Route.isChatList: Boolean
    get() = this == Route.Home || this is Route.Space

/*
 * Screen changes: the new screen slides in a little from the end as it fades in, over the old one,
 * which stays put; back runs it in reverse (the screen being left is kept on top by NavDisplay).
 * The screen underneath stays still and opaque, so the window behind never shows. Navigation's
 * own default was a 700 ms cross-fade, which drew both screens for most of a second on every tap
 * and made the app feel slow. The predictive back gesture keeps its own.
 */
private fun <T> AnimatedContentTransitionScope<T>.forward(): ContentTransform =
    (slideIntoContainer(SlideDirection.Start, tween(NAV_MS, easing = FastOutSlowInEasing)) { it / NAV_SHARE } +
        fadeIn(tween(NAV_FADE_MS))) togetherWith ExitTransition.KeepUntilTransitionsFinished

private fun <T> AnimatedContentTransitionScope<T>.backward(): ContentTransform =
    EnterTransition.None togetherWith
        (slideOutOfContainer(SlideDirection.End, tween(NAV_MS, easing = FastOutSlowInEasing)) { it / NAV_SHARE } +
            fadeOut(tween(NAV_FADE_MS)))

private const val NAV_MS = 250
private const val NAV_FADE_MS = 200

/** How far the screen on top moves: this fraction (1/n) of the width. */
private const val NAV_SHARE = 8
