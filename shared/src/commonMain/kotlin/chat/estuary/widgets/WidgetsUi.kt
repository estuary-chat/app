package chat.estuary.widgets

import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.roundToInt
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.estuary.app.LocalApp
import chat.estuary.core.ChatRef
import chat.estuary.core.CoreException
import chat.estuary.core.NetworkKind
import chat.estuary.core.RoomWidget
import chat.estuary.core.WidgetClient
import chat.estuary.core.WidgetKind
import chat.estuary.core.userMessage
import chat.estuary.platform.Platform
import chat.estuary.platform.toast
import chat.estuary.resources.Res
import chat.estuary.resources.action_back
import chat.estuary.resources.action_cancel
import chat.estuary.resources.ic_align_bottom
import chat.estuary.resources.ic_align_top
import chat.estuary.resources.ic_extension
import chat.estuary.resources.ic_fullscreen
import chat.estuary.resources.widget_add
import chat.estuary.resources.widget_cap_calls
import chat.estuary.resources.widget_cap_download
import chat.estuary.resources.widget_cap_read
import chat.estuary.resources.widget_cap_read_state
import chat.estuary.resources.widget_cap_read_to_device
import chat.estuary.resources.widget_cap_schedule
import chat.estuary.resources.widget_cap_send
import chat.estuary.resources.widget_cap_send_state
import chat.estuary.resources.widget_cap_send_to_device
import chat.estuary.resources.widget_caps_allow
import chat.estuary.resources.widget_caps_deny
import chat.estuary.resources.widget_caps_more_title
import chat.estuary.resources.widget_caps_note
import chat.estuary.resources.widget_caps_reads_messages
import chat.estuary.resources.widget_caps_title
import chat.estuary.resources.widget_close
import chat.estuary.resources.widget_consent_body
import chat.estuary.resources.widget_consent_body_unknown
import chat.estuary.resources.widget_consent_title
import chat.estuary.resources.widget_count
import chat.estuary.resources.widget_cover_top_bar
import chat.estuary.resources.widget_failed
import chat.estuary.resources.widget_full_screen
import chat.estuary.resources.widget_hide_chip
import chat.estuary.resources.widget_identity_allow
import chat.estuary.resources.widget_identity_body
import chat.estuary.resources.widget_identity_deny
import chat.estuary.resources.widget_identity_title
import chat.estuary.resources.widget_integration_body
import chat.estuary.resources.widget_integration_not_now
import chat.estuary.resources.widget_integration_sign_in
import chat.estuary.resources.widget_integration_title
import chat.estuary.resources.widget_leave_full_screen
import chat.estuary.resources.widget_more
import chat.estuary.resources.widget_move_down
import chat.estuary.resources.widget_move_side
import chat.estuary.resources.widget_move_up
import chat.estuary.resources.widget_open
import chat.estuary.resources.widget_open_browser
import chat.estuary.resources.widget_opening
import chat.estuary.resources.widget_opens_jitsi
import chat.estuary.resources.widget_refused_anyway
import chat.estuary.resources.widget_refused_body
import chat.estuary.resources.widget_refused_title
import chat.estuary.resources.widget_reload
import chat.estuary.resources.widget_remove
import chat.estuary.resources.widget_remove_confirm
import chat.estuary.resources.widget_remove_failed
import chat.estuary.resources.widget_reset_permissions
import chat.estuary.resources.widget_resize
import chat.estuary.resources.widget_retry
import chat.estuary.resources.widget_section_summary
import chat.estuary.resources.widget_show_chip
import chat.estuary.resources.widget_show_top_bar
import chat.estuary.resources.widget_subject_audio
import chat.estuary.resources.widget_subject_deletions
import chat.estuary.resources.widget_subject_encrypted
import chat.estuary.resources.widget_subject_files
import chat.estuary.resources.widget_subject_members
import chat.estuary.resources.widget_subject_messages
import chat.estuary.resources.widget_subject_name
import chat.estuary.resources.widget_subject_notices
import chat.estuary.resources.widget_subject_permissions
import chat.estuary.resources.widget_subject_picture
import chat.estuary.resources.widget_subject_pictures
import chat.estuary.resources.widget_subject_reactions
import chat.estuary.resources.widget_subject_stickers
import chat.estuary.resources.widget_subject_text
import chat.estuary.resources.widget_subject_topic
import chat.estuary.resources.widget_subject_videos
import chat.estuary.resources.widget_subject_widgets
import chat.estuary.resources.widget_title
import chat.estuary.resources.widget_unnamed
import chat.estuary.ui.common.AppBackHandler
import chat.estuary.ui.common.AppPopup
import chat.estuary.ui.common.SheetDialog
import chat.estuary.ui.common.coreViewModel
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/*
 * Widgets (room widgets) in a chat, as agreed with the user:
 * - a one-line chip above the messages lists them until it's closed (it comes back when the
 *   room's widgets change, or from the attach sheet or chat info);
 * - one opens over the bottom of the chat (the desktop or a wide window: beside the messages),
 *   can move up above the messages (the chat stays usable) or to full screen with a short bar;
 * - each widget opens where it was last, on this device.
 * The page itself never reloads when it moves (WidgetPage).
 */

/** Whether the chat is wide enough for a widget beside the messages. */
private val LocalWide = staticCompositionLocalOf { false }

private val WIDE = 720.dp

/** The chat's widgets, for a Matrix room (`null` elsewhere). */
@Composable
fun rememberWidgets(chat: ChatRef): WidgetsViewModel? {
    if (chat.network != NetworkKind.MATRIX) return null
    val app = LocalApp.current
    return coreViewModel(key = "widgets:${chat.accountId}:${chat.id}") {
        WidgetsViewModel(it, chat, WidgetPrefs(app.preferences("extensions")))
    }
}

/** Opens widgets from the chat screen: what the widget is told about the app, and where links go. */
class WidgetOpener internal constructor(
    val viewModel: WidgetsViewModel,
    private val client: () -> WidgetClient,
    private val platform: Platform,
) {
    fun open(widget: RoomWidget) = viewModel.request(widget, client(), platform::openInBrowser, platform::openLink)

    fun take(request: WidgetRequest) = viewModel.take(request, client(), platform::openInBrowser, platform::openLink)

    /** Tells the open widget how the app looks now, if that changed since it was last told. */
    fun themeChanged() = viewModel.themeChanged(client())
}

/**
 * The app's colours as Estuary's own widgets read them (`$chat.estuary.client_colors`): RRGGBB,
 * joined with dots. They take all 29 in exactly this order, or none.
 */
internal fun ColorScheme.forWidgets(): String = listOf(
    primary, onPrimary, primaryContainer, onPrimaryContainer,
    secondary, onSecondary, secondaryContainer, onSecondaryContainer,
    tertiary, onTertiary, tertiaryContainer, onTertiaryContainer,
    error, onError, errorContainer, onErrorContainer,
    surface, onSurface, onSurfaceVariant, outline, outlineVariant,
    surfaceContainerLowest, surfaceContainerLow, surfaceContainer,
    surfaceContainerHigh, surfaceContainerHighest,
    inverseSurface, inverseOnSurface, inversePrimary,
).joinToString(".") { (it.toArgb() and 0xFFFFFF).toString(16).padStart(6, '0') }

@Composable
fun rememberWidgetOpener(viewModel: WidgetsViewModel): WidgetOpener {
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.surface.luminance() < 0.5f
    val colors = remember(scheme) { scheme.forWidgets() }
    val language = LocalLocale.current.toLanguageTag()
    val platform = LocalApp.current.platform
    return remember(viewModel, dark, colors, language) {
        WidgetOpener(
            viewModel,
            {
                WidgetClient(
                    clientId = if (platform.chatWindows) "chat.estuary.desktop" else "chat.estuary.android",
                    theme = if (dark) "dark" else "light",
                    colors = colors,
                    language = language,
                    parentUrl = widgetParentUrl(),
                )
            },
            platform,
        )
    }
}

/** The widget's site, as shown next to its name: the host of its address. */
fun widgetDomain(url: String): String? {
    val afterScheme = url.substringAfter("://", "")
    val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
    val host = authority.substringAfterLast('@').lowercase()
    return host.ifBlank { null }
}

@Composable
private fun widgetName(widget: RoomWidget): String =
    widget.name ?: widgetDomain(widget.url) ?: stringResource(Res.string.widget_unnamed)

/**
 * The chat and its open widget: beside it (wide), over the bottom of it, or over all of it;
 * and the widget's questions. [content] stays where it is whatever the widget does.
 */
@Composable
fun WidgetsLayout(viewModel: WidgetsViewModel?, opener: WidgetOpener?, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    if (viewModel == null || opener == null) {
        Box(modifier) { content() }
        return
    }
    val open by viewModel.open.collectAsStateWithLifecycle()
    // Also when one opens: the looks may have changed while the user was asked about it.
    LaunchedEffect(opener, open?.widget?.id) { opener.themeChanged() }
    BoxWithConstraints(modifier) {
        val wide = maxWidth >= WIDE
        val fullWidth = maxWidth
        val totalPx = with(LocalDensity.current) { fullWidth.toPx() }
        CompositionLocalProvider(LocalWide provides wide) {
            val current = open
            // The side pane's width, as a share of the chat's: remembered per widget, at first
            // 400 dp at most and under half.
            val firstShare = (400.dp / maxWidth).coerceAtMost(0.45f).coerceIn(WidgetPrefs.MIN_PANE_WIDTH, WidgetPrefs.MAX_PANE_WIDTH)
            var share by remember(current?.widget?.id) {
                mutableFloatStateOf(current?.let { viewModel.prefs.paneWidth(viewModel.chat, it.widget.id) } ?: firstShare)
            }
            Row(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxHeight()) { content() }
                if (wide && current != null && current.mode == WidgetMode.Sheet) {
                    PaneDragHandle(
                        onDrag = { delta ->
                            if (totalPx > 0f) {
                                // Dragged left, the pane widens.
                                share = (share - delta / totalPx).coerceIn(WidgetPrefs.MIN_PANE_WIDTH, WidgetPrefs.MAX_PANE_WIDTH)
                            }
                        },
                        onDragStopped = { viewModel.prefs.setPaneWidth(viewModel.chat, current.widget.id, share) },
                    )
                    Column(
                        Modifier
                            .width(fullWidth * share)
                            .fillMaxHeight()
                            .background(MaterialTheme.colorScheme.surfaceContainerLow),
                    ) {
                        WidgetHeader(current, viewModel)
                        PageArea(current, viewModel, Modifier.fillMaxWidth().weight(1f))
                    }
                }
            }
            if (!wide && current != null && current.mode == WidgetMode.Sheet) WidgetSheet(current, viewModel)
            if (current != null && current.mode == WidgetMode.Full) WidgetFull(current, viewModel)
            val dialog by viewModel.dialog.collectAsStateWithLifecycle()
            dialog?.let { WidgetDialog(it, viewModel) }
        }
    }
    WidgetPrompts(viewModel)
}

/**
 * The open widget's dialog, over the chat (dimmed): its title and site, its page, and the
 * buttons it asked for (the first at the end, as in Element). Closing it tells the widget the
 * user left it.
 */
@Composable
private fun WidgetDialog(dialog: OpenDialog, viewModel: WidgetsViewModel) {
    val colors = MaterialTheme.colorScheme
    AppBackHandler(onBack = viewModel::dismissDialog)
    // The desktop's pages under it step aside (they'd draw over it); its own stays.
    CoversWidgetsBelow()
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.32f))
                .pointerInput(Unit) { detectTapGestures { viewModel.dismissDialog() } },
        )
        BoxWithConstraints(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.ime)).padding(16.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier
                    .width(minOf(maxWidth, 720.dp))
                    .height(minOf(maxHeight, 760.dp))
                    .clip(RoundedCornerShape(28.dp))
                    .background(colors.surfaceContainerHigh)
                    // Taps on it stay on it (not the dimmed chat behind).
                    .pointerInput(Unit) { detectTapGestures { } },
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 24.dp, end = 4.dp, top = 4.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            dialog.title ?: widgetName(dialog.widget),
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        // Its site, always (how a page passing for something else is spotted).
                        widgetDomain(dialog.widget.url)?.let { domain ->
                            Text(domain, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    IconButton(onClick = viewModel::dismissDialog) {
                        Icon(Icons.Default.Close, stringResource(Res.string.widget_close))
                    }
                }
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    val page = dialog.page
                    val error = dialog.error
                    when {
                        error != null -> Text(
                            stringResource(Res.string.widget_failed, error),
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(24.dp),
                        )
                        page == null -> {
                            val opening = stringResource(Res.string.widget_opening)
                            CircularProgressIndicator(Modifier.semantics { contentDescription = opening })
                        }
                        else -> page.Show(Modifier.fillMaxSize())
                    }
                }
                if (dialog.buttons.isNotEmpty()) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    ) {
                        dialog.buttons.asReversed().forEach { button ->
                            DialogButtonView(button) { viewModel.pressDialogButton(button.id) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DialogButtonView(button: DialogButton, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val label: @Composable () -> Unit = { Text(button.label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
    when (button.kind) {
        DialogButtonKind.Primary -> Button(onClick = onClick, enabled = button.enabled) { label() }
        DialogButtonKind.Danger -> Button(
            onClick = onClick,
            enabled = button.enabled,
            colors = ButtonDefaults.buttonColors(containerColor = colors.error, contentColor = colors.onError),
        ) { label() }
        DialogButtonKind.Warning -> OutlinedButton(
            onClick = onClick,
            enabled = button.enabled,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.error),
        ) { label() }
        DialogButtonKind.Link -> TextButton(onClick = onClick, enabled = button.enabled) { label() }
        DialogButtonKind.Secondary -> OutlinedButton(onClick = onClick, enabled = button.enabled) { label() }
    }
}

/** Between the chat and the side pane: dragged sideways, it resizes the pane. */
@Composable
private fun PaneDragHandle(onDrag: (Float) -> Unit, onDragStopped: () -> Unit) {
    val platform = LocalApp.current.platform
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val dragged by interactionSource.collectIsDraggedAsState()
    val resize = stringResource(Res.string.widget_resize)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .width(8.dp)
            .fillMaxHeight()
            .pointerHoverIcon(platform.horizontalResizeCursor)
            .hoverable(interactionSource)
            .semantics { contentDescription = resize }
            .draggable(
                orientation = Orientation.Horizontal,
                state = rememberDraggableState(onDrag),
                interactionSource = interactionSource,
                onDragStopped = { onDragStopped() },
            ),
    ) {
        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (hovered || dragged) 0.75f else 0.3f))
    }
}

/**
 * Above the messages: the open widget when it's moved up there, else the chip listing the
 * room's widgets (until it's closed). [onBack] leaves the chat: on the widget's own bar while
 * that is in the chat's top bar's place.
 */
@Composable
fun WidgetsBar(viewModel: WidgetsViewModel, opener: WidgetOpener, onBack: (() -> Unit)?, onPick: () -> Unit) {
    val widgets by viewModel.widgets.collectAsStateWithLifecycle()
    val chip by viewModel.chipShown.collectAsStateWithLifecycle()
    val open by viewModel.open.collectAsStateWithLifecycle()
    val current = open
    when {
        current != null && current.mode == WidgetMode.Pinned -> PinnedWidget(current, viewModel, onBack)
        chip && widgets.isNotEmpty() -> WidgetsChip(
            widgets,
            onOpen = { if (widgets.size == 1) opener.open(widgets.first()) else onPick() },
            onClose = viewModel::closeChip,
        )
    }
}

@Composable
private fun WidgetsChip(widgets: List<RoomWidget>, onOpen: () -> Unit, onClose: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val label = if (widgets.size == 1) {
        widgetName(widgets.first())
    } else {
        stringResource(Res.string.widget_count, widgets.size) + " · " + widgets.map { widgetName(it) }.joinToString(", ")
    }
    Surface(color = colors.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.height(40.dp).clickable(onClick = onOpen).padding(start = 16.dp),
        ) {
            Icon(painterResource(Res.drawable.ic_extension), contentDescription = null, tint = colors.primary, modifier = Modifier.size(18.dp))
            Text(
                label,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
            )
            IconButton(onClick = onClose) {
                Icon(Icons.Default.Close, stringResource(Res.string.widget_hide_chip), modifier = Modifier.size(18.dp))
            }
        }
    }
}

/** The widget's name and site (always shown: it's how a page passing for something else is spotted), and its controls. */
@Composable
private fun WidgetHeader(open: OpenWidget, viewModel: WidgetsViewModel, modifier: Modifier = Modifier, onLeaveChat: (() -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    val wide = LocalWide.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier.fillMaxWidth().height(if (open.mode == WidgetMode.Full) 48.dp else HEADER).padding(start = 4.dp),
    ) {
        if (open.mode == WidgetMode.Full) {
            IconButton(onClick = viewModel::leaveFull) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.widget_leave_full_screen))
            }
        } else if (onLeaveChat != null) {
            IconButton(onClick = onLeaveChat) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.action_back))
            }
        } else {
            Icon(
                painterResource(Res.drawable.ic_extension),
                contentDescription = null,
                tint = colors.primary,
                modifier = Modifier.padding(start = 12.dp).size(18.dp),
            )
        }
        Row(Modifier.weight(1f).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            val name = widgetName(open.widget)
            Text(
                name,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            // The site, unless the name is it already (an unnamed one): narrow, both fit.
            widgetDomain(open.widget.url)?.takeIf { it != name }?.let { domain ->
                Text(
                    " · $domain",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 220.dp),
                )
            }
        }
        when (open.mode) {
            WidgetMode.Sheet -> IconButton(onClick = { viewModel.setMode(WidgetMode.Pinned) }) {
                Icon(painterResource(Res.drawable.ic_align_top), stringResource(Res.string.widget_move_up))
            }
            WidgetMode.Pinned -> IconButton(onClick = { viewModel.setMode(WidgetMode.Sheet) }) {
                Icon(
                    painterResource(Res.drawable.ic_align_bottom),
                    stringResource(if (wide) Res.string.widget_move_side else Res.string.widget_move_down),
                )
            }
            WidgetMode.Full -> Unit
        }
        if (open.mode != WidgetMode.Full) {
            IconButton(onClick = { viewModel.setMode(WidgetMode.Full) }) {
                Icon(painterResource(Res.drawable.ic_fullscreen), stringResource(Res.string.widget_full_screen))
            }
        }
        WidgetMenu(open, viewModel)
        IconButton(onClick = viewModel::close) {
            Icon(Icons.Default.Close, stringResource(Res.string.widget_close))
        }
    }
}

@Composable
private fun WidgetMenu(open: OpenWidget, viewModel: WidgetsViewModel) {
    val platform = LocalApp.current.platform
    var shown by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { shown = true }) {
            Icon(Icons.Default.MoreVert, stringResource(Res.string.widget_more))
        }
        if (widgetPagesCoverPopups) {
            // The desktop: a row over the widget's own bar, not a list down over the page,
            // which (the system's web view) would draw over it or have to hide.
            if (shown) {
                Popup(popupPositionProvider = OverAnchorEnd, onDismissRequest = { shown = false }, properties = PopupProperties(focusable = true)) {
                    Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, shadowElevation = 3.dp) {
                        Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (open.mode == WidgetMode.Pinned) {
                                TextButton(onClick = { shown = false; viewModel.setCoversTopBar(!open.coversTopBar) }) {
                                    Text(stringResource(if (open.coversTopBar) Res.string.widget_show_top_bar else Res.string.widget_cover_top_bar))
                                }
                            }
                            TextButton(onClick = { shown = false; viewModel.reload() }) { Text(stringResource(Res.string.widget_reload)) }
                            open.url?.let { url ->
                                TextButton(onClick = { shown = false; platform.openInBrowser(url) }) { Text(stringResource(Res.string.widget_open_browser)) }
                            }
                            TextButton(onClick = { shown = false; viewModel.resetPermissions() }) { Text(stringResource(Res.string.widget_reset_permissions)) }
                        }
                    }
                }
            }
            return@Box
        }
        DropdownMenu(expanded = shown, onDismissRequest = { shown = false }) {
            if (open.mode == WidgetMode.Pinned) {
                DropdownMenuItem(
                    text = { Text(stringResource(if (open.coversTopBar) Res.string.widget_show_top_bar else Res.string.widget_cover_top_bar)) },
                    onClick = {
                        shown = false
                        viewModel.setCoversTopBar(!open.coversTopBar)
                    },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(Res.string.widget_reload)) },
                onClick = {
                    shown = false
                    viewModel.reload()
                },
            )
            open.url?.let { url ->
                DropdownMenuItem(
                    text = { Text(stringResource(Res.string.widget_open_browser)) },
                    onClick = {
                        shown = false
                        platform.openInBrowser(url)
                    },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(Res.string.widget_reset_permissions)) },
                onClick = {
                    shown = false
                    viewModel.resetPermissions()
                },
            )
        }
    }
}

/** Over its anchor's bar, its end at the anchor's end, centred on it. */
private object OverAnchorEnd : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val x = if (layoutDirection == LayoutDirection.Rtl) anchorBounds.left else anchorBounds.right - popupContentSize.width
        val y = anchorBounds.top + (anchorBounds.height - popupContentSize.height) / 2
        return IntOffset(x.coerceIn(0, maxOf(0, windowSize.width - popupContentSize.width)), y.coerceAtLeast(0))
    }
}

/** Whether the on-screen keyboard is up (never on the desktop). */
@Composable
private fun imeVisible(): Boolean = WindowInsets.ime.getBottom(LocalDensity.current) > 0

/** The page, or its progress or failure. */
@Composable
private fun PageArea(open: OpenWidget, viewModel: WidgetsViewModel, modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        val page = open.page
        val error = open.error
        val url = open.url
        when {
            error != null -> Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                Text(stringResource(Res.string.widget_failed, error), style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = viewModel::reload) { Text(stringResource(Res.string.widget_retry)) }
            }
            open.refused && url != null -> Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                val platform = LocalApp.current.platform
                Text(
                    stringResource(Res.string.widget_refused_title, widgetDomain(url) ?: url),
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(Res.string.widget_refused_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(16.dp))
                FilledTonalButton(onClick = { platform.openInBrowser(url) }) { Text(stringResource(Res.string.widget_open_browser)) }
                TextButton(onClick = viewModel::showAnyway) { Text(stringResource(Res.string.widget_refused_anyway)) }
            }
            page == null -> {
                val opening = stringResource(Res.string.widget_opening)
                CircularProgressIndicator(Modifier.semantics { contentDescription = opening })
            }
            else -> page.Show(Modifier.fillMaxSize())
        }
    }
}

/** A widget's bar, and the grip under a pinned one. */
private val HEADER = 44.dp
private val GRIP = 14.dp

/** What a pinned widget leaves for the message box, and for the messages, with the keyboard up. */
private val COMPOSER_ROOM = 64.dp
private val MESSAGES_ROOM = 88.dp

/** A pinned page with less room than this shows only its bar. */
private val MIN_PAGE = 72.dp

/** A pinned page is never laid out lower than this: with less room, its lower part is cut off. */
private val MIN_PAGE_LAYOUT = 140.dp

/** The top bar's height, which goes to a page in its place. */
private val TOP_BAR = 64.dp

/** The keyboard has stopped moving once its height hasn't changed for this long. */
private const val KEYBOARD_SETTLE_MS = 120L

/**
 * Above the messages, its height adjustable with the grip under it. While the keyboard is up it
 * gets lower, so the messages and composer keep room. Its page stays in place through all of it:
 * taken out and put back, a page may think it was left and start over.
 */
@Composable
private fun PinnedWidget(open: OpenWidget, viewModel: WidgetsViewModel, onBack: (() -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val total = maxHeight
        val density = LocalDensity.current
        val totalPx = with(density) { total.toPx() }
        val ime = WindowInsets.ime
        var share by remember(open.widget.id) { mutableFloatStateOf(viewModel.prefs.pinnedHeight(viewModel.chat, open.widget.id)) }
        var pageFocused by remember { mutableStateOf(false) }
        // The room for the page while [keyboard] pixels of the screen are under the keyboard.
        val room = { keyboard: Int ->
            with(density) {
                val extra = if (open.coversTopBar) TOP_BAR.toPx() else 0f
                val wanted = (totalPx - extra) * share + extra
                if (keyboard == 0) {
                    wanted.roundToInt()
                } else {
                    // Typing in the page itself, the messages can wait.
                    val rest = HEADER.toPx() + GRIP.toPx() + COMPOSER_ROOM.toPx() + if (pageFocused) 0f else MESSAGES_ROOM.toPx()
                    val left = totalPx - keyboard - rest
                    if (left < MIN_PAGE.toPx()) 0 else minOf(wanted, left).roundToInt()
                }
            }
        }
        // The page is laid out for where the keyboard comes to rest, not again on every frame of
        // its way there; until then it's cut off, or has room to spare below.
        var rested by remember { mutableIntStateOf(ime.getBottom(density)) }
        LaunchedEffect(ime, density) {
            snapshotFlow { ime.getBottom(density) }.collectLatest { now ->
                if (now == rested) return@collectLatest
                delay(KEYBOARD_SETTLE_MS)
                rested = now
            }
        }
        Column(Modifier.fillMaxWidth().background(colors.surfaceContainerLow)) {
            WidgetHeader(open, viewModel, onLeaveChat = onBack?.takeIf { open.coversTopBar })
            PageArea(
                open,
                viewModel,
                Modifier
                    .fillMaxWidth()
                    .clipToBounds()
                    .layout { measurable, constraints ->
                        val page = maxOf(room(rested), MIN_PAGE_LAYOUT.roundToPx())
                        val placeable = measurable.measure(constraints.copy(minHeight = page, maxHeight = page))
                        layout(placeable.width, room(ime.getBottom(this))) { placeable.place(0, 0) }
                    }
                    .onFocusChanged { pageFocused = it.hasFocus },
            )
            val resize = stringResource(Res.string.widget_resize)
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(GRIP)
                    .pointerHoverIcon(LocalApp.current.platform.verticalResizeCursor)
                    .semantics { contentDescription = resize }
                    .draggable(
                        orientation = Orientation.Vertical,
                        state = rememberDraggableState { delta ->
                            if (totalPx > 0f) {
                                share = (share + delta / totalPx)
                                    .coerceIn(WidgetPrefs.MIN_PINNED_HEIGHT, WidgetPrefs.MAX_PINNED_HEIGHT)
                            }
                        },
                        onDragStopped = { viewModel.prefs.setPinnedHeight(viewModel.chat, open.widget.id, share) },
                    ),
            ) {
                Box(Modifier.size(width = 32.dp, height = 4.dp).clip(CircleShape).background(colors.onSurfaceVariant.copy(alpha = 0.4f)))
            }
            HorizontalDivider()
        }
    }
}

/**
 * Over the bottom of the chat, which is dimmed (a tap there closes it). Dragged only by nothing:
 * the page scrolls freely. While typing in the page it takes the whole height.
 */
@Composable
private fun WidgetSheet(open: OpenWidget, viewModel: WidgetsViewModel) {
    val colors = MaterialTheme.colorScheme
    AppBackHandler(onBack = viewModel::close)
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.32f))
                .pointerInput(Unit) { detectTapGestures { viewModel.close() } },
        )
        var pageFocused by remember { mutableStateOf(false) }
        val tall = imeVisible() && pageFocused
        val shown = remember { MutableTransitionState(false).apply { targetState = true } }
        BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars)) {
            val height = if (tall) maxHeight else maxHeight * 0.62f
            AnimatedVisibility(
                visibleState = shown,
                enter = slideInVertically { it } + fadeIn(),
                modifier = Modifier.align(Alignment.BottomCenter),
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .height(height)
                        .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
                        .background(colors.surfaceContainerLow)
                        // Taps on the sheet stay on it (not the dimmed chat behind).
                        .pointerInput(Unit) { detectTapGestures { } }
                        .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)),
                ) {
                    Box(Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.Center) {
                        Box(Modifier.size(width = 32.dp, height = 4.dp).clip(CircleShape).background(colors.onSurfaceVariant.copy(alpha = 0.4f)))
                    }
                    WidgetHeader(open, viewModel)
                    PageArea(open, viewModel, Modifier.fillMaxWidth().weight(1f).onFocusChanged { pageFocused = it.hasFocus })
                }
            }
        }
    }
}

/** The whole chat screen, under a short bar: Back returns it to where it was. */
@Composable
private fun WidgetFull(open: OpenWidget, viewModel: WidgetsViewModel) {
    AppBackHandler(onBack = viewModel::leaveFull)
    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .pointerInput(Unit) { detectTapGestures { } }
            .windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.ime)),
    ) {
        WidgetHeader(open, viewModel)
        HorizontalDivider()
        PageArea(open, viewModel, Modifier.fillMaxWidth().weight(1f))
    }
}

/** The room's widgets to pick from (the chip with several, the attach sheet). */
@Composable
fun WidgetPicker(viewModel: WidgetsViewModel, opener: WidgetOpener, onDismiss: () -> Unit) {
    val widgets by viewModel.widgets.collectAsStateWithLifecycle()
    val chip by viewModel.chipShown.collectAsStateWithLifecycle()
    val canManage by viewModel.canManage.collectAsStateWithLifecycle()
    var adding by remember { mutableStateOf(false) }
    if (adding) {
        AddWidgetSheet(onDismiss = onDismiss) { url, name, done -> viewModel.add(url, name, done) }
        return
    }
    AppPopup(onDismissRequest = onDismiss, scrollable = true) {
        Column(Modifier.padding(bottom = 24.dp)) {
            Text(
                stringResource(Res.string.widget_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            widgets.forEach { widget ->
                WidgetRow(widget) {
                    onDismiss()
                    opener.open(widget)
                }
            }
            if (!chip && widgets.isNotEmpty()) {
                ListItem(
                    leadingContent = { Icon(painterResource(Res.drawable.ic_align_top), contentDescription = null) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable {
                        onDismiss()
                        viewModel.showChip()
                    }.padding(horizontal = 8.dp),
                ) { Text(stringResource(Res.string.widget_show_chip)) }
            }
            if (canManage) {
                ListItem(
                    leadingContent = { Icon(Icons.Default.Add, contentDescription = null) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable { adding = true }.padding(horizontal = 8.dp),
                ) { Text(stringResource(Res.string.widget_add)) }
            }
        }
    }
}

@Composable
private fun WidgetRow(widget: RoomWidget, onRemove: (() -> Unit)? = null, onClick: () -> Unit) {
    ListItem(
        trailingContent = onRemove?.let { remove ->
            {
                IconButton(onClick = remove) {
                    Icon(Icons.Default.Delete, stringResource(Res.string.widget_remove))
                }
            }
        },
        leadingContent = { Icon(painterResource(Res.drawable.ic_extension), contentDescription = null) },
        supportingContent = {
            Text(
                if (widget.kind == WidgetKind.JITSI) stringResource(Res.string.widget_opens_jitsi) else widgetDomain(widget.url).orEmpty(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(onClick = onClick).padding(horizontal = 8.dp),
    ) { Text(widgetName(widget), maxLines = 1, overflow = TextOverflow.Ellipsis) }
}

/**
 * Chat info's Widgets card: the room's widgets, each opening in the chat; adding and
 * removing them for those whose power level allows it.
 */
@Composable
fun WidgetsInfoSection(chat: ChatRef, onRequest: (WidgetRequest) -> Unit, card: @Composable (title: String, content: @Composable () -> Unit) -> Unit) {
    if (chat.network != NetworkKind.MATRIX) return
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var widgets by remember(chat) { mutableStateOf<List<RoomWidget>>(emptyList()) }
    var canManage by remember(chat) { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<RoomWidget?>(null) }
    androidx.compose.runtime.LaunchedEffect(chat) {
        canManage = try {
            app.core.get().matrixCanManageWidgets(chat)
        } catch (_: CoreException) {
            false
        }
    }
    androidx.compose.runtime.LaunchedEffect(chat) {
        try {
            app.core.get().widgetsFlow(chat).collect { all -> widgets = all.filter { it.kind != WidgetKind.CALL } }
        } catch (_: CoreException) {
        }
    }
    if (adding) {
        AddWidgetSheet(onDismiss = { adding = false }) { url, name, done ->
            scope.launch {
                try {
                    app.core.get().matrixAddWidget(chat, url, name)
                    done(null)
                } catch (e: CoreException) {
                    done(e.userMessage())
                }
            }
        }
    }
    removing?.let { widget ->
        val failed = stringResource(Res.string.widget_remove_failed, "%s")
        SheetDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(Res.string.widget_remove)) },
            text = { Text(stringResource(Res.string.widget_remove_confirm, widgetName(widget))) },
            confirmButton = {
                Button(onClick = {
                    removing = null
                    scope.launch {
                        try {
                            app.core.get().matrixRemoveWidget(chat, widget.id)
                        } catch (e: CoreException) {
                            app.platform.toast(failed.replace("%s", e.userMessage()), long = true)
                        }
                    }
                }) { Text(stringResource(Res.string.widget_remove)) }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text(stringResource(Res.string.action_cancel)) } },
        )
    }
    if (widgets.isEmpty() && !canManage) return
    val prefs = remember { WidgetPrefs(app.preferences("extensions")) }
    card(stringResource(Res.string.widget_title)) {
        widgets.forEach { widget ->
            WidgetRow(widget, onRemove = if (canManage) ({ removing = widget }) else null) {
                onRequest(WidgetRequest(chat, widget.id))
            }
        }
        if (widgets.isNotEmpty() && !prefs.chipShown(chat, widgets)) {
            ListItem(
                leadingContent = { Icon(painterResource(Res.drawable.ic_align_top), contentDescription = null) },
                supportingContent = { Text(stringResource(Res.string.widget_section_summary)) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable { onRequest(WidgetRequest(chat, null)) }.padding(horizontal = 8.dp),
            ) { Text(stringResource(Res.string.widget_show_chip)) }
        }
        if (canManage) {
            ListItem(
                leadingContent = { Icon(Icons.Default.Add, contentDescription = null) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable { adding = true }.padding(horizontal = 8.dp),
            ) { Text(stringResource(Res.string.widget_add)) }
        }
    }
}

/** The questions a widget asks: open it at all, its capabilities, who the user is. */
@Composable
private fun WidgetPrompts(viewModel: WidgetsViewModel) {
    val prompt by viewModel.prompt.collectAsStateWithLifecycle()
    // The desktop's pages step aside while asked (they'd draw over the question where they meet).
    if (prompt != null) CoversWidgets()
    when (val asking = prompt) {
        is WidgetPrompt.Consent -> {
            val name = widgetName(asking.widget)
            val domain = widgetDomain(asking.widget.url).orEmpty()
            SheetDialog(
                onDismissRequest = { viewModel.answerConsent(false) },
                icon = { Icon(painterResource(Res.drawable.ic_extension), contentDescription = null) },
                title = { Text(stringResource(Res.string.widget_consent_title, name)) },
                text = {
                    val by = asking.widget.senderId
                    Text(
                        if (by != null) {
                            stringResource(Res.string.widget_consent_body, domain, by)
                        } else {
                            stringResource(Res.string.widget_consent_body_unknown, domain)
                        },
                    )
                },
                confirmButton = { Button(onClick = { viewModel.answerConsent(true) }) { Text(stringResource(Res.string.widget_open)) } },
                dismissButton = { TextButton(onClick = { viewModel.answerConsent(false) }) { Text(stringResource(Res.string.action_cancel)) } },
            )
        }
        is WidgetPrompt.Capabilities -> CapabilitiesSheet(asking, viewModel)
        is WidgetPrompt.Identity -> {
            val name = widgetName(asking.widget)
            val domain = widgetDomain(asking.widget.url).orEmpty()
            SheetDialog(
                onDismissRequest = { viewModel.answerIdentity(false, remember = false) },
                title = { Text(stringResource(Res.string.widget_identity_title, domain)) },
                text = { Text(stringResource(Res.string.widget_identity_body, name, domain)) },
                confirmButton = { Button(onClick = { viewModel.answerIdentity(true) }) { Text(stringResource(Res.string.widget_identity_allow)) } },
                dismissButton = { TextButton(onClick = { viewModel.answerIdentity(false) }) { Text(stringResource(Res.string.widget_identity_deny)) } },
            )
        }
        is WidgetPrompt.Integration -> {
            val platform = LocalApp.current.platform
            SheetDialog(
                onDismissRequest = { viewModel.answerIntegration(false) },
                icon = { Icon(painterResource(Res.drawable.ic_extension), contentDescription = null) },
                title = { Text(stringResource(Res.string.widget_integration_title)) },
                text = {
                    Column {
                        Text(stringResource(Res.string.widget_integration_body, widgetName(asking.widget), asking.manager))
                        // Its policies, which signing in accepts: each opens in the browser.
                        asking.policies.forEach { policy ->
                            TextButton(onClick = { platform.openInBrowser(policy.url) }) { Text(policy.name) }
                        }
                    }
                },
                confirmButton = { Button(onClick = { viewModel.answerIntegration(true) }) { Text(stringResource(Res.string.widget_integration_sign_in)) } },
                dismissButton = { TextButton(onClick = { viewModel.answerIntegration(false) }) { Text(stringResource(Res.string.widget_integration_not_now)) } },
            )
        }
        null -> Unit
    }
}

@Composable
private fun CapabilitiesSheet(asking: WidgetPrompt.Capabilities, viewModel: WidgetsViewModel) {
    val colors = MaterialTheme.colorScheme
    val checked = remember(asking) { mutableStateMapOf<String, Boolean>().apply { asking.requested.forEach { put(it.capability, true) } } }
    AppPopup(onDismissRequest = { viewModel.answerCapabilities(emptyList(), remember = false) }, scrollable = true) {
        Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 16.dp)) {
            Text(
                stringResource(if (asking.more) Res.string.widget_caps_more_title else Res.string.widget_caps_title, widgetName(asking.widget)),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(vertical = 8.dp),
            )
            asking.requested.forEach { info ->
                val on = checked[info.capability] == true
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clickable { checked[info.capability] = !on },
                ) {
                    Checkbox(checked = on, onCheckedChange = { checked[info.capability] = it })
                    Text(capabilityText(info), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                }
            }
            if (asking.requested.any { it.readsMessages() && checked[it.capability] == true }) {
                Text(
                    stringResource(Res.string.widget_caps_reads_messages),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.error,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            Text(
                stringResource(Res.string.widget_caps_note, widgetDomain(asking.widget.url).orEmpty()),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
            ) {
                TextButton(onClick = { viewModel.answerCapabilities(emptyList()) }) { Text(stringResource(Res.string.widget_caps_deny)) }
                Button(onClick = { viewModel.answerCapabilities(checked.filterValues { it }.keys.toList()) }) {
                    Text(stringResource(Res.string.widget_caps_allow))
                }
            }
        }
    }
}

/** A capability in plain words: "Read messages", "Change the room's name". */
@Composable
private fun capabilityText(info: CapabilityInfo): String {
    val subject = info.eventType?.let { subjectText(it, info.detail) }.orEmpty()
    return when (info.action) {
        CapabilityAction.ReadEvents -> stringResource(Res.string.widget_cap_read, subject)
        CapabilityAction.SendEvents -> stringResource(Res.string.widget_cap_send, subject)
        CapabilityAction.ReadState -> stringResource(Res.string.widget_cap_read_state, subject)
        CapabilityAction.SendState -> stringResource(Res.string.widget_cap_send_state, subject)
        CapabilityAction.ReadToDevice -> stringResource(Res.string.widget_cap_read_to_device, subject)
        CapabilityAction.SendToDevice -> stringResource(Res.string.widget_cap_send_to_device, subject)
        CapabilityAction.Schedule -> stringResource(Res.string.widget_cap_schedule)
        CapabilityAction.Download -> stringResource(Res.string.widget_cap_download)
        CapabilityAction.Calls -> stringResource(Res.string.widget_cap_calls)
        CapabilityAction.Other -> info.capability
    }
}

@Composable
private fun subjectText(type: String, detail: String?): String = when (type) {
    "m.room.message" -> when (detail) {
        "m.text" -> stringResource(Res.string.widget_subject_text)
        "m.image" -> stringResource(Res.string.widget_subject_pictures)
        "m.video" -> stringResource(Res.string.widget_subject_videos)
        "m.file" -> stringResource(Res.string.widget_subject_files)
        "m.audio" -> stringResource(Res.string.widget_subject_audio)
        "m.notice" -> stringResource(Res.string.widget_subject_notices)
        else -> stringResource(Res.string.widget_subject_messages)
    }
    "m.reaction" -> stringResource(Res.string.widget_subject_reactions)
    "m.sticker" -> stringResource(Res.string.widget_subject_stickers)
    "m.room.redaction" -> stringResource(Res.string.widget_subject_deletions)
    "m.room.encrypted" -> stringResource(Res.string.widget_subject_encrypted)
    "m.room.member" -> stringResource(Res.string.widget_subject_members)
    "m.room.name" -> stringResource(Res.string.widget_subject_name)
    "m.room.topic" -> stringResource(Res.string.widget_subject_topic)
    "m.room.avatar" -> stringResource(Res.string.widget_subject_picture)
    "m.room.power_levels" -> stringResource(Res.string.widget_subject_permissions)
    "im.vector.modular.widgets", "m.widget" -> stringResource(Res.string.widget_subject_widgets)
    else -> if (detail != null) "$type ($detail)" else type
}
