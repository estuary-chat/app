package chat.estuary.ui.media

import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import chat.estuary.app.LocalApp
import chat.estuary.platform.FullScreenDialog
import chat.estuary.platform.viewerInsets
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import chat.estuary.resources.*
import coil3.compose.AsyncImage
import chat.estuary.core.ChatRef
import chat.estuary.core.TimelineEvent
import chat.estuary.ui.common.formatDateDivider
import chat.estuary.ui.common.formatTime
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * A picture (zoomable) or video, full screen on black, with share and save. Opened from a
 * message ([from]) of [chat], it pages through the chat's other photos and videos too, as in
 * WhatsApp: older ones to the left, newer ones to the right. Ones the chat's gallery doesn't list
 * (stickers, messages still being sent) are shown on their own. With [actions] (a chat's timeline
 * behind it) the message on screen can be replied to, reacted to and forwarded from here.
 *
 * A tap on the picture or video hides the bars (and the system's) so it has the whole screen, and
 * brings them back; dragging the picture up or down closes it.
 */
@Composable
fun MediaViewer(
    item: ViewerItem,
    onDismiss: () -> Unit,
    chat: ChatRef? = null,
    from: TimelineEvent? = null,
    actions: ViewerActions? = null,
) {
    val start = remember(item, from) { viewerPageOf(item, from) }
    MediaPagerViewer(start, chat?.takeIf { inGallery(from) }, onDismiss, actions)
}

/**
 * The viewer, starting at [start]. With [chat] it finds [start] among the chat's photos and videos
 * and pages through them from there, loading older ones as they come near; until then (or if it
 * isn't among them) it shows [start] alone.
 */
@Composable
fun MediaPagerViewer(start: ViewerPage, chat: ChatRef?, onDismiss: () -> Unit, actions: ViewerActions? = null) {
    val app = LocalApp.current
    val media = remember(start, chat) { chat?.let { ChatMedia(app, it) } }
    var found by remember(media) { mutableStateOf(false) }
    // Newest first; the pager lays them out from the right.
    val pages by remember(media) { derivedStateOf { if (found && media != null) media.pages else listOf(start) } }
    val pager = rememberPagerState { pages.size }
    LaunchedEffect(media) {
        val index = media?.find(start) ?: return@LaunchedEffect
        found = true
        // Applied with the new pages, so the opened one stays on screen.
        pager.requestScrollToPage(index)
    }
    // Older ones load as the oldest loaded one comes near.
    LaunchedEffect(media, found) {
        if (media == null || !found) return@LaunchedEffect
        snapshotFlow { pager.currentPage }.collect { page ->
            var loads = 0
            while (!media.done && page >= media.pages.size - PRELOAD_PAGES && loads++ < MAX_LOADS_IN_A_ROW) {
                media.loadOlder()
            }
        }
    }
    // The page the pager has settled on: only it plays its video and keeps its zoom.
    var activeKey by remember(media) { mutableStateOf(start.key) }
    LaunchedEffect(pager, media) {
        snapshotFlow { pages.getOrNull(pager.settledPage)?.key }.collect { key -> if (key != null) activeKey = key }
    }
    // Downloaded files of the composed pages, for share and save.
    val files = remember(media) { mutableStateMapOf<String, String>() }
    // The bars (the viewer's and the system's): a tap on the picture or video hides or shows them.
    var chrome by remember { mutableStateOf(true) }
    // How far a picture is dragged away to close (0 to 1): the black and the bars fade with it.
    // Read only when drawing, so dragging doesn't recompose the viewer.
    val dismissing = remember { mutableFloatStateOf(0f) }
    // The bottom bar's height, kept clear under a video for the player's own controls.
    var bottomBarHeight by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current

    // A keyboard: ← and → page, + − and 0 zoom, Esc closes.
    val keyZoom = remember { MutableSharedFlow<Float>(extraBufferCapacity = 4) }
    val keys = remember { FocusRequester() }
    val pageScope = rememberCoroutineScope()
    FullScreenDialog(onDismissRequest = onDismiss, systemBarsShown = chrome) {
        LaunchedEffect(Unit) { val _ = runCatching { keys.requestFocus() } }
        Box(
            Modifier
                .fillMaxSize()
                .drawBehind { drawRect(Color.Black, alpha = 1f - dismissing.floatValue) }
                .focusRequester(keys)
                .focusable()
                .onKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                    when (event.key) {
                        // The newest is page 0, on the right: older ones are to the left.
                        Key.DirectionLeft, Key.DirectionRight -> {
                            val to = pager.currentPage + if (event.key == Key.DirectionLeft) 1 else -1
                            if (to in 0 until pager.pageCount) pageScope.launch { pager.animateScrollToPage(to) }
                            true
                        }
                        Key.Plus, Key.Equals, Key.NumPadAdd -> keyZoom.tryEmit(KEY_ZOOM)
                        Key.Minus, Key.NumPadSubtract -> keyZoom.tryEmit(1f / KEY_ZOOM)
                        Key.Zero, Key.NumPad0 -> keyZoom.tryEmit(0f)
                        Key.Escape -> {
                            onDismiss()
                            true
                        }
                        else -> false
                    }
                },
        ) {
            HorizontalPager(
                state = pager,
                // Page 0 (the newest) on the right: older ones are to the left.
                reverseLayout = true,
                // The neighbouring pages are composed too, so their pictures are ready when swiped to.
                beyondViewportPageCount = 1,
                pageSpacing = 16.dp,
                key = { pages.getOrNull(it)?.key ?: it },
                modifier = Modifier.fillMaxSize(),
            ) { index ->
                pages.getOrNull(index)?.let { page ->
                    val withBar = actions?.eventOf(page.key) != null
                    ViewerPageContent(
                        page,
                        active = page.key == activeKey,
                        keyZoom = keyZoom,
                        files = files,
                        onTap = { chrome = !chrome },
                        // A video's controls and the viewer's bars come and go together.
                        onControls = { shown -> if (page.key == activeKey) chrome = shown },
                        onDismiss = onDismiss,
                        onDismissProgress = { dismissing.floatValue = it },
                        bottomInset = if (withBar) with(density) { bottomBarHeight.toDp() } else 0.dp,
                    )
                }
            }
            val current = pages.getOrNull(pager.currentPage) ?: start
            val fade = Modifier.graphicsLayer { alpha = 1f - dismissing.floatValue }
            AnimatedVisibility(
                visible = chrome,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.TopCenter).then(fade),
            ) {
                ViewerTopBar(current, files[current.key], onDismiss)
            }
            val event = actions?.eventOf(current.key)
            if (actions != null && event != null) {
                AnimatedVisibility(
                    visible = chrome,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier.align(Alignment.BottomCenter).then(fade),
                ) {
                    ViewerBottomBar(
                        event,
                        current.item.accountId,
                        actions,
                        Modifier.onSizeChanged { bottomBarHeight = it.height },
                    )
                }
            }
        }
    }
}

/**
 * The viewer window's system bars: shown along with the viewer's own bars ([shown]), hidden
 * otherwise so the picture has the whole screen (a swipe from the edge shows them for a moment).
 * Light icons on the black. They are the viewer window's own, so the chat's are as they were as
 * soon as it closes.
 */
/**
 * One photo or video of the viewer. Photos load on the neighbouring pages too; a video loads and
 * plays only on the [active] page (the others show its thumbnail). [onTap]: a tap on it (a video's
 * player reports its controls coming and going instead, [onControls]). A picture dragged up or down
 * closes the viewer ([onDismiss], [onDismissProgress]). [bottomInset]: kept clear under a video for
 * its controls (the viewer's bottom bar is there).
 */
@Composable
private fun ViewerPageContent(
    page: ViewerPage,
    active: Boolean,
    files: MutableMap<String, String>,
    onTap: () -> Unit,
    onControls: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onDismissProgress: (Float) -> Unit,
    bottomInset: Dp,
    keyZoom: Flow<Float>? = null,
) {
    val item = page.item
    val media = item.media
    val video = item is ViewerItem.Video
    val handle = rememberMedia(item.accountId, media.source, auto = active || !video)
    val preview = rememberMedia(item.accountId, media.thumbnail)
    val file = handle?.path
    DisposableEffect(page.key, file) {
        if (file != null) files[page.key] = file
        onDispose { files.remove(page.key) }
    }
    val tap by rememberUpdatedState(onTap)
    Box(Modifier.fillMaxSize()) {
        when {
            file != null && !video -> ZoomableImage(
                file,
                active,
                inPager = true,
                onTap = onTap,
                onDismiss = onDismiss,
                onDismissProgress = onDismissProgress,
                keyZoom = keyZoom,
            )
            file != null && active -> VideoPlayer(
                file,
                loop = media.isGif,
                onControls = onControls,
                modifier = Modifier.padding(bottom = bottomInset),
            )
            else -> Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures(onTap = { tap() }) }) {
                preview?.path?.let {
                    AsyncImage(model = it, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                }
                val state = handle?.state
                when {
                    video && !active -> Icon(
                        Icons.Default.PlayArrow,
                        stringResource(Res.string.media_play),
                        tint = Color.White,
                        modifier = Modifier.align(Alignment.Center).size(64.dp),
                    )
                    state is MediaLoad.Failed -> Text(state.message, color = Color.White, modifier = Modifier.align(Alignment.Center))
                    else -> CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color.White)
                }
            }
        }
    }
}

/** Close, who sent the shown photo or video and when, and share and save once it's downloaded. */
@Composable
private fun ViewerTopBar(page: ViewerPage, file: String?, onDismiss: () -> Unit) {
    val platform = LocalApp.current.platform
    val scope = rememberCoroutineScope()
    val media = page.item.media
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.Black.copy(alpha = 0.4f))
            .windowInsetsPadding(viewerInsets().only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
    ) {
        IconButton(onClick = onDismiss) {
            Icon(Icons.Default.Close, stringResource(Res.string.action_close), tint = Color.White)
        }
        Column(Modifier.weight(1f)) {
            val sender = if (page.isOwn) stringResource(Res.string.timeline_you) else page.senderName
            val sent = page.timestampMs?.let { stringResource(Res.string.viewer_sent_at, formatDateDivider(it), formatTime(it)) }
            if (sender == null && sent == null) {
                Text(media.filename.orEmpty(), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (sender != null) {
                Text(
                    sender,
                    color = Color.White,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (sent != null) {
                Text(
                    sent,
                    color = Color.White.copy(alpha = 0.8f),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (file != null) {
            IconButton(onClick = { platform.shareFile(file, media.mimetype) }) {
                Icon(Icons.Default.Share, stringResource(Res.string.media_share), tint = Color.White)
            }
            IconButton(onClick = {
                scope.launch { platform.saveForUser(file, media.mimetype, media.filename) }
            }) {
                Icon(painterResource(Res.drawable.ic_download), stringResource(Res.string.media_save), tint = Color.White)
            }
        }
    }
}


/** Older photos and videos start loading this many pages before the oldest loaded one. */
private const val PRELOAD_PAGES = 5

/** Gallery pages loaded one after another while still near the oldest (some have none to show). */
private const val MAX_LOADS_IN_A_ROW = 3

/** How much + and − zoom a picture. */
private const val KEY_ZOOM = 1.5f
