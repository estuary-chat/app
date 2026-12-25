package chat.estuary.ui.timeline

import chat.estuary.ui.chatinfo.ChoiceDialog
import chat.estuary.prefs.AppPrefsStore
import chat.estuary.prefs.DoubleTap
import chat.estuary.prefs.ReplySwipe
import chat.estuary.ui.common.SwipeToReplyArrow
import chat.estuary.ui.common.swipeToReply
import chat.estuary.ui.emoji.EmojiPrefs
import chat.estuary.widgets.WidgetMode
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsTopHeight
import chat.estuary.widgets.WidgetsViewModel
import androidx.compose.foundation.layout.navigationBarsPadding
import chat.estuary.ui.common.ScaffoldPadding
import chat.estuary.ui.common.onSecondaryClick
import chat.estuary.ui.channels.ChannelBar
import chat.estuary.ui.channels.compactCount
import chat.estuary.ui.common.Shortcut
import chat.estuary.platform.AcceptKeyboardImages
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import chat.estuary.ui.common.UiText
import chat.estuary.ui.common.with
import chat.estuary.platform.toast
import chat.estuary.app.LocalApp
import chat.estuary.platform.AppPermission
import chat.estuary.platform.MediaChoice
import chat.estuary.platform.localWeekdayDateText
import chat.estuary.platform.rememberCameraCapture
import chat.estuary.platform.rememberDocumentPicker
import chat.estuary.platform.rememberMediaPicker
import chat.estuary.platform.rememberPermission
import chat.estuary.platform.rememberPhoneNumberPicker
import chat.estuary.ui.common.AppBackHandler
import chat.estuary.platform.IncognitoKeyboard
import chat.estuary.resources.*
import chat.estuary.ui.common.MemberTag
import chat.estuary.ui.common.SheetDialog
import chat.estuary.ui.common.AppPopup
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.runtime.derivedStateOf
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.hoverable
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.foundation.focusGroup
import androidx.compose.runtime.CompositionLocalProvider
import chat.estuary.ui.media.LocalMessageGestures
import chat.estuary.ui.media.MessageGestures
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateListOf
import chat.estuary.core.CallOutcome
import chat.estuary.core.ImagePack
import chat.estuary.core.PackImage
import chat.estuary.ui.emoji.EmojiData
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.material.icons.filled.Edit
import androidx.compose.foundation.combinedClickable
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Search
import androidx.compose.ui.graphics.Color
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.LocalContentColor
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.IntOffset
import chat.estuary.core.ReadReceipt
import chat.estuary.core.ReplyPreview
import chat.estuary.ui.common.SendingClock
import chat.estuary.ui.common.eventContentText
import chat.estuary.ui.theme.BubbleColor
import chat.estuary.ui.theme.LocalAppearance
import chat.estuary.ui.theme.MessageTimes
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.estuary.core.ChatRef
import chat.estuary.core.EventContent
import chat.estuary.core.FormattedText
import chat.estuary.core.EventResponse
import chat.estuary.scheduled.ScheduledMessage
import chat.estuary.core.MessageBody
import chat.estuary.core.UndecryptableReason
import chat.estuary.core.SendState
import chat.estuary.core.TimelineEvent
import chat.estuary.core.TypingActivity
import chat.estuary.notifications.ChatTarget
import chat.estuary.ui.common.InitialsAvatar
import chat.estuary.ui.common.LocalAccountLooks
import chat.estuary.privacy.LockedChatGate
import chat.estuary.ui.common.chatTitleStyle
import chat.estuary.ui.common.coreViewModel
import chat.estuary.ui.common.formatDateDivider
import chat.estuary.ui.common.formatTime
import chat.estuary.ui.common.identityTextColor
import chat.estuary.ui.common.messageBodyText
import chat.estuary.ui.common.stateChangeText
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import chat.estuary.core.CoreException
import chat.estuary.core.userMessage
import androidx.compose.foundation.gestures.animateScrollBy
import chat.estuary.ui.common.focusRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import chat.estuary.core.EditVersion
import chat.estuary.core.Member
import chat.estuary.core.Mention
import chat.estuary.core.NetworkKind
import chat.estuary.media.Recording
import chat.estuary.ui.media.MediaContent
import chat.estuary.ui.media.MediaViewer
import chat.estuary.ui.media.CaptionMentions
import chat.estuary.ui.media.SendMediaDialog
import chat.estuary.ui.media.ViewerActions
import chat.estuary.ui.media.ViewerItem
import chat.estuary.ui.media.formatDuration
import chat.estuary.ui.media.sendDrafts
import chat.estuary.ui.media.sendKeyboardContent
import chat.estuary.ui.media.keyboardImageIsPhoto
import chat.estuary.widgets.WidgetPicker
import chat.estuary.widgets.WidgetsBar
import chat.estuary.widgets.WidgetsLayout
import chat.estuary.widgets.widgetRequests
import chat.estuary.widgets.rememberWidgetOpener
import chat.estuary.widgets.rememberWidgets
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOf
import chat.estuary.ui.media.sendVoice
import com.mohamedrejeb.richeditor.annotation.ExperimentalRichTextApi
import com.mohamedrejeb.richeditor.model.RichTextState
import com.mohamedrejeb.richeditor.ui.BasicRichTextEditor

/**
 * One chat. [onBack] is null where there is nowhere to go back to (inside a bubble).
 * [inBubble]: shown in an Android conversation bubble rather than the app.
 */
@Composable
fun TimelineScreen(
    chat: ChatRef,
    name: String,
    isDirect: Boolean,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    inBubble: Boolean = false,
    /** Show this thread (its first message's event id) instead of the whole chat. */
    threadRoot: String? = null,
    onOpenThread: ((String) -> Unit)? = null,
    onOpenInfo: (() -> Unit)? = null,
    /** Matrix: the room's list of threads. */
    onOpenThreads: (() -> Unit)? = null,
    /** Matrix: verify a person (from their profile): their user ID and name. */
    onVerifyUser: ((userId: String, name: String?) -> Unit)? = null,
    /** Matrix: verify this device (from a message that can't be read until then). */
    onVerifyDevice: (() -> Unit)? = null,
) {
    val prefs by (LocalApp.current).prefs.prefs.collectAsStateWithLifecycle()
    // A locked chat asks first (opened from a notification, shortcut, link or bubble).
    LockedChatGate(chat) {
        // Privacy: keyboards don't learn from the composer, search, captions, … of the chat.
        IncognitoKeyboard(enabled = prefs.incognitoKeyboard) {
            TimelineContent(
                chat = chat,
                name = name,
                isDirect = isDirect,
                onBack = onBack,
                modifier = modifier,
                inBubble = inBubble,
                threadRoot = threadRoot,
                onOpenThread = onOpenThread,
                onOpenInfo = onOpenInfo,
                onOpenThreads = onOpenThreads,
                onVerifyUser = onVerifyUser,
                onVerifyDevice = onVerifyDevice,
            )
        }
    }
}

/** Which messages Estuary can't show leave a note in a chat on [network]: as the user chose, now and later. */
private fun unsupportedShown(network: NetworkKind, store: AppPrefsStore, widgets: WidgetsViewModel?): Flow<UnsupportedShown> =
    if (network == NetworkKind.WHATS_APP) {
        store.prefs.map { UnsupportedShown(it.showUnsupportedWhatsApp) }
    } else {
        store.prefs.combine(widgets?.dataTypes ?: flowOf(emptySet())) { prefs, types ->
            UnsupportedShown(prefs.showUnsupportedMatrix, prefs.hiddenEventTypes, if (prefs.hideWidgetData) types else emptySet())
        }
    }.distinctUntilChanged()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimelineContent(
    chat: ChatRef,
    name: String,
    isDirect: Boolean,
    onBack: (() -> Unit)?,
    modifier: Modifier,
    inBubble: Boolean,
    threadRoot: String?,
    onOpenThread: ((String) -> Unit)?,
    onOpenInfo: (() -> Unit)?,
    onOpenThreads: (() -> Unit)?,
    onVerifyUser: ((userId: String, name: String?) -> Unit)?,
    onVerifyDevice: (() -> Unit)?,
) {
    val platform = LocalApp.current.platform
    val prefsStore = (LocalApp.current).prefs
    val app = LocalApp.current
    // Matrix rooms' widgets; not in a thread's own screen.
    val widgets = if (threadRoot == null) rememberWidgets(chat) else null
    val viewModel = coreViewModel(key = "timeline:${chat.accountId}:${chat.id}:${threadRoot.orEmpty()}") {
        TimelineViewModel(
            it,
            app.appScope,
            chat,
            isDirect,
            threadRoot,
            showRoomEvents = prefsStore.prefs.map { p -> p.showRoomEvents },
            unsupported = unsupportedShown(chat.network, prefsStore, widgets),
        )
    }
    LaunchedEffect(viewModel) {
        // Read from the moment it opens, also when it's closed before its messages have loaded.
        viewModel.markAsRead()
        viewModel.refreshDetails()
    }
    val hasLeft by viewModel.hasLeft.collectAsStateWithLifecycle()
    val state by viewModel.state.collectAsStateWithLifecycle()
    // The composer's keys asking the message list for a page, or the highlighted message's actions.
    val listRequests = remember(viewModel) { ListRequests() }
    // The message the keyboard is on (↑ from the composer), while it's still there.
    val keyboardTarget = remember(state.rows, state.keyboardTarget) {
        state.keyboardTarget?.let { key -> state.rows?.firstOrNull { it.key == key }?.let(::targetEvent) }
    }
    val snackbar = remember { SnackbarHostState() }
    val prefs by prefsStore.prefs.collectAsStateWithLifecycle()

    var forwarding by remember { mutableStateOf<List<TimelineEvent>?>(null) }
    var showPins by remember { mutableStateOf(false) }
    var showScheduled by remember { mutableStateOf(false) }
    val held by viewModel.held.collectAsStateWithLifecycle()
    if (showScheduled) {
        ScheduledSheet(chat, held = held, onUnschedule = viewModel::unschedule) { showScheduled = false }
    }

    // Attachments: pick, preview (captions, editing, HD), then send in the background.
    var attaching by remember { mutableStateOf(false) }
    // WhatsApp: a new call link, voice or video, into the message box.
    var makingCallLink by remember { mutableStateOf(false) }
    var creatingPoll by remember { mutableStateOf(false) }
    var creatingEvent by remember { mutableStateOf(false) }
    if (creatingEvent) {
        CreateEventDialog(
            onDismiss = { creatingEvent = false },
            onCreate = { event ->
                creatingEvent = false
                viewModel.sendEvent(event)
            },
        )
    }
    if (creatingPoll) {
        CreatePollDialog(
            whatsApp = chat.network == NetworkKind.WHATS_APP,
            onDismiss = { creatingPoll = false },
            onCreate = { poll ->
                creatingPoll = false
                viewModel.sendPoll(poll)
            },
            draftKey = Drafts.key(chat),
        )
    }
    var picked by remember { mutableStateOf<List<String>?>(null) }
    // Answers to a WhatsApp community's announcements: text only, until it's known that phones
    // show anything else sent as one.
    val textOnly = chat.network == NetworkKind.WHATS_APP && threadRoot != null
    val keyboardImages = rememberCoroutineScope()
    val widgetOpener = widgets?.let { rememberWidgetOpener(it) }
    val roomWidgets = widgets?.widgets?.collectAsStateWithLifecycle()
    val widgetsManaged = widgets?.canManage?.collectAsStateWithLifecycle()
    var pickingWidget by remember { mutableStateOf(false) }
    if (pickingWidget && widgets != null && widgetOpener != null) {
        WidgetPicker(widgets, widgetOpener) { pickingWidget = false }
    }
    // Opened from the chat's info, or its chip asked back.
    LaunchedEffect(widgetOpener) {
        widgetOpener?.let { opener -> widgetRequests.filterNotNull().collect { opener.take(it) } }
    }
    var sharingLocation by remember { mutableStateOf(false) }
    val locationPermission = rememberPermission(AppPermission.Location) { granted -> if (granted) sharingLocation = true }
    val pickContact = rememberPhoneNumberPicker { contactName, number -> viewModel.sendContact(contactName, number) }
    if (sharingLocation) {
        val onSendPlace: (Double, Double, String?) -> Unit = { latitude, longitude, placeName ->
            sharingLocation = false
            viewModel.sendLocation(latitude, longitude, placeName)
        }
        val onShareLive: ((Long) -> Unit)? = if (chat.network == NetworkKind.MATRIX && threadRoot == null && app.liveLocation.available) {
            { ms ->
                sharingLocation = false
                app.liveLocation.start(chat, ms)
            }
        } else {
            null
        }
        // The map loads tiles from OpenFreeMap: only with map previews on.
        val maps = (LocalApp.current).prefs.prefs
            .collectAsStateWithLifecycle().value.mapPreviews
        if (maps && app.maps.canPick) {
            LocationPicker(onDismiss = { sharingLocation = false }, onSend = onSendPlace, onShareLive = onShareLive)
        } else {
            ShareLocationDialog(onDismiss = { sharingLocation = false }, onSend = onSendPlace, onShareLive = onShareLive)
        }
    }
    var pickedCaption by remember { mutableStateOf<String?>(null) }
    var sharedText by remember { mutableStateOf<String?>(null) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    // Ctrl+F (desktop): search this chat.
    LaunchedEffect(Unit) {
        app.shortcuts.collect { if (it == Shortcut.SearchInChat) searchOpen = true }
    }
    val searchState = rememberTextFieldState()
    val searchText = searchState.text.toString()
    LaunchedEffect(searchText, searchOpen) {
        if (!searchOpen) return@LaunchedEffect
        kotlinx.coroutines.delay(300)
        viewModel.search(searchText)
    }
    var profile by remember { mutableStateOf<Triple<String, String?, String?>?>(null) }
    // The formatting bar under the composer (toggled from the attach sheet).
    var formatting by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(chat, threadRoot) {
        if (threadRoot == null) app.takePrivateReply(chat)?.let(viewModel::setPrivateReply)
    }
    val liveShares by app.liveLocation.active.collectAsStateWithLifecycle()
    // Matrix links (people, rooms, messages) open here instead of the browser.
    val matrixLinks = remember(chat) {
        if (chat.network != NetworkKind.MATRIX) {
            null
        } else {
            MatrixLinkHandler { link ->
                when (link) {
                    is MatrixLink.User -> profile = Triple(link.userId, null, null)
                    is MatrixLink.Room -> openMatrixRoom(app, chat.accountId, link.address(), null)
                    is MatrixLink.Event -> if (link.room == chat.id) {
                        app.pendingFocus.value = chat to link.eventId
                    } else {
                        openMatrixRoom(app, chat.accountId, link.address(), link.eventId)
                    }
                }
                true
            }
        }
    }
    // Shared from another app to this chat: files to the send preview, text to the composer.
    val pendingShares by app.pendingShares.collectAsStateWithLifecycle()
    LaunchedEffect(pendingShares[chat], threadRoot, inBubble) {
        if (threadRoot != null || inBubble) return@LaunchedEffect
        val share = app.takePendingShare(chat) ?: return@LaunchedEffect
        if (share.uris.isNotEmpty()) {
            pickedCaption = share.text
            picked = share.uris
        } else {
            sharedText = share.text
        }
    }
    val pickMedia = rememberMediaPicker(MediaChoice.ImagesAndVideos, max = 30) { uris -> if (uris.isNotEmpty()) picked = uris }
    val pickFiles = rememberDocumentPicker(multiple = true) { uris -> if (uris.isNotEmpty()) picked = uris }
    val camera = rememberCameraCapture { uri -> picked = listOf(uri) }
    if (textOnly && (attaching || picked != null)) {
        LaunchedEffect(Unit) {
            attaching = false
            picked = null
            platform.toast(Res.string.announcement_text_only)
        }
    } else if (attaching) {
        AttachSheet(
            onDismiss = { attaching = false },
            onGallery = pickMedia,
            onCamera = camera?.let { it::photo },
            onVideo = camera?.let { it::video },
            onFile = pickFiles,
            onPoll = { creatingPoll = true },
            // WhatsApp's phones now keep events outside the chat (they send invites to them), and
            // don't show the kind of event Estuary can send: so none is offered until that works.
            onEvent = null,
            onLocation = { if (locationPermission.granted) sharingLocation = true else locationPermission.request() },
            formattingShown = formatting,
            onFormatting = { formatting = !formatting },
            onContact = pickContact,
            onCallLink = if (chat.network == NetworkKind.WHATS_APP && threadRoot == null) ({ makingCallLink = true }) else null,
            // Rooms with widgets, or where the user may add one.
            onWidgets = if (roomWidgets?.value.isNullOrEmpty() && widgetsManaged?.value != true) {
                null
            } else {
                { pickingWidget = true }
            },
        )
    }
    if (makingCallLink) {
        ChoiceDialog(
            title = stringResource(Res.string.call_link_new_title),
            options = listOf(stringResource(Res.string.call_voice), stringResource(Res.string.call_video)),
            selected = -1,
            onDismiss = { makingCallLink = false },
        ) { i ->
            makingCallLink = false
            app.appScope.launch {
                try {
                    val link = app.core.get().whatsappCreateCallLink(chat.accountId, video = i == 1)
                    withContext(Dispatchers.Main) { sharedText = link }
                } catch (e: CoreException) {
                    platform.toast(e.userMessage(), long = true)
                }
            }
        }
    }
    picked?.takeIf { !textOnly }?.let { uris ->
        SendMediaDialog(
            uris = uris,
            caption = pickedCaption,
            mentionsIn = CaptionMentions(chat.accountId, viewModel::members, chat.network == NetworkKind.WHATS_APP, isDirect),
            onDismiss = {
                picked = null
                pickedCaption = null
            },
            onSend = { drafts, hd ->
                picked = null
                pickedCaption = null
                sendDrafts(app, chat, drafts, hd, viewModel.takeReply(), threadRoot)
            },
        )
    }
    val target = remember(chat, name, isDirect) { ChatTarget(chat, name, isDirect) }
    // Slash commands that do something in the chat (SlashActions.kt).
    val slashActions = rememberSlashActions(
        chat = chat,
        viewModel = viewModel,
        replyTo = state.replyTo,
        onProfile = { id -> profile = Triple(id, null, null) },
        onLeft = { onBack?.invoke() },
        onAttach = { attaching = true },
        onSearch = { searchOpen = true },
        onCall = { video ->
            app.calls.canCall(chat, isDirect).also { can -> if (can) app.calls.start(chat, name, isDirect, video) }
        },
    )
    // WhatsApp groups: "@" suggests contacts who aren't in the group too.
    val outsiders = rememberOutsiderMentions(chat, isDirect, viewModel)

    // While on screen, the chat gets no notifications and its current one goes away.
    LifecycleResumeEffect(target) {
        app.setChatVisible(chat, true)
        app.chatWindows.clearNotification(target)
        onPauseOrDispose { app.setChatVisible(chat, false) }
    }

    LaunchedEffect(state.error) {
        state.error?.let {
            snackbar.showSnackbar(it)
            viewModel.dismissError()
        }
    }

    AppBackHandler(enabled = app.platform.mouseAndKeyboard && state.selected.isNotEmpty(), onBack = viewModel::clearSelection)
    WidgetsLayout(widgets, widgetOpener, modifier) {
    Scaffold(
        // Files dragged onto the chat (desktop): the same screen as attaching them.
        modifier = Modifier.dropToSend { picked = it },
        topBar = {
            // A pinned widget may be in the chat's bar's place.
            val openWidget = widgets?.open?.collectAsStateWithLifecycle()?.value
            val barCovered = openWidget != null && openWidget.mode == WidgetMode.Pinned && openWidget.coversTopBar
            Column {
            if (state.selected.isNotEmpty()) {
                val selectedEvents = viewModel.selectedEvents()
                SelectionBar(
                    count = state.selected.size,
                    canDelete = selectedEvents.all { it.canDelete },
                    onClose = viewModel::clearSelection,
                    onCopy = {
                        copyMessages(app.platform, viewModel.selectedEvents())
                        viewModel.clearSelection()
                    },
                    onForward = {
                        forwarding = viewModel.selectedEvents()
                        viewModel.clearSelection()
                    },
                    onDelete = { forEveryone -> viewModel.deleteSelected(forEveryone) },
                    allStarred = selectedEvents.isNotEmpty() && selectedEvents.all { it.eventId in state.starred },
                    onStar = { viewModel.starSelected(name) },
                    onSave = if (selectedEvents.any { it.attachedMedia() != null }) {
                        {
                            saveMediaForUser(app, chat.accountId, viewModel.selectedEvents())
                            viewModel.clearSelection()
                        }
                    } else {
                        null
                    },
                )
            } else if (searchOpen) {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = {
                            searchOpen = false
                            searchState.clearText()
                            viewModel.clearSearch()
                        }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.action_back)) }
                    },
                    title = {
                        val focus = remember { FocusRequester() }
                        LaunchedEffect(Unit) { focus.requestFocus() }
                        BasicTextField(
                            state = searchState,
                            lineLimits = TextFieldLineLimits.SingleLine,
                            textStyle = MaterialTheme.typography.titleMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            modifier = Modifier.fillMaxWidth().focusRequester(focus),
                            decorator = TextFieldDecorator { field ->
                                Box {
                                    if (searchText.isEmpty()) {
                                        Text(
                                            stringResource(Res.string.search_in_chat),
                                            style = MaterialTheme.typography.titleMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    field()
                                }
                            },
                        )
                    },
                )
            } else if (barCovered) {
                // What the bar keeps clear of (the status bar) stays so.
                Spacer(
                    Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .windowInsetsTopHeight(WindowInsets.statusBars),
                )
            } else TopAppBar(
                navigationIcon = {
                    if (onBack != null) {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.action_back))
                        }
                    }
                },
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = if (onOpenInfo != null) Modifier.clickable(onClick = onOpenInfo) else Modifier,
                    ) {
                        val summary by viewModel.summary.collectAsStateWithLifecycle()
                        InitialsAvatar(
                            name = name,
                            id = chat.id,
                            size = 36.dp,
                            network = chat.network,
                            avatarUrl = summary?.avatarUrl,
                            accountId = chat.accountId,
                        )
                        Spacer(Modifier.width(12.dp))
                        if (threadRoot != null) {
                            Column {
                                Text(stringResource(Res.string.thread_title), maxLines = 1)
                                Text(
                                    name,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        } else {
                            // With two accounts on the network: which one this chat is on.
                            val accountLook = LocalAccountLooks.current.shown(chat.accountId)
                            // Direct WhatsApp chats: online, or when last seen.
                            val presence by viewModel.presence.collectAsStateWithLifecycle()
                            val seen = presenceText(presence)
                            Column {
                                Text(name, style = chatTitleStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (accountLook != null || seen != null) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (accountLook != null) {
                                            Box(Modifier.size(8.dp).background(accountLook.color, CircleShape))
                                            Spacer(Modifier.width(5.dp))
                                        }
                                        Text(
                                            listOfNotNull(accountLook?.label, seen).joinToString(" · "),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                },
                actions = {
                    // Matrix calls (Element Call) and WhatsApp calls (handed to WhatsApp or the phone app).
                    if (threadRoot == null) CallButton(chat, name, isDirect)
                    IconButton(onClick = { searchOpen = true }) {
                        Icon(Icons.Default.Search, stringResource(Res.string.search_in_chat))
                    }
                    if (onOpenThreads != null && threadRoot == null && chat.network == NetworkKind.MATRIX) {
                        IconButton(onClick = onOpenThreads) {
                            Icon(painterResource(Res.drawable.ic_thread), stringResource(Res.string.threads_title))
                        }
                    }
                    // The desktop: the chat in a window of its own (from the app's, not from one).
                    if (platform.chatWindows && onBack != null && threadRoot == null) {
                        IconButton(onClick = { platform.openChatWindow(ChatTarget(chat, name, isDirect)) }) {
                            Icon(painterResource(Res.drawable.ic_open_in_new), stringResource(Res.string.chat_open_window))
                        }
                    }
                },
            )
            if (!barCovered) PinnedBar(
                pinned = state.pinned,
                onJump = { id -> app.pendingFocus.value = chat to id },
                onShowAll = { showPins = true },
            )
            liveShares[chat]?.let { until ->
                LiveShareBanner(until) { app.liveLocation.stop(chat) }
            }
            if (widgets != null && widgetOpener != null) {
                WidgetsBar(widgets, widgetOpener, onBack = onBack) { pickingWidget = true }
            }
            }
        },
        bottomBar = {
            val typing by viewModel.typing.collectAsStateWithLifecycle()
            val onlyAdminsPost by viewModel.onlyAdminsPost.collectAsStateWithLifecycle()
            val chatSummary by viewModel.summary.collectAsStateWithLifecycle()
            // A WhatsApp channel is read-only: its bar instead of the composer.
            if (chatSummary?.isChannel == true) {
                ChannelBar(chat, muted = chatSummary?.isMuted == true)
            } else if (hasLeft) {
                LeftGroupBar()
            } else Column {
            if (threadRoot == null) {
                ScheduledBar(
                    chat,
                    held = held,
                    onOpen = { showScheduled = true },
                    modifier = Modifier.background(MaterialTheme.colorScheme.background),
                )
            }
            Composer(
                onlyAdmins = onlyAdminsPost,
                textOnly = textOnly,
                onSend = viewModel::send,
                onSchedule = if (threadRoot == null) {
                    { message, at ->
                        app.scheduled.put(
                            ScheduledMessage(
                                chat = chat,
                                atMs = at,
                                text = FormattedText(message.body, message.html, message.markdown, message.emote),
                                mentions = message.mentions,
                                replyTo = state.replyTo?.eventId,
                            ),
                        )
                        viewModel.cancelReply()
                        platform.toast(Res.string.scheduled_for, scheduledTime(at))
                    }
                } else {
                    null
                },
                onScheduleWhatsApp = if (threadRoot == null && chat.network == NetworkKind.WHATS_APP) {
                    { message, at -> viewModel.scheduleOnWhatsApp(message, at) }
                } else {
                    null
                },
                onCommand = slashActions,
                onNotice = viewModel::notice,
                outsiders = outsiders,
                draftKey = Drafts.key(chat, threadRoot),
                accountId = chat.accountId,
                searchMembers = viewModel::members,
                inBubble = inBubble,
                replyTo = state.replyTo ?: state.privateReply?.event,
                onCancelReply = {
                    viewModel.cancelReply()
                    viewModel.setPrivateReply(null)
                },
                whatsApp = chat.network == NetworkKind.WHATS_APP,
                editing = state.editing,
                onCancelEdit = viewModel::cancelEdit,
                target = keyboardTarget,
                onWalk = viewModel::moveTarget,
                onTargetMenu = { listRequests.menus.tryEmit(Unit) },
                onPage = { listRequests.pages.tryEmit(it) },
                onMessageCommand = { command, wants ->
                    val chosen = viewModel.targetEvent() ?: viewModel.state.value.replyTo
                    when {
                        // With no message chosen, /info is the chat's, and /edit edits the last one.
                        command == MessageCommand.Info && chosen == null -> {
                            onOpenInfo?.invoke()
                            true
                        }
                        command == MessageCommand.Edit && chosen == null -> viewModel.editLastOwn().also { edited ->
                            if (!edited) viewModel.notice(Res.string.command_message_none.with())
                        }
                        chosen == null -> {
                            viewModel.notice(Res.string.command_message_none.with())
                            false
                        }
                        else -> listRequests.commands.tryEmit(MessageRequest(command, wants))
                    }
                },
                onEditTo = { message ->
                    // The chosen message (refused if it isn't the user's), else with none chosen their last one.
                    val chosen = viewModel.targetEvent() ?: viewModel.state.value.replyTo ?: viewModel.lastOwnEditable()
                    if (chosen != null && chosen.editable()) {
                        viewModel.startEdit(chosen)
                        viewModel.send(message)
                        true
                    } else {
                        viewModel.notice(Res.string.command_message_cant.with())
                        false
                    }
                },
                onTextChange = viewModel::onComposerChanged,
                typing = typing,
                onRecording = viewModel::onRecording,
                isDirect = isDirect,
                incoming = sharedText,
                onIncomingUsed = { sharedText = null },
                // Stickers and GIFs go at once; a photo (Gboard's screenshot suggestion) opens
                // the photo composer, as if attached.
                onKeyboardImage = { uri ->
                    keyboardImages.launch {
                        if (textOnly || keyboardImageIsPhoto(app, uri)) {
                            picked = listOf(uri)
                        } else {
                            sendKeyboardContent(app, chat, uri, viewModel.takeReply(), threadRoot)
                        }
                    }
                },
                onAttach = { attaching = true },
                onPasteFiles = { picked = it },
                formatting = formatting,
                onToggleFormatting = { formatting = !formatting },
                stickers = if (chat.network == NetworkKind.MATRIX) {
                    { viewModel.imagePacks() }
                } else {
                    null
                },
                onSticker = { viewModel.sendSticker(it) },
                makeSticker = if (chat.network == NetworkKind.WHATS_APP && !textOnly) {
                    { uri ->
                        // As a sticker from the keyboard: made 512×512 WebP and sent.
                        sendKeyboardContent(app, chat, uri, viewModel.takeReply())
                    }
                } else {
                    null
                },
                sendPackSticker = if (chat.network == NetworkKind.WHATS_APP && !textOnly) {
                    { file -> sendPackSticker(app, chat, file, viewModel.takeReply()) }
                } else {
                    null
                },
                recentStickers = if (chat.network == NetworkKind.WHATS_APP && !textOnly) {
                    { sticker ->
                        sendRecentSticker(app, chat, sticker, state.replyTo?.eventId)
                        viewModel.cancelReply()
                    }
                } else {
                    null
                },
                onVoice = { recording -> sendVoice(app, chat, recording, viewModel.takeReply(), threadRoot) },
            )
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        // Behind the messages (the bars above and below are opaque).
        ChatWallpaper(prefs.wallpaper, prefs.wallpaperDim)
        val rows = state.rows
        if (rows == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            return@Scaffold
        }
        val verifyDevice by rememberUpdatedState(onVerifyDevice)
        val extras = remember(chat, state.starred) {
            val verify: () -> Unit = { verifyDevice?.invoke() }
            BubbleExtras(chat, state.starred, verify.takeIf { onVerifyDevice != null }) { event -> profile = Triple(event.senderId, event.senderName, event.senderAvatar) }
        }
        val openPerson = remember { OpenPerson { id, personName, avatar -> profile = Triple(id, personName, avatar) } }
        // A place or live location opened on the map (its message).
        var locationFor by remember { mutableStateOf<String?>(null) }
        locationFor?.let { eventId ->
            val you = stringResource(Res.string.timeline_you)
            val shared = stringResource(Res.string.location_shared)
            val places = remember(rows, eventId) { mapPlacesFor(rows.flatMap { row -> row.messages }, eventId, you, shared) }
            if (places.isEmpty()) {
                LaunchedEffect(Unit) { locationFor = null }
            } else {
                LocationViewer(places, eventId, chat.accountId, chat.network, onDismiss = { locationFor = null })
            }
        }
        val openLocation: (TimelineEvent) -> Unit = remember { { event -> event.eventId?.let { locationFor = it } } }
        val listState = rememberLazyListState()
        val makeRoomBelow: (Int) -> Unit = remember(listState) {
            { pixels -> listState.requestScrollToItem(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset + pixels) }
        }
        androidx.compose.runtime.CompositionLocalProvider(
            LocalMatrixLinks provides matrixLinks,
            LocalBubbleExtras provides extras,
            LocalOpenPerson provides openPerson,
            LocalOpenLocation provides openLocation,
            LocalMakeRoomBelow provides makeRoomBelow,
        ) {
            TimelineList(
                rows,
                state,
                listState,
                padding,
                viewModel,
                chat,
                threadRoot = threadRoot,
                onOpenThread = onOpenThread,
                onForward = { forwarding = it },
                chatName = name,
                isDirect = isDirect,
                listRequests = listRequests,
                looks = BubbleLooks(
                    replySwipe = prefs.replySwipe,
                    replySwipeDistance = prefs.replySwipeDistance,
                    swipeVibration = prefs.swipeVibration,
                    doubleTap = prefs.doubleTap,
                    canReact = !hasLeft,
                    largeEmoji = prefs.largeEmoji,
                    onWallpaper = !prefs.wallpaper.isNullOrBlank(),
                ),
            )
        }
        if (searchOpen && (state.searchHits != null || state.searching)) {
            ChatSearchResults(
                state.searchHits,
                state.searching,
                onOpen = { hit ->
                    searchOpen = false
                    searchState.clearText()
                    viewModel.clearSearch()
                    app.pendingFocus.value = chat to hit.eventId
                },
                modifier = Modifier.padding(padding),
            )
        }
    }
    }
    forwarding?.let { events ->
        ForwardDialog(
            events = events,
            onDismiss = { forwarding = null },
            onForward = { targets, marked ->
                forwarding = null
                forwardMessages(app, chat, events, targets, marked)
            },
        )
    }
    if (showPins) {
        PinnedListDialog(
            pinned = state.pinned,
            onJump = { id -> app.pendingFocus.value = chat to id },
            onUnpin = { id -> viewModel.pin(id, false) },
            onDismiss = { showPins = false },
        )
    }
    profile?.let { (id, personName, avatar) ->
        UserProfileSheet(
            chat,
            id,
            personName,
            avatar,
            onDismiss = { profile = null },
            onVerify = onVerifyUser?.let { verify -> { verify(id, personName) } },
        )
    }
}

/**
 * The messages, newest at the bottom. Swiping the background between messages to the left slides
 * everything over to reveal each message's time; swiping a message itself replies to it (the two
 * gestures never compete: a message takes the drags that start on it).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TimelineList(
    rows: List<TimelineRow>,
    state: TimelineUiState,
    listState: LazyListState,
    padding: PaddingValues,
    viewModel: TimelineViewModel,
    chat: ChatRef,
    threadRoot: String?,
    onOpenThread: ((String) -> Unit)?,
    onForward: (List<TimelineEvent>) -> Unit,
    chatName: String = "",
    isDirect: Boolean = true,
    looks: BubbleLooks = BubbleLooks(),
    listRequests: ListRequests = remember { ListRequests() },
) {
    val platform = LocalApp.current.platform
    val listScope = rememberCoroutineScope()
    var history by remember { mutableStateOf<List<EditVersion>?>(null) }
    var source by remember { mutableStateOf<String?>(null) }
    history?.let { EditHistoryDialog(it, onDismiss = { history = null }) }
    source?.let { SourceDialog(it, onDismiss = { source = null }) }
    val newestFirst = remember(rows) { rows.asReversed() }
    val scope = rememberCoroutineScope()
    val revealWidth = with(LocalDensity.current) { TIME_REVEAL_WIDTH.toPx() }
    val reveal = remember { Animatable(0f) }

    // Near the oldest loaded message (end of the reversed list): fetch older history. Once a page
    // is in, the next one if that's still so: a page can hold nothing this chat shows (reactions,
    // room events, other threads' messages), and a thread's first ones often do.
    val emptyPages = remember { intArrayOf(0) }
    LaunchedEffect(rows.size) { emptyPages[0] = 0 }
    LaunchedEffect(listState, rows.size, state.paginating) {
        if (state.paginating) return@LaunchedEffect
        // Going on by itself, not because the user scrolled: a moment for the page to show up
        // first, and not after an error, nor for ever.
        var alone = true
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }
            .distinctUntilChanged()
            .collect { lastVisible ->
                val scrolled = !alone
                alone = false
                if (lastVisible < rows.size - PAGINATION_THRESHOLD) return@collect
                if (!scrolled) {
                    if (viewModel.state.value.olderFailed || emptyPages[0] >= MAX_EMPTY_PAGES) return@collect
                    if (emptyPages[0] > 0) kotlinx.coroutines.delay(PAGE_SETTLE_MS)
                }
                emptyPages[0]++
                viewModel.loadOlder()
            }
    }
    // The chat is on screen: new messages count as read.
    LaunchedEffect(rows.lastOrNull()?.key) { viewModel.markAsRead() }
    // A new message at the bottom: follow it if we sent it or were already at the bottom.
    val newest = newestFirst.firstOrNull()
    LaunchedEffect(newest?.key) {
        val own = (newest as? TimelineRow.Bubble)?.event?.isOwn == true
        // (The end of a long message may be further down than what's being read of it.)
        val atBottom = listState.firstVisibleItemIndex <= 1 &&
            listState.firstVisibleItemScrollOffset < listState.layoutInfo.viewportSize.height / 2
        if (newest != null && (own || atBottom)) listState.animateScrollToItem(0)
    }
    var actionsFor by remember { mutableStateOf<TimelineEvent?>(null) }
    // Opened with Enter on the chosen message: the menu answers to the arrow keys at once.
    var actionsFromKeys by remember { mutableStateOf(false) }
    // The composer's keys: a page of messages (Page Up or Down), the highlighted one's actions.
    LaunchedEffect(listRequests) {
        launch {
            listRequests.pages.collect { step ->
                // The list runs from the bottom: older messages are further along it.
                listState.animateScrollBy(-step * listState.layoutInfo.viewportSize.height * PAGE_FRACTION)
            }
        }
        listRequests.menus.collect {
            viewModel.targetEvent()?.takeUnless { it.isWaitingScheduled() }?.let { event ->
                actionsFromKeys = true
                actionsFor = event
            }
        }
    }
    // The message the keyboard is on stays in sight.
    LaunchedEffect(state.keyboardTarget) {
        val key = state.keyboardTarget ?: return@LaunchedEffect
        val index = newestFirst.indexOfFirst { it.key == key }
        if (index < 0) return@LaunchedEffect
        val layout = listState.layoutInfo
        val item = layout.visibleItemsInfo.firstOrNull { it.index == index }
        val inSight = item != null && item.offset >= layout.viewportStartOffset && item.offset + item.size <= layout.viewportEndOffset
        if (!inSight) listState.animateScrollToItem(index, -layout.viewportSize.height / 3)
    }
    // A community's announcements: an answer goes in the message's thread.
    val answersInThreads by viewModel.answersInThreads.collectAsStateWithLifecycle()
    val inThreads = answersInThreads && threadRoot == null
    val openThreadNow by rememberUpdatedState(onOpenThread)
    val startReply: (TimelineEvent) -> Unit = remember(viewModel, inThreads) { { event ->
        val open = openThreadNow
        val id = event.eventId
        if (inThreads && open != null && id != null) open(id) else viewModel.startReply(event)
    } }

    var infoFor by remember { mutableStateOf<TimelineEvent?>(null) }
    var viewer by remember { mutableStateOf<ViewerItem?>(null) }
    // The message it's from, so the viewer can page through the chat's other photos and videos.
    var viewerFrom by remember { mutableStateOf<TimelineEvent?>(null) }
    viewer?.let {
        // The viewer acts on the message on screen as the timeline has it now (reactions update).
        val loaded = remember(rows) {
            rows.flatMap { row -> row.messages }.mapNotNull { e -> e.eventId?.let { id -> id to e } }.toMap()
        }
        MediaViewer(
            it,
            onDismiss = { viewer = null },
            chat = chat,
            from = viewerFrom,
            actions = ViewerActions(
                eventOf = { id -> loaded[id] },
                onReply = { event ->
                    viewer = null
                    startReply(event)
                },
                onReact = viewModel::toggleReaction,
                onForward = { event -> onForward(listOf(event)) },
                onMore = { event ->
                    viewer = null
                    actionsFor = event
                },
            ),
        )
    }
    val sheetApp = LocalApp.current
    var deleting by remember { mutableStateOf<TimelineEvent?>(null) }
    var reactingTo by remember { mutableStateOf<TimelineEvent?>(null) }
    // WhatsApp: how long a message being pinned stays pinned.
    var pinningFor by remember { mutableStateOf<TimelineEvent?>(null) }
    pinningFor?.let { event ->
        val day = 86_400uL
        val lengths = listOf(day, 7uL * day, 30uL * day, null)
        ChoiceDialog(
            title = stringResource(Res.string.pin_for_title),
            options = listOf(
                stringResource(Res.string.pin_24h),
                stringResource(Res.string.pin_7d),
                stringResource(Res.string.pin_30d),
                stringResource(Res.string.pin_always),
            ),
            selected = 1,
            onDismiss = { pinningFor = null },
        ) { i ->
            pinningFor = null
            viewModel.pinFor(event, lengths[i])
        }
    }
    val imagePacks: (suspend () -> List<ImagePack>)? = if (chat.network == NetworkKind.MATRIX) {
        { viewModel.imagePacks() }
    } else {
        null
    }

    val adminReports by viewModel.adminReports.collectAsStateWithLifecycle()
    val reportedText = stringResource(Res.string.message_reported_admins)

    /** What can be done with [event]: its menu's rows, which the message commands run too. */
    @Composable
    fun actionsOf(event: TimelineEvent): List<MessageAction> = messageActions(
        event = event,
        accountId = chat.accountId,
        onReport = if (adminReports) { { viewModel.reportToAdmins(event, reportedText) } } else null,
        onReply = { startReply(event) },
        onEdit = { viewModel.startEdit(event) },
        onAskDelete = { deleting = event },
        onThread = if (threadRoot == null && onOpenThread != null && (chat.network == NetworkKind.MATRIX || answersInThreads)) {
            { event.eventId?.let(onOpenThread) }
        } else {
            null
        },
        onForward = { onForward(listOf(event)) },
        onSelect = { viewModel.toggleSelected(event) },
        isPinned = state.pinned.any { it.eventId == event.eventId },
        onPin = {
            val pinning = state.pinned.none { it.eventId == event.eventId }
            if (pinning && chat.network == NetworkKind.WHATS_APP) pinningFor = event else viewModel.pin(event, pinning)
        },
        onHistory = { listScope.launch { history = viewModel.editHistory(event).takeIf { it.isNotEmpty() } } },
        onSource = if (chat.network == NetworkKind.MATRIX) {
            { listScope.launch { source = viewModel.eventSource(event) } }
        } else {
            null
        },
        onRetry = if (event.sendState is SendState.Failed) { { viewModel.retry(event) } } else null,
        // A failed message, or the user's own one still sending ("Delete": see TimelineViewModel.discard).
        onDiscard = if (event.sendState is SendState.Failed || (event.isOwn && event.sendState == SendState.Sending)) {
            { viewModel.discard(event) }
        } else {
            null
        },
        isStarred = event.eventId in state.starred,
        onStar = { viewModel.star(event, chatName) },
        onDeleteForMe = { viewModel.deleteForMe(event) },
        onReplyPrivately = if (!isDirect && !event.isOwn && threadRoot == null) {
            { replyPrivately(sheetApp, chat, event) }
        } else {
            null
        },
        // Own messages (who got and read them); on Matrix also others' in groups (who read them).
        onInfo = if (event.isOwn || (chat.network == NetworkKind.MATRIX && !isDirect)) {
            { infoFor = event }
        } else {
            null
        },
    )

    actionsFor?.let { event ->
        MessageActionsSheet(
            event = event,
            onDismiss = {
                actionsFor = null
                actionsFromKeys = false
            },
            onReact = { viewModel.toggleReaction(event, it) },
            actions = actionsOf(event),
            fromKeys = actionsFromKeys,
            imagePacks = imagePacks,
            accountId = chat.accountId,
            canReact = looks.canReact,
        )
    }
    deleting?.let { event -> DeleteMessageDialog(onDismiss = { deleting = null }, onDelete = { viewModel.delete(event) }) }
    reactingTo?.let { event ->
        EmojiPickerDialog(onDismiss = { reactingTo = null }, packs = imagePacks, accountId = chat.accountId) { emoji ->
            reactingTo = null
            viewModel.toggleReaction(event, emoji)
            viewModel.cancelReply()
        }
    }
    // The composer's message commands: run as the chosen message's menu would.
    val commandTarget = remember(state.rows, state.keyboardTarget, state.replyTo) { viewModel.targetEvent() ?: state.replyTo }
    val commandActions = commandTarget?.let { actionsOf(it) }.orEmpty()
    val commandsNow by rememberUpdatedState(Triple(commandTarget, commandActions, state))
    LaunchedEffect(listRequests) {
        listRequests.commands.collect { request ->
            val (target, actions, now) = commandsNow
            if (target == null) {
                viewModel.notice(Res.string.command_message_none.with())
                return@collect
            }
            if (request.command == MessageCommand.React) {
                reactingTo = target
                return@collect
            }
            // /pin on a pinned message (and the like) changes nothing.
            val already = when (request.command) {
                MessageCommand.Pin -> now.pinned.any { it.eventId == target.eventId }
                MessageCommand.Star -> target.eventId in now.starred
                else -> null
            }
            val action = actions.firstOrNull { it.command == request.command }
            when {
                action == null -> viewModel.notice(Res.string.command_message_cant.with())
                request.wants != null && already == request.wants -> viewModel.notice(Res.string.command_message_unchanged.with())
                else -> {
                    action.run()
                    // Done with it (a reply stays, for /reply-like commands there are none).
                    if (request.command != MessageCommand.Edit) viewModel.clearTarget()
                }
            }
        }
    }
    TranslationSheet()
    infoFor?.let { event ->
        MessageInfoSheet(
            event = event,
            accountId = chat.accountId,
            load = { viewModel.messageInfo(event) },
            onDismiss = { infoFor = null },
            readsOnlyNote = chat.network == NetworkKind.MATRIX,
        )
    }

    var highlighted by remember { mutableStateOf<String?>(null) }
    val app = LocalApp.current
    // The rows as they are when a callback runs. The callbacks below go to every bubble: made once
    // per chat (reading the rows through this), so a timeline update doesn't make new ones, which
    // would recompose every bubble on screen instead of just the changed ones.
    val rowsNow by rememberUpdatedState(newestFirst)
    val scrollToEvent: (String) -> Unit = remember(chat, listState, scope, app) { { eventId ->
        // A photo of a gallery: the gallery.
        val index = rowsNow.indexOfFirst { it.shows(eventId) }
        if (index >= 0) {
            scope.launch {
                listState.animateScrollToItem(index, -listState.layoutInfo.viewportSize.height / 3)
                highlighted = eventId
                kotlinx.coroutines.delay(HIGHLIGHT_MS)
                if (highlighted == eventId) highlighted = null
            }
        } else {
            // Not loaded yet (further back): load older messages until it is (below).
            app.pendingFocus.value = chat to eventId
        }
    } }
    // Messages whose quote was tapped, most recent last: the down button goes back to them
    // (before the newest message), as in WhatsApp.
    val quoteReturns = remember(chat) { mutableStateListOf<String>() }
    // A quote: the message it quotes, here or (WhatsApp's "Reply privately") in its group.
    // [origin]: the message the quote is in.
    val openQuote: (ReplyPreview, String?) -> Unit = remember(chat, app, quoteReturns, scrollToEvent) { { reply, origin ->
        val group = reply.fromChat
        if (group != null && chat.network == NetworkKind.WHATS_APP) {
            val groupChat = ChatRef(chat.accountId, NetworkKind.WHATS_APP, group.id)
            app.pendingFocus.value = groupChat to reply.eventId
            app.requestOpenChat(ChatTarget(groupChat, group.name.orEmpty(), isDirect = false))
        } else {
            if (origin != null) {
                quoteReturns.remove(origin)
                quoteReturns.add(origin)
            }
            scrollToEvent(reply.eventId)
        }
    } }

    // Opened from a search result (or a quote further back): load older messages until it is
    // there, then scroll to it.
    // Opening a chat with unread messages: start at the first of them, with the "new messages"
    // divider near the top (Settings › Messages › Open at first unread message). Older messages
    // load until the divider is there, a few pages at most.
    val jumpToUnread = remember { app.prefs.current.jumpToUnread && threadRoot == null }
    var unreadJumpDone by rememberSaveable(chat.accountId, chat.id) { mutableStateOf(!jumpToUnread) }
    var unreadPages by remember { mutableIntStateOf(0) }
    val focus by app.pendingFocus.collectAsStateWithLifecycle()
    // Pages loaded looking for the message to show: a few thousand messages at most, as every
    // one loaded stays in memory (a message that never turns up would load the whole history).
    var focusPages by remember { mutableIntStateOf(0) }
    LaunchedEffect(focus) { focusPages = 0 }
    LaunchedEffect(focus, rows.size, state.reachedStart, state.paginating) {
        val (focusChat, eventId) = focus ?: return@LaunchedEffect
        if (focusChat != chat) return@LaunchedEffect
        // A message to show wins over the first unread one, also once it has been found.
        unreadJumpDone = true
        val found = newestFirst.any { it.shows(eventId) }
        when {
            found -> {
                app.pendingFocus.value = null
                scrollToEvent(eventId)
            }
            state.reachedStart -> {
                app.pendingFocus.value = null
                platform.toast(Res.string.jump_not_found)
            }
            focusPages >= MAX_FOCUS_PAGES -> {
                app.pendingFocus.value = null
                platform.toast(Res.string.jump_too_far, long = true)
            }
            !state.paginating -> {
                focusPages++
                viewModel.loadOlder()
            }
        }
    }

    LaunchedEffect(unreadJumpDone, rows.size, state.reachedStart, state.paginating) {
        if (unreadJumpDone || rows.isEmpty()) return@LaunchedEffect
        // A message to show (a search result, a link) goes first.
        if (focus?.first == chat || viewModel.unreadWhenOpened() == 0) {
            unreadJumpDone = true
            return@LaunchedEffect
        }
        val index = newestFirst.indexOfFirst { it is TimelineRow.ReadMarker }
        when {
            index >= 0 -> {
                unreadJumpDone = true
                listState.scrollToItem(index, -(listState.layoutInfo.viewportSize.height * 3 / 4))
            }
            state.reachedStart || unreadPages >= MAX_UNREAD_PAGES -> unreadJumpDone = true
            !state.paginating -> {
                unreadPages++
                viewModel.loadOlder()
            }
        }
    }

    // Scrolled up: a button back to the newest message, with how many came in meanwhile.
    val awayFromLatest by remember { derivedStateOf { listState.firstVisibleItemIndex > 2 } }
    var newWhileAway by remember { mutableIntStateOf(0) }
    LaunchedEffect(newest?.key) {
        val fromOthers = (newest as? TimelineRow.Bubble)?.event?.isOwn == false
        if (fromOthers && listState.firstVisibleItemIndex > 2) newWhileAway++
    }
    LaunchedEffect(awayFromLatest) { if (!awayFromLatest) newWhileAway = 0 }

    // Unread messages (below the "new messages" line) that mention the user or reply to them,
    // by row key, with the event to show; the down button visits the ones not yet seen first.
    val unreadMentions = remember(newestFirst) {
        val marker = newestFirst.indexOfFirst { it is TimelineRow.ReadMarker }
        if (marker <= 0) {
            emptyMap()
        } else {
            buildMap {
                for (i in 0 until marker) {
                    when (val row = newestFirst[i]) {
                        is TimelineRow.Bubble -> if (row.event.mentionsYou) row.event.eventId?.let { put(row.key, it) }
                        is TimelineRow.Gallery -> row.events.firstOrNull { it.mentionsYou }?.eventId?.let { put(row.key, it) }
                        else -> Unit
                    }
                }
            }
        }
    }
    val seenMentions = remember(chat) { mutableStateMapOf<String, Boolean>() }
    LaunchedEffect(listState, unreadMentions) {
        if (unreadMentions.isEmpty()) return@LaunchedEffect
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.map { it.key } }.collect { keys ->
            keys.forEach { key -> if (key is String && key in unreadMentions) seenMentions[key] = true }
        }
    }
    // The next unseen mention below the screen (the nearest first), as (row key, event id).
    val nextMention by remember(newestFirst, unreadMentions) {
        derivedStateOf {
            val below = listState.firstVisibleItemIndex
            unreadMentions.entries
                .filter { (key, _) -> seenMentions[key] != true }
                .mapNotNull { (key, id) -> newestFirst.indexOfFirst { it.key == key }.takeIf { it in 0 until below }?.let { it to id } }
                .maxByOrNull { it.first }
                ?.second
        }
    }
    // The down button: back to where a quote was tapped, else the next unread mention, else the
    // newest message.
    val jumpDown: () -> Unit = jump@{
        val below = listState.firstVisibleItemIndex
        while (quoteReturns.isNotEmpty()) {
            val origin = quoteReturns.removeAt(quoteReturns.lastIndex)
            // Still further down (not scrolled past or back to already).
            if (newestFirst.indexOfFirst { it.shows(origin) } in 0 until below) {
                scrollToEvent(origin)
                return@jump
            }
        }
        nextMention?.let { id ->
            unreadMentions.entries.firstOrNull { it.value == id }?.let { seenMentions[it.key] = true }
            scrollToEvent(id)
            return@jump
        }
        listScope.launch {
            // Far up: jump (an animation through hundreds of messages is slow), then settle.
            if (listState.firstVisibleItemIndex > 30) listState.scrollToItem(0) else listState.animateScrollToItem(0)
        }
    }
    val downGoesTo = when {
        quoteReturns.isNotEmpty() -> DownTarget.Quote
        nextMention != null -> DownTarget.Mention
        else -> DownTarget.Latest
    }

    // What the rows need of the state, rather than all of it (which changes with every page).
    val selected = state.selected
    val keyboardTarget = state.keyboardTarget
    val paginating = rememberUpdatedState(state.paginating)
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            // Messages a screen ahead (and half a screen back) stay composed and laid out, so
            // scrolling shows them ready rather than building each as it comes into view.
            cacheWindow = remember { LazyLayoutCacheWindow(aheadFraction = 1f, behindFraction = 0.5f) },
            reverseLayout = true,
            contentPadding = remember(padding) { ScaffoldPadding(padding, start = 12.dp, end = 12.dp, top = 8.dp, bottom = 8.dp) },
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(revealWidth) {
                    detectHorizontalDragGestures(
                        onDragEnd = { scope.launch { reveal.animateTo(0f) } },
                        onDragCancel = { scope.launch { reveal.animateTo(0f) } },
                    ) { change, amount ->
                        change.consume()
                        val next = (reveal.value + amount).coerceIn(-revealWidth, 0f)
                        scope.launch { reveal.snapTo(next) }
                    }
                },
        ) {
            items(newestFirst, key = { it.key }, contentType = { it::class }) { row ->
                // New messages ease in, and the others glide to their new places (a message
                // growing, one arriving or removed) rather than jumping.
                Box(Modifier.animateItem()) {
                    when (row) {
                        is TimelineRow.Bubble -> Box(
                            Modifier.highlight(
                                row.event.eventId == highlighted || row.key == keyboardTarget ||
                                    (row.event.eventId != null && row.event.eventId in selected),
                            ),
                        ) {
                            MessageBubble(
                                row = row,
                                reveal = { reveal.value },
                                revealWidth = revealWidth,
                                onReply = startReply,
                                onQuoteClick = { reply -> openQuote(reply, row.event.eventId) },
                                // A scheduled message's placeholder: nothing to do with it yet.
                                onLongPress = { if (!it.isWaitingScheduled()) actionsFor = it },
                                onToggleReaction = viewModel::toggleReaction,
                                accountId = chat.accountId,
                                onOpenMedia = {
                                    viewerFrom = row.event
                                    viewer = it
                                },
                                onVote = viewModel::vote,
                                onEndPoll = viewModel::endPoll,
                                onAddPollAnswer = viewModel::addPollAnswer,
                                onRespondToEvent = viewModel::respondToEvent,
                                selecting = selected.isNotEmpty(),
                                onToggleSelect = viewModel::toggleSelected,
                                onOpenThread = if (threadRoot == null && onOpenThread != null) {
                                    { e: TimelineEvent -> e.eventId?.let(onOpenThread) }
                                } else {
                                    null
                                },
                                looks = looks,
                            )
                        }
                        // Selected (or jumped to) as one message, like a bubble.
                        is TimelineRow.Gallery -> Box(
                            Modifier.highlight(
                                row.key == keyboardTarget ||
                                    row.events.any { it.eventId != null && (it.eventId == highlighted || it.eventId in selected) },
                            ),
                        ) {
                            GalleryRow(
                                row = row,
                                accountId = chat.accountId,
                                onOpen = { event, item ->
                                    viewerFrom = event
                                    viewer = item
                                },
                                selecting = selected.isNotEmpty(),
                                albumSelected = row.events.mapNotNull { it.eventId }.let { it.isNotEmpty() && selected.containsAll(it) },
                                onToggleSelect = { viewModel.toggleSelectedAll(row.events) },
                                onToggleReaction = viewModel::toggleReaction,
                                onSaveAll = { saveMediaForUser(app, chat.accountId, row.events) },
                            )
                        }
                        is TimelineRow.Notice -> CenteredNote(stateChangeText(row.change), chip = looks.onWallpaper)
                        is TimelineRow.CallLog -> CallLogRow(
                            row,
                            onCall = if (app.calls.canCall(chat, isDirect)) {
                                { app.calls.start(chat, chatName, isDirect, row.call.video) }
                            } else {
                                null
                            },
                        )
                        is TimelineRow.DateDivider -> DateChip(formatDateDivider(row.timestampMs))
                        is TimelineRow.ReadMarker -> ReadMarker()
                        is TimelineRow.Start -> CenteredNote(stringResource(Res.string.timeline_start), chip = looks.onWallpaper)
                    }
                }
            }
            // Always there, reading for itself whether a page is loading: that comes and goes
            // without the list being made again.
            item(key = "paginating") {
                if (paginating.value) {
                    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    }
                }
            }
        }
        AnimatedVisibility(
            visible = awayFromLatest,
            enter = fadeIn() + scaleIn(),
            exit = fadeOut() + scaleOut(),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(remember(padding) { ScaffoldPadding(padding, end = 16.dp, bottom = 12.dp, withTop = false) }),
        ) {
            JumpToLatestButton(newWhileAway, downGoesTo, onClick = jumpDown)
        }
    }
}

/** Opens a message's place or live location on the chat's map (set by the chat screen). */
val LocalOpenLocation = androidx.compose.runtime.staticCompositionLocalOf<((TimelineEvent) -> Unit)?> { null }

/** Where the down button goes next. */
private enum class DownTarget { Quote, Mention, Latest }

/**
 * The down button: back to where a quote was tapped, to the next unread mention ("@" on it), or
 * to the newest message; [newCount] messages arrived while the user was scrolled up.
 */
@Composable
private fun JumpToLatestButton(newCount: Int, target: DownTarget, onClick: () -> Unit) {
    BadgedBox(
        badge = {
            when {
                target == DownTarget.Mention -> Badge { Text("@") }
                newCount > 0 -> Badge { Text(if (newCount > 99) "99+" else newCount.toString()) }
            }
        },
    ) {
        SmallFloatingActionButton(
            onClick = onClick,
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            val label = when (target) {
                DownTarget.Quote -> Res.string.timeline_jump_back
                DownTarget.Mention -> Res.string.timeline_jump_mention
                DownTarget.Latest -> Res.string.timeline_jump_latest
            }
            Icon(Icons.Default.KeyboardArrowDown, stringResource(label))
        }
    }
}

private const val PAGINATION_THRESHOLD = 10

/** Pages in a row that add nothing to the chat, before it waits for the user to scroll. */
private const val MAX_EMPTY_PAGES = 20

/** How long a loaded page may take to show up in the list. */
private const val PAGE_SETTLE_MS = 150L

/** How far the messages slide to show their times. */
private val TIME_REVEAL_WIDTH = 72.dp

/** Room left of others' messages in groups for the sender's picture. */
private val AVATAR_SLOT = 38.dp

/**
 * The room kept beside a message on its open side (right of others', left of the user's own). It
 * belongs to the message: presses and swipes there act on it.
 */
private val BUBBLE_GUTTER = 48.dp

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun MessageBubble(
    row: TimelineRow.Bubble,
    reveal: () -> Float,
    revealWidth: Float,
    onReply: (TimelineEvent) -> Unit,
    onQuoteClick: (ReplyPreview) -> Unit,
    onLongPress: (TimelineEvent) -> Unit,
    onToggleReaction: (TimelineEvent, String) -> Unit,
    accountId: String,
    onOpenMedia: (ViewerItem) -> Unit,
    onVote: (TimelineEvent, List<String>) -> Unit,
    onEndPoll: (TimelineEvent) -> Unit,
    onAddPollAnswer: (TimelineEvent, String) -> Unit,
    onRespondToEvent: (TimelineEvent, EventResponse) -> Unit,
    selecting: Boolean,
    onToggleSelect: (TimelineEvent) -> Unit,
    onOpenThread: ((TimelineEvent) -> Unit)?,
    looks: BubbleLooks = BubbleLooks(),
) {
    val event = row.event
    val own = event.isOwn
    val appearance = LocalAppearance.current
    val colors = MaterialTheme.colorScheme
    val replyDistance = with(LocalDensity.current) { looks.replySwipeDistance.dp.toPx() }
    val swipe = remember { Animatable(0f) }
    val canReply = event.canReply && event.eventId != null && looks.replySwipe != ReplySwipe.Off
    // A text of only 1 to 3 emoji shows them large, without a bubble.
    val emoji = (event.content as? EventContent.Message)?.body as? MessageBody.Text
    val bigEmoji = if (looks.largeEmoji && emoji != null && event.inReplyTo == null && !event.isForwarded &&
        emoji.html?.contains('<') != true
    ) {
        remember(emoji.text) { largeEmojiCount(emoji.text) }
    } else {
        0
    }

    val big = appearance.bubbleRadius.dp
    val small = minOf(4.dp, big)
    val shape = if (own) {
        RoundedCornerShape(
            topStart = big,
            topEnd = if (row.groupStart) big else small,
            bottomEnd = if (row.groupEnd) big else small,
            bottomStart = big,
        )
    } else {
        RoundedCornerShape(
            topStart = if (row.groupStart) big else small,
            topEnd = big,
            bottomEnd = big,
            bottomStart = if (row.groupEnd) big else small,
        )
    }
    val container = when {
        !own -> colors.surfaceContainerHigh
        appearance.bubbleColor == BubbleColor.Accent -> colors.primaryContainer
        else -> colors.surfaceContainerHighest
    }
    val onContainer = if (own && appearance.bubbleColor == BubbleColor.Accent) colors.onPrimaryContainer else colors.onSurface

    Box(Modifier.fillMaxWidth().padding(top = if (row.groupStart) 8.dp else 2.dp)) {
        if (appearance.messageTimes == MessageTimes.OnSwipe) {
            Text(
                remember(event.timestampMs) { formatTime(event.timestampMs) },
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(bottom = 4.dp)
                    .offset { IntOffset((revealWidth + reveal()).roundToInt(), 0) }
                    .graphicsLayer { alpha = (-reveal() / revealWidth).coerceIn(0f, 1f) },
            )
        }
        if (row.avatarSlot && row.groupEnd) {
            val bubbleExtras = LocalBubbleExtras.current
            InitialsAvatar(
                name = event.senderName ?: event.senderId,
                id = event.senderId,
                size = 30.dp,
                avatarUrl = event.senderAvatar,
                accountId = accountId,
                onClick = bubbleExtras?.onSender?.let { open -> { open(event) } },
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(bottom = 2.dp)
                    .clip(CircleShape)
                    .clickable(enabled = bubbleExtras != null) { bubbleExtras?.onSender?.invoke(event) },
            )
        }
        if (canReply) SwipeToReplyArrow(swipe, looks.replySwipe, replyDistance)
        Column(
            horizontalAlignment = if (own) Alignment.End else Alignment.Start,
            modifier = Modifier
                .fillMaxWidth()
                // Own messages slide over to make room for the times; received ones stay put.
                .offset { IntOffset(((if (own) reveal() else 0f) + swipe.value).roundToInt(), 0) }
                // The open side's gutter belongs to the message's touch area (below).
                .padding(start = if (!own && row.avatarSlot) AVATAR_SLOT else 0.dp),
        ) {
            if (row.showSender) {
                val bubbleExtras = LocalBubbleExtras.current
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .padding(start = 12.dp, bottom = 2.dp)
                        .clickable(enabled = bubbleExtras != null) { bubbleExtras?.onSender?.invoke(event) },
                ) {
                    Text(
                        event.senderName ?: event.senderId,
                        style = MaterialTheme.typography.labelLarge,
                        color = identityTextColor(event.senderId, MaterialTheme.colorScheme.background),
                        maxLines = 1,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    // Their tag in the group (WhatsApp member tags).
                    event.senderLabel?.let { label ->
                        MemberTag(
                            label,
                            event.senderId,
                            background = MaterialTheme.colorScheme.background,
                            modifier = Modifier.padding(start = 6.dp),
                        )
                    }
                }
            }
            val replyGesture = if (!canReply) {
                Modifier
            } else {
                Modifier.swipeToReply(event.eventId, swipe, looks.replySwipe, replyDistance, looks.swipeVibration) { onReply(event) }
            }
            val onPress = {
                when {
                    selecting -> onToggleSelect(event)
                    // A failed message: offer to send it again or remove it.
                    event.sendState is SendState.Failed -> onLongPress(event)
                }
            }
            val onHold = { if (selecting) onToggleSelect(event) else onLongPress(event) }
            // Pictures and videos inside take long-presses (and taps while selecting) for the message.
            val gestures = remember(selecting, event) {
                MessageGestures(selecting, onLongPress = { onLongPress(event) }, onToggleSelect = { onToggleSelect(event) })
            }
            // The desktop: actions show over the message the mouse is on.
            val hoverable = LocalApp.current.platform.mouseAndKeyboard
            val touch = LocalApp.current.platform.touch
            val hover = remember { MutableInteractionSource() }
            val hovered by hover.collectIsHoveredAsState()
            var focused by remember { mutableStateOf(false) }
            // Focus shows the actions only when it came from the keyboard (Tab): a click on one
            // of them focuses it too, which would keep them up after the mouse left.
            val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
            // Once one is used, the actions go until the mouse (or focus) comes to the message again.
            var used by remember { mutableStateOf(false) }
            LaunchedEffect(hovered, focused) { if (!hovered && !focused) used = false }
            // A double tap or click (Settings › Gestures); not while selecting, where taps must not
            // wait to see whether a second follows.
            val emojiPrefs = LocalApp.current.preferences("emoji")
            val onDoubleClick: (() -> Unit)? = when {
                selecting || event.eventId == null -> null
                looks.doubleTap == DoubleTap.Reply && event.canReply -> ({ onReply(event) })
                looks.doubleTap == DoubleTap.React && looks.canReact -> (
                    { EmojiPrefs(emojiPrefs).quickReactions().firstOrNull()?.let { onToggleReaction(event, it) } }
                )
                else -> null
            }
            // The message's touch area: the bubble and the gutter beside it on its open side, so a
            // short message can be swiped, pressed or selected from next to it too. The desktop's
            // actions show beside it there while the mouse is on it.
            BubbleWithHoverBar(
                own = own,
                gutter = BUBBLE_GUTTER,
                bar = if (hoverable && (hovered || (focused && keyboard)) && !used && !selecting && !event.isWaitingScheduled()) {
                    {
                        MessageHoverBar(
                            event,
                            canReply = event.canReply && event.eventId != null,
                            canReact = looks.canReact,
                            onReact = { used = true; onToggleReaction(event, it) },
                            onReply = { used = true; onReply(event) },
                            onMore = { used = true; onLongPress(event) },
                        )
                    }
                } else {
                    null
                },
                modifier = Modifier
                    .then(if (hoverable) Modifier.hoverable(hover).onFocusChanged { focused = it.hasFocus }.focusGroup() else Modifier)
                    .onSecondaryClick { gestures.linkUnderMouse?.invoke() ?: onHold() }
                    .then(replyGesture)
                    .combinedClickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onPress,
                        onLongClick = if (hoverable) null else onHold,
                        onDoubleClick = onDoubleClick,
                    ),
            ) {
                Surface(
                    shape = shape,
                    color = if (bigEmoji > 0) Color.Transparent else container,
                    contentColor = if (bigEmoji > 0) colors.onSurface else onContainer,
                    modifier = Modifier
                        .widthIn(max = 520.dp)
                        .combinedClickable(onClick = onPress, onLongClick = if (!touch) null else onHold, onDoubleClick = onDoubleClick),
                ) {
                    CompositionLocalProvider(LocalMessageGestures provides gestures) {
                        Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 6.dp)) {
                            // A forward's original and a private reply's quoted message open in
                            // their room, like links to them (Matrix).
                            val matrixLinks = LocalMatrixLinks.current
                            if (event.isForwarded) {
                                val origin = event.forwardedFrom
                                ForwardedLabel(
                                    if (origin != null && matrixLinks != null) {
                                        Modifier.clickable(onClickLabel = stringResource(Res.string.forwarded_open_original)) {
                                            matrixLinks.open(
                                                MatrixLink.Event(origin.chatId, origin.eventId, listOfNotNull(origin.senderId?.let(::serverOf))),
                                            )
                                        }
                                    } else {
                                        Modifier
                                    },
                                )
                            }
                            event.inReplyTo?.let { reply ->
                                val fromChat = reply.fromChat
                                ReplyQuote(reply, bubble = container, onClick = {
                                    if (fromChat != null && matrixLinks != null) {
                                        matrixLinks.open(
                                            MatrixLink.Event(fromChat.id, reply.eventId, listOfNotNull(reply.senderId?.let(::serverOf))),
                                        )
                                    } else {
                                        onQuoteClick(reply)
                                    }
                                })
                            }
                            if (bigEmoji > 0 && emoji != null) {
                                LargeEmojiText(emoji.text, bigEmoji)
                            } else {
                                BubbleBody(
                                    event.content,
                                    event.senderName ?: event.senderId,
                                    accountId,
                                    onOpenMedia,
                                    onVote = { onVote(event, it) },
                                    onEndPoll = { onEndPoll(event) },
                                    onAddPollAnswer = { onAddPollAnswer(event, it) },
                                    onRespondToEvent = { onRespondToEvent(event, it) },
                                    received = !event.isOwn,
                                    onOpenLocation = LocalOpenLocation.current?.let { open -> { open(event) } },
                                    eventId = event.eventId,
                                )
                            }
                            val bubbleExtras = LocalBubbleExtras.current
                            if (bubbleExtras != null) LinkPreviewCard(event, bubbleExtras.chat)
                            if (bubbleExtras != null && event.eventId in bubbleExtras.starred) {
                                Icon(
                                    Icons.Default.Star,
                                    stringResource(Res.string.message_starred),
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.align(Alignment.End).size(14.dp),
                                )
                            }
                            BubbleFooter(
                                event.timestampMs,
                                event.isEdited,
                                event.sendState,
                                own,
                                showTime = appearance.messageTimes == MessageTimes.InBubbles,
                                // No bubble around large emoji: the time gets a small one of its own.
                                pill = bigEmoji > 0,
                                views = event.views,
                            )
                    }
                    }
                }
            }
            if (event.reactions.isNotEmpty()) {
                ReactionChips(event.reactions, accountId) { key -> onToggleReaction(event, key) }
            }
            val thread = event.thread
            if (thread != null && thread.replies > 0u && onOpenThread != null) {
                ThreadChip(thread) { onOpenThread(event) }
            }
            if (event.readBy.isNotEmpty()) SeenBy(event.readBy, accountId)
        }
    }
}

/** "Seen by Vedant, Chinmay, Sriram and 3 others"; tapping lists everyone with when they read it. */
@Composable
private fun SeenBy(readers: List<ReadReceipt>, accountId: String) {
    var open by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val names = readers.map { (it.name ?: it.userId).trim().substringBefore(' ') }
    val others = names.size - 3
    val style = MaterialTheme.typography.labelSmall
    Box {
        // The names shorten with "…" when space runs out; "and N others" always stays visible.
        Row(
            Modifier
                .padding(top = 2.dp)
                .clip(RoundedCornerShape(8.dp))
                .clickable { open = true }
                .padding(horizontal = 6.dp, vertical = 2.dp),
        ) {
            Text(
                stringResource(Res.string.timeline_seen_by, names.take(3).joinToString(", ")),
                style = style,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (others > 0) {
                Text(
                    " " + pluralStringResource(Res.plurals.timeline_seen_by_more, others, others),
                    style = style,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            shape = RoundedCornerShape(28.dp),
            containerColor = colors.surfaceContainerHigh,
        ) {
            val openPerson = LocalOpenPerson.current
            readers.forEach { reader ->
                val name = reader.name ?: reader.userId
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .widthIn(min = 260.dp)
                        .clickable(enabled = openPerson != null) {
                            open = false
                            openPerson?.open(reader.userId, reader.name, reader.avatarUrl)
                        }
                        .padding(horizontal = 20.dp, vertical = 10.dp),
                ) {
                    InitialsAvatar(name, reader.userId, size = 44.dp, avatarUrl = reader.avatarUrl, accountId = accountId)
                    Spacer(Modifier.width(16.dp))
                    Column {
                        Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        reader.timestampMs?.let { ms ->
                            Text(
                                stringResource(Res.string.timeline_seen_at, remember(ms) { formatDay(ms) }, remember(ms) { formatTime(ms) }),
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** "Fri, 20 Nov" in the user's locale and time zone. */
private fun formatDay(ms: ULong): String = localWeekdayDateText(ms.toLong())

/**
 * The message a reply quotes, inside the reply's bubble. Tapping it scrolls to it (a private
 * reply's, from another chat, says which and opens it there).
 */
@Composable
private fun ReplyQuote(reply: ReplyPreview, bubble: Color, onClick: () -> Unit) {
    val content = LocalContentColor.current
    // The quote's own background: the bubble, a little towards its text.
    val accent = identityTextColor(reply.senderId.orEmpty(), androidx.compose.ui.graphics.lerp(bubble, content, 0.08f))
    val sender = when {
        reply.isOwn -> stringResource(Res.string.timeline_you)
        else -> reply.senderName ?: reply.senderId ?: stringResource(Res.string.timeline_reply_unknown)
    }
    val chatName = reply.fromChat?.name
    val name = if (chatName != null) stringResource(Res.string.private_reply_from_chat, sender, chatName) else sender
    val text = reply.content?.let { eventContentText(it) } ?: stringResource(Res.string.timeline_reply_loading)
    Row(
        modifier = Modifier
            .padding(bottom = 6.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(content.copy(alpha = 0.08f))
            .clickable(onClick = onClick)
            .height(IntrinsicSize.Min),
    ) {
        Box(Modifier.width(3.dp).fillMaxHeight().background(accent))
        Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
            Text(name, style = MaterialTheme.typography.labelMedium, color = accent, maxLines = 1)
            Text(
                text,
                style = MaterialTheme.typography.bodySmall,
                color = content.copy(alpha = 0.8f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun BubbleBody(
    content: EventContent,
    senderName: String,
    accountId: String,
    onOpenMedia: (ViewerItem) -> Unit,
    onVote: (List<String>) -> Unit,
    onEndPoll: () -> Unit,
    onAddPollAnswer: (String) -> Unit = {},
    onRespondToEvent: (EventResponse) -> Unit = {},
    /** Someone else's message (its photos and videos may be saved to the gallery). */
    received: Boolean = false,
    /** A place or live location: opens it on the chat's map. */
    onOpenLocation: (() -> Unit)? = null,
    /** The message's id, for what acts on it (joining a group it invites to). */
    eventId: String? = null,
) {
    val body = (content as? EventContent.Message)?.body ?: return
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    when (body) {
        is MessageBody.Text -> MessageText(body.text, body.html, MaterialTheme.typography.bodyLarge, readMore = true)
        is MessageBody.Emote -> MessageText(
            body.text,
            body.html,
            MaterialTheme.typography.bodyLarge,
            fontStyle = FontStyle.Italic,
            prefix = "* $senderName ",
            readMore = true,
        )
        is MessageBody.Notice -> MessageText(body.text, body.html, MaterialTheme.typography.bodyLarge, color = muted, readMore = true)
        is MessageBody.Redacted,
        is MessageBody.UnableToDecrypt,
        is MessageBody.Unsupported,
        -> {
            // A WhatsApp message Estuary can't show, or a view-once one that opens on the phone
            // only: tapping opens the chat in WhatsApp. (The other view-once placeholders are the
            // user's own or already opened.)
            val chat = LocalBubbleExtras.current?.chat
            val eventType = (body as? MessageBody.Unsupported)?.eventType
            val inWhatsApp = chat != null && chat.network == NetworkKind.WHATS_APP && eventType != null &&
                (eventType == "view_once_unavailable" || !eventType.startsWith("view_once"))
            // Verifying this device is what's missing: a tap leads there.
            val verify = LocalBubbleExtras.current?.onVerifyDevice.takeIf {
                (body as? MessageBody.UnableToDecrypt)?.reason.let { it == UndecryptableReason.NEEDS_VERIFICATION || it == UndecryptableReason.ONLY_VERIFIED_DEVICES }
            }
            val app = LocalApp.current
            val text = messageBodyText(body)
            Text(
                // "Unsupported message: Group invite · Open in WhatsApp" (the view-once text says so itself).
                if (inWhatsApp && eventType != "view_once_unavailable") stringResource(Res.string.wa_unsupported_open, text) else text,
                style = MaterialTheme.typography.bodyMedium,
                fontStyle = FontStyle.Italic,
                color = if (inWhatsApp || verify != null) MaterialTheme.colorScheme.primary else muted,
                modifier = when {
                    inWhatsApp -> Modifier.clickable { app.calls.openInWhatsApp(chat) }
                    verify != null -> Modifier.clickable(onClick = verify)
                    else -> Modifier
                },
            )
        }
        is MessageBody.Media -> MediaContent(body, accountId, onOpenMedia, received)
        is MessageBody.Location -> LocationContent(body, onOpenLocation)
        is MessageBody.Contact -> ContactContent(body, accountId)
        is MessageBody.StickerPack -> StickerPackContent(body, accountId)
        is MessageBody.Poll -> PollContent(body, onVote, onEndPoll, onAddPollAnswer)
        is MessageBody.Event -> EventCard(body.event, accountId, onRespondToEvent)
        is MessageBody.GroupInvite -> GroupInviteCard(body, LocalBubbleExtras.current?.chat, eventId, canJoin = received)
        is MessageBody.Scheduled -> WaitingScheduled(body.atMs)
    }
}

@Composable
private fun ColumnScope.BubbleFooter(
    timestampMs: ULong,
    edited: Boolean,
    sendState: SendState,
    own: Boolean,
    showTime: Boolean,
    /** On a small background of its own (for messages without a bubble). */
    pill: Boolean = false,
    /** How many saw it (WhatsApp channel posts). */
    views: ULong? = null,
) {
    val muted = LocalContentColor.current.copy(alpha = 0.7f)
    // No tick for sent messages: "Seen by …" under the bubble says more.
    val status = own && sendState != SendState.Sent
    if (!showTime && !edited && !status && views == null) return
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier
            .align(Alignment.End)
            .padding(top = 2.dp)
            .then(
                if (pill) {
                    Modifier
                        .background(MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.85f), CircleShape)
                        .padding(horizontal = 6.dp, vertical = 1.dp)
                } else {
                    Modifier
                },
            ),
    ) {
        if (views != null) {
            Text(stringResource(Res.string.channel_views, compactCount(views)), style = MaterialTheme.typography.labelSmall, color = muted)
        }
        if (edited) {
            Text(stringResource(Res.string.timeline_edited), style = MaterialTheme.typography.labelSmall, color = muted)
        }
        if (showTime) {
            Text(remember(timestampMs) { formatTime(timestampMs) }, style = MaterialTheme.typography.labelSmall, color = muted)
        }
        if (status) {
            when (sendState) {
                SendState.Sending -> SendingClock(muted, size = 12.dp)
                SendState.Sent -> Unit
                is SendState.Failed -> Icon(
                    Icons.Default.Warning,
                    contentDescription = stringResource(Res.string.timeline_send_failed),
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

/** A line about the chat (a room event, the start); [chip]: on a background, to read on a wallpaper. */
@Composable
private fun CenteredNote(text: String, chip: Boolean = false) {
    if (!chip) {
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 6.dp),
        )
        return
    }
    Box(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp), contentAlignment = Alignment.Center) {
        Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.9f)) {
            Text(
                text,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            )
        }
    }
}

/**
 * A call in the chat: its kind and how it went, and when; tapping calls back (Matrix: joins the
 * call while it lasts). A missed call shows in red.
 */
@Composable
private fun CallLogRow(row: TimelineRow.CallLog, onCall: (() -> Unit)?) {
    val missed = row.call.outcome == CallOutcome.MISSED && !row.isOwn
    val color = if (missed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    val label = stateChangeText(row.call, row.isOwn)
    val callBack = stringResource(Res.string.call_log_call_back)
    Box(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp), contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.9f),
            modifier = if (onCall != null) {
                Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClickLabel = callBack, onClick = onCall)
            } else {
                Modifier
            },
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Icon(
                    painterResource(if (row.call.video) Res.drawable.ic_videocam else Res.drawable.ic_call),
                    contentDescription = null,
                    tint = color,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(label, style = MaterialTheme.typography.labelLarge, color = color)
                Spacer(Modifier.width(8.dp))
                Text(
                    formatTime(row.timestampMs.toULong()),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** What the chat's preferences change about its messages. */
@androidx.compose.runtime.Immutable
private data class BubbleLooks(
    /** Swiping a message this way replies to it, once it has moved this far (dp). */
    val replySwipe: ReplySwipe = ReplySwipe.Left,
    val replySwipeDistance: Int = 44,
    /** A tick when a swipe has gone far enough. */
    val swipeVibration: Boolean = true,
    /** What a double tap or click on a message does. */
    val doubleTap: DoubleTap = DoubleTap.Nothing,
    /** Reactions can be sent (not to a group the user left). */
    val canReact: Boolean = true,
    /** A message of only 1 to 3 emoji shows them large. */
    val largeEmoji: Boolean = true,
    /** A wallpaper is behind the messages. */
    val onWallpaper: Boolean = false,
)

@Composable
private fun DateChip(text: String) {
    Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainer) {
            Text(
                text,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            )
        }
    }
}

@Composable
private fun ReadMarker() {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
        HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.primary)
        Text(
            stringResource(Res.string.timeline_new_messages),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 8.dp),
        )
        HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.primary)
    }
}

/**
 * Message input: a rounded, outlined field on the screen's own background, with a send button that
 * appears once there is something to send, and the message being replied to above it. Sits above
 * the navigation bar (not in a bubble, which has none) and moves up with the keyboard.
 *
 * The field is a rich-text editor (RichComposer.kt): bold, lists, quotes and so on show as they are
 * typed, from the formatting bar, the selection menu or typed Markdown, and are sent as HTML
 * (Matrix) or WhatsApp's markers. A message starting with "/" may be a command (SlashCommands.kt).
 */
@OptIn(ExperimentalRichTextApi::class)
@Composable
private fun Composer(
    onSend: (ComposedMessage) -> Unit,
    /** A slash command that does something instead of sending; `true` once it's been done. */
    onCommand: suspend (SlashAction) -> Boolean,
    /** Says something under the chat (a command's wrong use). */
    onNotice: (UiText) -> Unit,
    draftKey: String,
    accountId: String,
    searchMembers: suspend (String) -> List<Member>,
    inBubble: Boolean,
    replyTo: TimelineEvent?,
    onCancelReply: () -> Unit,
    editing: TimelineEvent?,
    onCancelEdit: () -> Unit,
    onTextChange: (String) -> Unit,
    typing: TypingActivity,
    /** A voice message started or stopped being recorded (others are told, where the network does). */
    onRecording: (Boolean) -> Unit = {},
    isDirect: Boolean,
    onAttach: () -> Unit,
    onVoice: (Recording) -> Unit,
    /** Text shared from another app, added to the draft once. */
    incoming: String? = null,
    onIncomingUsed: () -> Unit = {},
    /** A GIF or sticker picked in the keyboard (e.g. Gboard). */
    onKeyboardImage: (String) -> Unit = {},
    /** Files or a picture pasted from the clipboard (desktop), to send like attached ones. */
    onPasteFiles: (List<String>) -> Unit = {},
    /**
     * The message the keyboard is on (↑ past the start of the text), shown above the field: the
     * reply too when it can be replied to.
     */
    target: TimelineEvent? = null,
    /** Moves the keyboard to the message above (-1) or below (1); false if nothing changed. */
    onWalk: (Int) -> Boolean = { false },
    /** The highlighted message's actions (Enter in an empty field, Shift+F10, the Menu key). */
    onTargetMenu: () -> Unit = {},
    /** Scrolls the messages a page up (-1) or down (1). */
    onPage: (Int) -> Unit = {},
    /**
     * A command for the chosen message (`/pin`, …; [Slash.Message]): run it, `true` if it went
     * ahead (the field then empties).
     */
    onMessageCommand: (MessageCommand, wants: Boolean?) -> Boolean = { _, _ -> false },
    /** `/edit` with a new text: the chosen message gets it now; `true` if it could. */
    onEditTo: (ComposedMessage) -> Boolean = { false },
    /** Formatting is written WhatsApp's way (else Matrix HTML). */
    whatsApp: Boolean = false,
    /** Show the formatting bar under the field. */
    formatting: Boolean = false,
    /** Shows or hides the formatting bar (while editing, in the attach button's place). */
    onToggleFormatting: () -> Unit = {},
    /** The network's sticker packs, if it has them (for the emoji panel). */
    stickers: (suspend () -> List<ImagePack>)? = null,
    onSticker: (PackImage) -> Unit = {},
    /** WhatsApp: sends one of the recent stickers (the emoji panel's Stickers tab). */
    recentStickers: SendRecentSticker? = null,
    /** WhatsApp groups: contacts not in the group, suggested for "@" too. */
    outsiders: OutsiderMentions? = null,
    /** Holding Send schedules the message for a time (Unix ms); `null`: it can't be. */
    onSchedule: ((ComposedMessage, Long) -> Unit)? = null,
    /**
     * WhatsApp: has WhatsApp keep the message and send it then instead (`true` once it does: the
     * text stays should it fail). Offered beside Estuary's own [onSchedule].
     */
    onScheduleWhatsApp: (suspend (ComposedMessage, Long) -> Boolean)? = null,
    /** WhatsApp: makes a sticker of a photo and sends it. */
    makeSticker: ((String) -> Unit)? = null,
    sendPackSticker: ((String) -> Unit)? = null,
    /** Only admins may send messages here (and the user isn't one): only commands run. */
    onlyAdmins: Boolean = false,
    /** No files or voice messages here. */
    textOnly: Boolean = false,
) {
    val emojiPrefs = LocalApp.current.preferences("emoji")
    val drafts = LocalApp.current.drafts
    // Settings › Messages › Enter sends.
    val enterSends = (LocalApp.current).prefs.prefs
        .collectAsStateWithLifecycle().value.enterSends.sends(LocalApp.current.platform.hardwareKeyboard)
    // The chat's draft, kept as it's typed (with its formatting).
    val editor = rememberSaveable(draftKey, saver = RichComposerSaver) {
        composerState().apply { loadDraft(drafts, draftKey) }
    }
    val colors = MaterialTheme.colorScheme
    LaunchedEffect(editor, colors) {
        // Each change rebuilds the editor's text, so only what differs is set.
        val config = editor.config
        if (config.linkColor != colors.primary) config.linkColor = colors.primary
        if (config.codeSpanBackgroundColor != colors.surfaceContainerHighest) config.codeSpanBackgroundColor = colors.surfaceContainerHighest
        if (config.codeSpanStrokeColor != Color.Transparent) config.codeSpanStrokeColor = Color.Transparent
    }
    // The text as typed (lines as lines) and the part before the cursor, which suggestions follow.
    val fieldText = editor.annotatedString.text
    val text = remember(fieldText) { editor.toText() }
    val beforeCursor = text.substring(0, editor.selection.min.coerceIn(0, text.length))
    // The emoji panel, in the keyboard's place.
    var emojiOpen by rememberSaveable { mutableStateOf(false) }
    // Opened while the keyboard was up: ignore the keyboard until it has gone.
    var keyboardLeaving by remember { mutableStateOf(false) }
    val formatLabels = rememberFormatLabels()
    val currentEditing by androidx.compose.runtime.rememberUpdatedState(editing)
    val currentOnTextChange by androidx.compose.runtime.rememberUpdatedState(onTextChange)
    // Content set here rather than typed (it isn't typing).
    val programmatic = remember { booleanArrayOf(false) }
    fun load(block: RichTextState.() -> Unit) {
        val before = editor.annotatedString.text
        programmatic[0] = true
        editor.block()
        // Nothing changed: no change will come to clear the mark.
        if (editor.annotatedString.text == before) programmatic[0] = false
    }
    LaunchedEffect(editor) {
        var last = editor.toText()
        // The draft is kept once typing pauses (and when the chat closes, below), not on every
        // key: each save converts the whole text and writes it to storage.
        var saving: kotlinx.coroutines.Job? = null
        snapshotFlow { editor.annotatedString.text }
            .collect {
                var now = editor.toText()
                val typed = !programmatic[0] && now != last
                // Typed Markdown becomes formatting; Enter on an empty quote line leaves the quote.
                if (typed && now.length > last.length) {
                    val changed = editor.applyTypingShortcut(whatsApp) ||
                        (now.getOrNull(editor.selection.min - 1) == '\n' && editor.leaveEmptyBlock())
                    if (changed) now = editor.toText()
                }
                programmatic[0] = false
                last = now
                if (typed) currentOnTextChange(now)
                if (currentEditing == null) {
                    saving?.cancel()
                    saving = launch {
                        kotlinx.coroutines.delay(DRAFT_SAVE_DELAY_MS)
                        saveDraft(drafts, draftKey, editor)
                    }
                }
            }
    }
    // Leaving the chat right after typing: the draft is kept now.
    androidx.compose.runtime.DisposableEffect(editor) {
        onDispose { if (currentEditing == null) saveDraft(drafts, draftKey, editor) }
    }
    LaunchedEffect(incoming) {
        val shared = incoming ?: return@LaunchedEffect
        if (!text.contains(shared)) {
            load { if (text.isBlank()) loadPlain(shared) else addTextAtIndex(annotatedString.text.length, "\n$shared") }
        }
        onIncomingUsed()
    }
    val mentions = remember { androidx.compose.runtime.mutableStateListOf<Mention>() }
    var suggestions by remember { mutableStateOf<List<Member>>(emptyList()) }
    var outsiderSuggestions by remember { mutableStateOf<List<Member>>(emptyList()) }
    val mentionQuery = mentionQuery(beforeCursor)
    LaunchedEffect(mentionQuery) {
        if (mentionQuery == null) {
            suggestions = emptyList()
            outsiderSuggestions = emptyList()
        } else {
            kotlinx.coroutines.delay(150)
            val members = searchMembers(mentionQuery)
            suggestions = members
            outsiderSuggestions = outsiders?.takeIf { mentionQuery.isNotBlank() }?.search(mentionQuery, members).orEmpty()
        }
    }
    // The "@…" being typed (before the cursor) becomes [label], standing for [mention].
    fun insertMention(label: String, mention: Mention) {
        val before = editor.toText().take(editor.selection.min)
        val at = before.lastIndexOf('@')
        if (at < 0) return
        editor.replaceTextRange(TextRange(at, before.length), "$label ")
        mentions += mention
        suggestions = emptyList()
        outsiderSuggestions = emptyList()
    }
    // Someone not in the group, picked: added first (the user is an admin), then mentioned.
    var adding by remember { mutableStateOf<Member?>(null) }
    val addScope = rememberCoroutineScope()
    adding?.let { person ->
        SheetDialog(
            onDismissRequest = { adding = null },
            title = { Text(stringResource(Res.string.mention_add_title, person.name)) },
            text = { Text(stringResource(Res.string.mention_add_text)) },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    adding = null
                    addScope.launch {
                        if (outsiders?.add(person) == true) insertMention("@" + person.name, Mention(person.userId, "@" + person.name))
                    }
                }) { Text(stringResource(Res.string.mention_add_confirm)) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { adding = null }) { Text(stringResource(Res.string.action_cancel)) }
            },
        )
    }
    // Matrix: "#" suggests the account's rooms and spaces, ":" custom emoji (ComposerReferences.kt).
    val references = rememberReferenceSuggestions(beforeCursor, accountId, enabled = !whatsApp, packs = stickers)
    val pickReference: (ReferencePick) -> Unit = { pick ->
        editor.replaceTextRange(TextRange(pick.start, beforeCursor.length), pick.replacement)
        pick.mention?.let { mentions += it }
    }
    // "/…" at the start: the commands it may be.
    val commandQuery = beforeCursor.takeIf { it.startsWith("/") && it.none(Char::isWhitespace) }?.substring(1)
    // The suggestions showing (commands, people, or rooms and emoji), in their order: a hardware
    // keyboard's ↑ and ↓ go through them, Enter or Tab picks the highlighted one (shown so with a
    // mouse and keyboard; on a phone with a keyboard it's the first, as before).
    // With a message chosen (↑, or a reply), its commands come first.
    val onMessage = target != null || replyTo != null
    val commandMatches = commandQuery?.let { matchingCommands(it, whatsApp, onMessage) }.orEmpty()
    val everyone = mentionQuery?.let { everyoneMention(it, whatsApp, isDirect) }
    val picks: List<(() -> Unit)?> = when {
        commandMatches.isNotEmpty() -> commandMatches.map { spec ->
            { editor.replaceTextRange(TextRange(0, beforeCursor.length), "/${spec.command} ") }
        }
        mentionQuery != null -> buildList {
            everyone?.let { e -> add { insertMention(e.text, e) } }
            suggestions.forEach { m -> add { insertMention("@" + m.name, Mention(m.userId, "@" + m.name)) } }
            // People outside the group can be picked only where they can be added.
            outsiderSuggestions.forEach { person -> add(if (outsiders?.canAdd == true) ({ adding = person }) else null) }
        }
        else -> referencePicks(references, beforeCursor).map { pick -> pick?.let { { pickReference(it) } } }
    }
    var highlighted by remember(beforeCursor) { mutableIntStateOf(0) }
    val highlight = highlighted.coerceIn(0, (picks.size - 1).coerceAtLeast(0))
    val shownHighlight = highlight.takeIf { LocalApp.current.platform.hardwareKeyboard }
    var showHelp by remember { mutableStateOf(false) }
    if (showHelp) CommandHelpDialog(whatsApp, onDismiss = { showHelp = false })
    val services = LocalApp.current
    val desktopRecording = services.platform.mouseAndKeyboard
    val recorder = remember { services.voiceRecorder() }
    var recording by remember { mutableStateOf(false) }
    var cancelling by remember { mutableStateOf(false) }
    var elapsed by remember { androidx.compose.runtime.mutableLongStateOf(0L) }
    val recordScope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val micPermission = rememberPermission(AppPermission.Microphone)
    val cancelRecording = {
        recorder.cancel()
        recording = false
    }
    AppBackHandler(enabled = desktopRecording && recording, onBack = cancelRecording)
    // What the others were last told: "recording audio…" or not.
    var toldRecording by remember { mutableStateOf(false) }
    LaunchedEffect(recording) {
        if (recording != toldRecording) {
            toldRecording = recording
            onRecording(recording)
        }
        while (recording) {
            elapsed = recorder.elapsedMs
            kotlinx.coroutines.delay(200)
        }
    }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose {
            recorder.cancel()
            if (toldRecording) onRecording(false)
        }
    }
    // Editing starts with the message's text and formatting; afterwards the draft comes back.
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(editing?.eventId) {
        val id = editing?.eventId
        if (id == editingId) return@LaunchedEffect
        editingId = id
        load {
            val html = editing?.formattedText()
            when {
                editing == null -> loadDraft(drafts, draftKey)
                html != null -> loadHtml(html)
                else -> loadPlain(editing.plainText().orEmpty())
            }
        }
    }
    val focus = remember { FocusRequester() }
    // With a hardware keyboard: the field has the cursor as soon as the chat opens (from the list,
    // search or a shortcut), so typing goes straight into it.
    if (LocalApp.current.platform.hardwareKeyboard) {
        LaunchedEffect(draftKey) { val _ = runCatching { focus.requestFocus() } }
    }
    val keyboard = LocalSoftwareKeyboardController.current
    val density = LocalDensity.current
    // The keyboard's height, read where it's needed rather than here: read here, the whole
    // composer would recompose on every frame of the keyboard's animation.
    val ime = WindowInsets.ime
    val imeBottom = { ime.getBottom(density) }
    val navigationBottom = if (inBubble) 0 else WindowInsets.navigationBars.getBottom(density)
    // The keyboard's height once it has settled, so the panel takes exactly its place.
    var keyboardHeight by remember { mutableIntStateOf(emojiPrefs.getInt(KEYBOARD_HEIGHT, 0)) }
    // Searching emoji: the keyboard is up for the panel's search box, and the panel stays (small).
    var emojiSearching by remember { mutableStateOf(false) }
    var lastImeBottom by remember { mutableIntStateOf(0) }
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    LaunchedEffect(emojiSearching) {
        // Left the search box for the message field: the keyboard is for typing now.
        if (!emojiSearching && emojiOpen && imeBottom() > 0) emojiOpen = false
    }
    LaunchedEffect(ime, density) {
        snapshotFlow { ime.getBottom(density) }.collectLatest { bottom ->
            val wasUp = lastImeBottom > 0
            lastImeBottom = bottom
            if (emojiSearching) {
                // The keyboard went away (back, or its hide key): the search ends, the panel stays.
                if (wasUp && bottom == 0) focusManager.clearFocus()
                return@collectLatest
            }
            if (keyboardLeaving) {
                if (bottom == 0) keyboardLeaving = false
                return@collectLatest
            }
            if (bottom == 0) return@collectLatest
            // Settled (a newer height cancels this).
            kotlinx.coroutines.delay(150)
            keyboardHeight = bottom
            if (emojiPrefs.getInt(KEYBOARD_HEIGHT, 0) != bottom) emojiPrefs.edit { putInt(KEYBOARD_HEIGHT, bottom) }
            // The keyboard came back (its button, or a tap in the field): the panel gives way.
            emojiOpen = false
        }
    }
    val panelHeight = with(density) {
        if (keyboardHeight > 0) (keyboardHeight - navigationBottom).toDp().coerceAtLeast(240.dp) else 300.dp
    }
    // While searching: the panel gives up to the keyboard only the room it takes, so the composer
    // glides (rather than dropping and jumping back) as the keyboard comes and goes.
    // Read in composition only while searching, which follows the keyboard frame by frame.
    val searchPanelHeight = if (!emojiSearching) {
        panelHeight
    } else {
        with(density) { (panelHeight - (imeBottom() - navigationBottom).coerceAtLeast(0).toDp()).coerceAtLeast(196.dp) }
    }
    // The emoji lists load once per process: start now, so the panel opens without waiting.
    LaunchedEffect(Unit) { EmojiData.load() }
    AppBackHandler(enabled = emojiOpen) { emojiOpen = false }
    val panelInKeyboardsPlace = emojiOpen && !emojiSearching
    val insets = when {
        panelInKeyboardsPlace && inBubble -> WindowInsets(0)
        panelInKeyboardsPlace -> WindowInsets.navigationBars
        inBubble -> WindowInsets.ime
        else -> WindowInsets.navigationBars.union(WindowInsets.ime)
    }
    LaunchedEffect(replyTo, editing) {
        if (replyTo != null || editing != null) {
            focus.requestFocus()
            keyboard?.show()
        }
    }
    val commandScope = rememberCoroutineScope()
    fun clear() {
        mentions.clear()
        if (editing == null) drafts.set(draftKey, "")
        load { loadPlain("") }
    }
    val send: () -> Unit = send@{
        if (text.isBlank()) return@send
        when (val slash = parseSlash(text.trim(), whatsApp, mentions)) {
            is Slash.Usage -> onNotice(Res.string.command_usage.with(commandUsageText(slash.spec)))
            is Slash.Run -> when (slash.action) {
                SlashAction.Help -> {
                    showHelp = true
                    clear()
                }
                else -> commandScope.launch { if (onCommand(slash.action)) clear() }
            }
            // "/edit new text": the chosen message gets it at once.
            is Slash.Message if slash.command == MessageCommand.Edit && slash.args.isNotBlank() -> {
                load { removeTextRange(TextRange(0, slash.length.coerceAtMost(annotatedString.text.length))) }
                if (onEditTo(composeMessage(editor, whatsApp, mentions, null))) clear()
            }
            is Slash.Message -> if (onMessageCommand(slash.command, slash.wants)) clear()
            // Admin-only group: nothing goes out, and the text stays.
            is Slash.Send if onlyAdmins -> onNotice(Res.string.composer_only_admins.with())
            Slash.None if onlyAdmins -> onNotice(Res.string.composer_only_admins.with())
            is Slash.Send -> {
                // The command goes; what follows is the message.
                load { removeTextRange(TextRange(0, slash.length.coerceAtMost(annotatedString.text.length))) }
                slash.prefix?.let { prefix ->
                    load { addTextAtIndex(0, if (toText().isBlank()) prefix else "$prefix ") }
                }
                onSend(composeMessage(editor, whatsApp, mentions, slash.spec))
                clear()
            }
            Slash.None -> {
                onSend(composeMessage(editor, whatsApp, mentions, null))
                clear()
            }
        }
    }
    // "Send later" (hold Send): the message as it would be sent, at the time picked.
    var scheduling by remember { mutableStateOf(false) }
    val scheduleWith: (Long, (ComposedMessage) -> Unit) -> Unit = schedule@{ at, deliver ->
        if (text.isBlank() || onSchedule == null) return@schedule
        if (onlyAdmins) {
            onNotice(Res.string.composer_only_admins.with())
            return@schedule
        }
        when (val slash = parseSlash(text.trim(), whatsApp, mentions)) {
            is Slash.Send -> {
                load { removeTextRange(TextRange(0, slash.length.coerceAtMost(annotatedString.text.length))) }
                slash.prefix?.let { prefix ->
                    load { addTextAtIndex(0, if (toText().isBlank()) prefix else "$prefix ") }
                }
                deliver(composeMessage(editor, whatsApp, mentions, slash.spec))
            }
            Slash.None -> deliver(composeMessage(editor, whatsApp, mentions, null))
            else -> onNotice(Res.string.schedule_command.with())
        }
    }
    if (scheduling) {
        ScheduleSendDialog(
            onPick = { at ->
                scheduling = false
                scheduleWith(at) { message ->
                    onSchedule?.invoke(message, at)
                    clear()
                }
            },
            onDismiss = { scheduling = false },
            onPickWhatsApp = onScheduleWhatsApp?.let { send ->
                { at ->
                    scheduling = false
                    scheduleWith(at) { message -> commandScope.launch { if (send(message, at)) clear() } }
                }
            },
            // WhatsApp's scheduled messages can't answer one.
            whatsAppUnavailable = replyTo != null,
        )
    }
    Column(
        Modifier
            .fillMaxWidth()
            // F6's last stop: the message box.
            .focusRegion(2, target = focus)
            // Opaque, so messages scrolled underneath don't show through the floating field.
            .background(colors.background)
            .windowInsetsPadding(insets)
            .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 10.dp),
    ) {
        AnimatedVisibility(visible = typing.isActive) {
            Text(
                typingText(typing, isDirect),
                style = MaterialTheme.typography.labelMedium,
                color = colors.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 12.dp, bottom = 4.dp),
            )
        }
        if (commandQuery != null) {
            CommandSuggestions(commandQuery, whatsApp, highlighted = shownHighlight, onMessage = onMessage) { spec ->
                editor.replaceTextRange(TextRange(0, beforeCursor.length), "/${spec.command} ")
            }
        }
        if (mentionQuery != null) {
            // The "@…" being typed is replaced by the person picked.
            MentionSuggestions(
                members = suggestions,
                accountId = accountId,
                onPick = { member -> insertMention("@" + member.name, Mention(member.userId, "@" + member.name)) },
                everyone = everyone,
                onPickEveryone = { everyone -> insertMention(everyone.text, everyone) },
                outsiders = outsiderSuggestions,
                canAddOutsiders = outsiders?.canAdd == true,
                onPickOutsider = { adding = it },
                highlighted = shownHighlight,
            )
        }
        ReferenceSuggestionList(references, beforeCursor, accountId, onPick = pickReference, highlighted = shownHighlight)
        // A highlighted message that can't be replied to shows the same bar, as "selected".
        val barEvent = replyTo ?: target
        AnimatedVisibility(visible = barEvent != null) {
            barEvent?.let { ReplyBar(it, onCancelReply, selected = replyTo == null, walking = target != null) }
        }
        AnimatedVisibility(visible = editing != null) {
            editing?.let { EditBar(onCancelEdit) }
        }
        Row(verticalAlignment = Alignment.Bottom) {
            if (editing == null && (onlyAdmins || textOnly)) {
                Spacer(Modifier.width(12.dp))
            } else if (editing == null) {
                IconButton(onClick = onAttach, modifier = Modifier.size(44.dp)) {
                    Icon(painterResource(Res.drawable.ic_attach), stringResource(Res.string.composer_attach), tint = colors.onSurfaceVariant)
                }
            } else {
                // Nothing to attach to an edit, but its formatting can change: the bar's switch.
                IconButton(onClick = onToggleFormatting, modifier = Modifier.size(44.dp)) {
                    Icon(
                        painterResource(Res.drawable.ic_text_format),
                        stringResource(if (formatting) Res.string.attach_formatting_hide else Res.string.attach_formatting_show),
                        tint = if (formatting) colors.primary else colors.onSurfaceVariant,
                    )
                }
            }
            if (!recording) {
                IconButton(
                    onClick = {
                        if (emojiOpen) {
                            focus.requestFocus()
                            keyboard?.show()
                            // On a phone the keyboard coming up closes the panel (it takes its
                            // place); the desktop has none, so the panel goes now.
                            if (services.platform.mouseAndKeyboard) emojiOpen = false
                        } else {
                            keyboardLeaving = imeBottom() > 0
                            emojiOpen = true
                            keyboard?.hide()
                        }
                    },
                    modifier = Modifier.size(44.dp),
                ) {
                    Icon(
                        painterResource(if (emojiOpen) Res.drawable.ic_keyboard else Res.drawable.ic_sticker),
                        stringResource(if (emojiOpen) Res.string.composer_keyboard else Res.string.composer_emoji),
                        tint = colors.onSurfaceVariant,
                    )
                }
            }
            if (recording) {
                RecordingBar({ elapsed }, cancelling, Modifier.weight(1f), showSlideHint = !desktopRecording)
            } else {
                // The editor's text field refuses keyboard content, so it's taken here (GIFs and
                // stickers from the keyboard are sent right away, like WhatsApp does).
                AcceptKeyboardImages(onImage = onKeyboardImage, modifier = Modifier.weight(1f)) {
                    var layout by remember { mutableStateOf<androidx.compose.ui.text.TextLayoutResult?>(null) }
                    val quoteBar = colors.outline
                    BasicRichTextEditor(
                        state = editor,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                        cursorBrush = SolidColor(colors.primary),
                        maxLines = 6,
                        // Enter sends: the keyboard shows a Send key instead of a new line.
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Sentences,
                            imeAction = if (enterSends) ImeAction.Send else ImeAction.Default,
                        ),
                        keyboardActions = KeyboardActions(onSend = { send() }),
                        onTextLayout = { layout = it },
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focus)
                            .suggestionKeys(
                                count = picks.size,
                                onMove = { step -> highlighted = (highlight + step).mod(picks.size) },
                                onPick = { picks.getOrNull(highlight)?.invoke() },
                            )
                            // Esc drops the highlight, reply or edit; ↑ past the text goes through the
                            // messages above.
                            .composerKeys(
                                onEscape = when {
                                    editing != null -> onCancelEdit
                                    replyTo != null || target != null -> onCancelReply
                                    else -> null
                                },
                                onWalk = onWalk.takeIf { editing == null },
                                walking = target != null,
                                atStart = { editor.annotatedString.text.isEmpty() || (editor.selection.collapsed && editor.selection.start == 0) },
                                empty = { editor.annotatedString.text.isBlank() },
                                onMenu = onTargetMenu,
                                onPage = onPage,
                            )
                            .sendOnEnter(enterSends, onNewLine = { editor.insertAtCursor("\n") }, onSend = send)
                            .pasteFiles(onPasteFiles)
                            // Bold, italic, … over selected text.
                            .formattingMenu(editor, formatLabels),
                        decorationBox = { field ->
                            Box(
                                contentAlignment = Alignment.CenterStart,
                                modifier = Modifier
                                    .heightIn(min = 44.dp)
                                    .border(1.dp, colors.outlineVariant, RoundedCornerShape(22.dp))
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                            ) {
                                if (text.isEmpty()) {
                                    Text(
                                        stringResource(if (onlyAdmins) Res.string.composer_only_admins_hint else Res.string.composer_placeholder),
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = colors.onSurfaceVariant,
                                    )
                                }
                                Box(Modifier.clipToBounds().drawBehind { drawQuoteBars(editor, layout, quoteBar) }) { field() }
                            }
                        },
                    )
                }
            }
            if (desktopRecording && recording) {
                IconButton(onClick = cancelRecording) {
                    Icon(Icons.Default.Close, stringResource(Res.string.action_cancel))
                }
                IconButton(onClick = {
                    recording = false
                    recorder.stop()?.let(onVoice)
                }) {
                    Icon(Icons.AutoMirrored.Filled.Send, stringResource(Res.string.composer_send), tint = colors.primary)
                }
            } else if ((onlyAdmins || textOnly) && text.isBlank() && editing == null) {
                // No voice messages either (where only admins write, the field is for commands).
            } else if (text.isNotBlank() || editing != null) {
                // Tap sends; hold to send later.
                val haptics = LocalHapticFeedback.current
                val canSchedule = onSchedule != null && editing == null
                val desktop = LocalApp.current.platform.mouseAndKeyboard
                if (desktop && canSchedule) {
                    IconButton(onClick = { scheduling = true }, modifier = Modifier.size(32.dp, 44.dp)) {
                        Icon(Icons.Default.KeyboardArrowDown, stringResource(Res.string.schedule_title))
                    }
                }
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .padding(start = 8.dp)
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(colors.primary)
                        // Right-click: schedule, as a long press does.
                        .onSecondaryClick(if (canSchedule) ({ scheduling = true }) else null)
                        .combinedClickable(
                            onClickLabel = stringResource(Res.string.composer_send),
                            onLongClickLabel = if (canSchedule && !desktop) stringResource(Res.string.schedule_title) else null,
                            onLongClick = if (canSchedule && !desktop) {
                                {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    scheduling = true
                                }
                            } else {
                                null
                            },
                            onClick = send,
                        ),
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.Send,
                        stringResource(Res.string.composer_send),
                        tint = colors.onPrimary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            } else if (desktopRecording) {
                IconButton(onClick = {
                    if (!micPermission.granted) {
                        micPermission.request()
                    } else if (recorder.start(recordScope)) {
                        elapsed = 0
                        recording = true
                    }
                }) {
                    Icon(painterResource(Res.drawable.ic_mic), stringResource(Res.string.composer_start_recording), tint = colors.primary)
                }
            } else {
                // Hold to record; slide left to cancel; let go to send.
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .padding(start = 8.dp)
                        .size(if (recording) 56.dp else 44.dp)
                        .clip(CircleShape)
                        .background(if (recording) colors.error else colors.primary)
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown()
                                if (!micPermission.granted) {
                                    micPermission.request()
                                    return@awaitEachGesture
                                }
                                if (!recorder.start(recordScope)) return@awaitEachGesture
                                recording = true
                                cancelling = false
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                val cancelAt = 120.dp.toPx()
                                while (true) {
                                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                    cancelling = change.position.x - down.position.x < -cancelAt
                                    if (!change.pressed) break
                                }
                                recording = false
                                if (cancelling) recorder.cancel() else recorder.stop()?.let(onVoice)
                            }
                        },
                ) {
                    Icon(painterResource(Res.drawable.ic_mic), stringResource(Res.string.composer_record), tint = colors.onPrimary)
                }
            }
        }
        // Under the field: the selection menu appears above it.
        AnimatedVisibility(visible = formatting && !recording) {
            FormattingBar(editor, whatsApp)
        }
        if (emojiOpen && !recording) {
            ComposerEmojiPanel(
                accountId = accountId,
                // While searching: the box and a few rows of results above the keyboard.
                height = if (emojiSearching) searchPanelHeight else panelHeight,
                searching = emojiSearching,
                onSearching = { emojiSearching = it },
                onEmoji = { editor.insertAtCursor(it) },
                onBackspace = { editor.deleteBeforeCursor() },
                stickers = stickers,
                onSticker = {
                    emojiOpen = false
                    onSticker(it)
                },
                // Stays open after sending one, as on WhatsApp.
                recentStickers = recentStickers,
                makeSticker = makeSticker,
                sendPackSticker = sendPackSticker,
                // Matrix: custom emoji go in the text as ":shortcode:" and are sent as pictures.
                onCustomEmoji = { image ->
                    val code = shortcodeText(image)
                    editor.insertAtCursor(code)
                    mentions += Mention(image.url, code)
                },
            )
        }
    }
}

/** A quote's bar beside its lines in the composer. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawQuoteBars(
    editor: RichTextState,
    layout: androidx.compose.ui.text.TextLayoutResult?,
    color: Color,
) {
    layout ?: return
    val length = layout.layoutInput.text.length
    if (length != editor.annotatedString.length) return
    for (range in editor.annotatedString.paragraphStyles) {
        if (range.item.textIndent != QuoteIndent || range.start >= length) continue
        val first = layout.getLineForOffset(range.start)
        val last = layout.getLineForOffset((range.end - 1).coerceIn(range.start, length - 1))
        drawRect(
            color,
            topLeft = androidx.compose.ui.geometry.Offset(0f, layout.getLineTop(first)),
            size = androidx.compose.ui.geometry.Size(3.dp.toPx(), layout.getLineBottom(last) - layout.getLineTop(first)),
        )
    }
}

/** The keyboard's last height, so the emoji panel matches it before the keyboard was seen. */
/** Where the composer keeps the keyboard's height (in the emoji preferences), for the emoji panel. */
private const val KEYBOARD_HEIGHT = "keyboard_height"

/** While recording: a red dot, the time, and how to cancel. */
@Composable
private fun RecordingBar(elapsedMs: () -> Long, cancelling: Boolean, modifier: Modifier = Modifier, showSlideHint: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier.heightIn(min = 44.dp).padding(horizontal = 12.dp),
    ) {
        Box(Modifier.size(10.dp).background(colors.error, CircleShape))
        Text(
            formatDuration(elapsedMs()),
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(start = 8.dp),
        )
        if (showSlideHint) Text(
            stringResource(if (cancelling) Res.string.recording_release_cancel else Res.string.recording_slide_cancel),
            style = MaterialTheme.typography.bodyMedium,
            color = if (cancelling) colors.error else colors.onSurfaceVariant,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f),
        )
    }
}

/** Attach: photos and videos, the camera (a photo or a video), or any file. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AttachSheet(
    onDismiss: () -> Unit,
    onGallery: () -> Unit,
    /** `null`: no camera here (also for [onVideo]). */
    onCamera: (() -> Unit)?,
    onVideo: (() -> Unit)?,
    onFile: () -> Unit,
    onPoll: () -> Unit,
    onLocation: () -> Unit,
    /** `null`: no contacts to pick from here. */
    onContact: (() -> Unit)?,
    formattingShown: Boolean,
    onFormatting: () -> Unit,
    /** Sets up an event (WhatsApp); `null`: the chat can't have them. */
    onEvent: (() -> Unit)? = null,
    /** Makes a WhatsApp call link to send; `null`: not here. */
    onCallLink: (() -> Unit)? = null,
    /** The room's widgets; `null`: it has none. */
    onWidgets: (() -> Unit)? = null,
) {
    AppPopup(onDismissRequest = onDismiss, scrollable = true) {
        Column(Modifier.padding(bottom = 24.dp)) {
            listOfNotNull(
                Triple(Res.drawable.ic_image, Res.string.attach_gallery, onGallery),
                onCamera?.let { Triple(Res.drawable.ic_camera, Res.string.attach_camera, it) },
                onVideo?.let { Triple(Res.drawable.ic_videocam, Res.string.attach_video, it) },
                Triple(Res.drawable.ic_file, Res.string.attach_file, onFile),
                Triple(Res.drawable.ic_poll, Res.string.attach_poll, onPoll),
                onEvent?.let { Triple(Res.drawable.ic_schedule, Res.string.attach_event, it) },
                Triple(Res.drawable.ic_location, Res.string.attach_location, onLocation),
                onContact?.let { Triple(Res.drawable.ic_contact, Res.string.attach_contact, it) },
                onCallLink?.let { Triple(Res.drawable.ic_call, Res.string.attach_call_link, it) },
                onWidgets?.let { Triple(Res.drawable.ic_extension, Res.string.attach_widgets, it) },
                Triple(
                    Res.drawable.ic_text_format,
                    if (formattingShown) Res.string.attach_formatting_hide else Res.string.attach_formatting_show,
                    onFormatting,
                ),
            ).forEach { (icon, label, action) ->
                androidx.compose.material3.ListItem(
                    leadingContent = { Icon(painterResource(icon), null) },
                    colors = androidx.compose.material3.ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                    modifier = Modifier.clickable {
                        onDismiss()
                        action()
                    },
                ) { Text(stringResource(label)) }
            }
        }
    }
}

/** In the composer's place in a group the user is no longer in: its messages can only be read. */
@Composable
private fun LeftGroupBar() {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Text(
            stringResource(Res.string.composer_left_group),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.navigationBarsPadding().fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
        )
    }
}

/** "Editing message" above the composer, with a way to cancel. */
@Composable
private fun EditBar(onCancel: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(colors.surfaceContainer)
            .padding(start = 12.dp),
    ) {
        Icon(Icons.Default.Edit, contentDescription = null, tint = colors.primary, modifier = Modifier.size(18.dp))
        Text(
            stringResource(Res.string.composer_editing),
            style = MaterialTheme.typography.labelLarge,
            color = colors.primary,
            modifier = Modifier.weight(1f).padding(start = 8.dp),
        )
        IconButton(onClick = onCancel) {
            Icon(Icons.Default.Close, stringResource(Res.string.action_cancel))
        }
    }
}

/** "Replying to …" above the composer, with the quoted text and a way to cancel. */
@Composable
private fun ReplyBar(
    replyTo: TimelineEvent,
    onCancel: () -> Unit,
    /** Highlighted with the keyboard, but not a reply (it can't be replied to). */
    selected: Boolean = false,
    /** Chosen with the keyboard: how to go on is shown, and read out by screen readers. */
    walking: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val name = if (replyTo.isOwn) stringResource(Res.string.timeline_you) else replyTo.senderName ?: replyTo.senderId
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(colors.surfaceContainer)
            .height(IntrinsicSize.Min),
    ) {
        Box(Modifier.width(4.dp).fillMaxHeight().background(colors.primary))
        Column(
            Modifier
                .weight(1f)
                .padding(horizontal = 12.dp, vertical = 6.dp)
                .then(if (walking) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (selected) stringResource(Res.string.composer_selected, name) else stringResource(Res.string.timeline_replying_to, name),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (walking) {
                    Spacer(Modifier.weight(1f))
                    WalkKeys()
                }
            }
            Text(
                eventContentText(replyTo.content),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onCancel) {
            Icon(Icons.Default.Close, stringResource(Res.string.timeline_reply_cancel))
        }
    }
}


/**
 * The keys for going on from a message chosen with the keyboard, as small muted keycaps (↑↓, ↵,
 * Esc) beside the bar's title; the sentence saying what they do shows on hover, and is what
 * screen readers read.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WalkKeys() {
    val hint = stringResource(Res.string.composer_walk_hint)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
    val edge = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        state = rememberTooltipState(),
        tooltip = { PlainTooltip { Text(hint) } },
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 8.dp).clearAndSetSemantics { contentDescription = hint },
        ) {
            listOf("↑↓", "↵", "Esc").forEach { key ->
                Text(
                    key,
                    style = MaterialTheme.typography.labelSmall,
                    color = muted,
                    maxLines = 1,
                    modifier = Modifier
                        .border(1.dp, edge, RoundedCornerShape(4.dp))
                        .padding(horizontal = 4.dp),
                )
            }
        }
    }
}

/** How long typing pauses before the draft is kept. */
private const val DRAFT_SAVE_DELAY_MS = 500L

/** How long a message scrolled to stays highlighted. */
private const val HIGHLIGHT_MS = 1600L

/** How much of the list Page Up and Page Down scroll. */
private const val PAGE_FRACTION = 0.85f

/** What the composer's keys ask of the message list beside it (Page Up/Down, a message's actions). */
internal class ListRequests {
    val pages = kotlinx.coroutines.flow.MutableSharedFlow<Int>(extraBufferCapacity = 4)
    val menus = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val commands = kotlinx.coroutines.flow.MutableSharedFlow<MessageRequest>(extraBufferCapacity = 4)
}

/** A command typed for the chosen message ([Slash.Message]), for the list to run. */
internal data class MessageRequest(val command: MessageCommand, val wants: Boolean?)

/** At most this many pages of older messages load to reach the first unread one. */
private const val MAX_UNREAD_PAGES = 8

/** Pages loaded looking for a message to show (30 messages each) before giving up. */
private const val MAX_FOCUS_PAGES = 100

/**
 * The tint of a selected message, or one jumped to: fades in and out, drawn (rounded) behind the
 * message. It changes only what's drawn: no recomposing while it fades, and no layer for messages
 * that are never highlighted.
 */
@Composable
private fun Modifier.highlight(on: Boolean): Modifier {
    val tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
    val shown = animateFloatAsState(if (on) 1f else 0f, label = "highlight")
    return drawBehind {
        val amount = shown.value
        if (amount > 0f) {
            drawRoundRect(tint.copy(alpha = tint.alpha * amount), cornerRadius = CornerRadius(HIGHLIGHT_CORNER.toPx()))
        }
    }
}

private val HIGHLIGHT_CORNER = 12.dp
