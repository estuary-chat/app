package chat.estuary.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import chat.estuary.ui.common.ValueSlider
import chat.estuary.app.LocalApp
import chat.estuary.platform.FullScreenDialog
import chat.estuary.resources.Res
import chat.estuary.resources.ic_pause
import chat.estuary.resources.ic_volume_off
import chat.estuary.resources.ic_volume_up
import chat.estuary.resources.media_cannot_play
import chat.estuary.resources.media_mute
import chat.estuary.resources.media_open_elsewhere
import chat.estuary.resources.media_pause
import chat.estuary.resources.media_play
import chat.estuary.resources.media_unmute
import chat.estuary.ui.media.MediaViews
import chat.estuary.ui.media.PlainMediaViews
import chat.estuary.ui.media.ZoomableImage
import chat.estuary.ui.media.stickerAnimationJson
import io.github.alexzhirkevich.compottie.Compottie
import io.github.alexzhirkevich.compottie.LottieCompositionSpec
import io.github.alexzhirkevich.compottie.rememberLottieComposition
import io.github.alexzhirkevich.compottie.rememberLottiePainter
import io.github.kdroidfilter.composemediaplayer.DefaultVideoPlayerState
import io.github.kdroidfilter.composemediaplayer.InitialPlayerState
import io.github.kdroidfilter.composemediaplayer.VideoPlayerState
import io.github.kdroidfilter.composemediaplayer.windows.WindowsVideoPlayerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import io.github.kdroidfilter.composemediaplayer.VideoPlayerSurface
import io.github.kdroidfilter.composemediaplayer.createVideoPlayerState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * Videos and animated stickers on the desktop: the system's own video player through
 * ComposeMediaPlayer (Media Foundation on Windows, GStreamer on Linux), Lottie through compottie.
 * Where the system's player can't load (Windows N without the Media Feature Pack, Linux without
 * GStreamer), videos open in another app instead, like before.
 */
internal object DesktopMediaViews : MediaViews {

    /** A player, or null where the system's can't be loaded; released when it leaves. */
    @Composable
    private fun rememberPlayer(): VideoPlayerState? {
        // Its native part loads on first use and throws an Error, not an Exception, if missing.
        val player = remember { runCatching { createVideoPlayerState() }.getOrNull() }
        DisposableEffect(player) { onDispose { player?.let(::release) } }
        return player
    }

    /** Where players are released (see [release]): off the UI thread, outliving the screen. */
    private val releasing = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Releases [player] once no native open is running. ComposeMediaPlayer 0.11.4's Windows
     * player frees its native instance in `dispose()` without waiting for an open still inside
     * Media Foundation (`OpenMedia`, run on a worker thread under its `mediaOperationMutex`): a
     * video leaving the screen just after it started opening crashed the whole app (an access
     * violation in NativeVideoPlayer.dll; its unmerged PR #256). So `dispose()` runs holding
     * that same mutex: after an open in progress, or before one that hasn't started yet (which
     * it then cancels). One that doesn't finish in time is left unreleased rather than crash.
     */
    private fun release(player: VideoPlayerState) {
        val lock = openLock(player) ?: return player.dispose()
        releasing.launch {
            withTimeoutOrNull(RELEASE_WAIT_MS) { lock.lock() } ?: return@launch
            try {
                player.dispose()
            } finally {
                lock.unlock()
            }
        }
    }

    /** The lock the Windows player holds while it opens a file; null elsewhere. */
    private fun openLock(player: VideoPlayerState): Mutex? = runCatching {
        val windows = (player as? DefaultVideoPlayerState)?.delegate as? WindowsVideoPlayerState
            ?: return null
        WindowsVideoPlayerState::class.java.getDeclaredField("mediaOperationMutex")
            .apply { isAccessible = true }
            .get(windows) as? Mutex
    }.getOrNull()

    /** In a message: muted and looping, or with [sound] once from the start. */
    @Composable
    override fun Video(path: String, sound: Boolean, modifier: Modifier, onEnded: () -> Unit, onProgress: ((Float) -> Unit)?) {
        val player = rememberPlayer()
        if (player == null) {
            PlainMediaViews.Video(path, sound, modifier, onEnded, onProgress)
            return
        }
        val ended by rememberUpdatedState(onEnded)
        val progress by rememberUpdatedState(onProgress)
        LaunchedEffect(player, path, sound) {
            // Only once it stays on screen a moment: scrolling past opens nothing.
            if (!sound) delay(OPEN_DELAY_MS)
            player.loop = !sound
            player.volume = if (sound) 1f else 0f
            player.onPlaybackEnded = { if (sound) ended() }
            player.openUri(path, InitialPlayerState.PLAY)
        }
        LaunchedEffect(player) {
            snapshotFlow { player.sliderPos }.collect { progress?.invoke(it / SLIDER_MAX) }
        }
        VideoPlayerSurface(player, modifier, contentScale = ContentScale.Crop)
    }

    /** The viewer's: play and pause (also a click on the picture), position, sound. */
    @Composable
    override fun Player(path: String, loop: Boolean, onControls: (Boolean) -> Unit, modifier: Modifier) {
        val player = rememberPlayer()
        if (player == null) {
            PlainMediaViews.Player(path, loop, onControls, modifier)
            return
        }
        LaunchedEffect(player, path) {
            player.loop = loop
            player.volume = 1f
            player.openUri(path, InitialPlayerState.PLAY)
        }
        // The controls stay: there's a mouse to reach them.
        LaunchedEffect(Unit) { onControls(true) }
        if (player.error != null) {
            CannotPlay(path, modifier)
            return
        }
        Column(modifier.fillMaxSize()) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                        if (player.isPlaying) player.pause() else player.play()
                    },
            ) {
                VideoPlayerSurface(player, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                if (player.isLoading) CircularProgressIndicator(color = Color.White)
            }
            Controls(player)
        }
    }

    @Composable
    private fun Controls(player: VideoPlayerState) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.55f)).padding(horizontal = 8.dp),
        ) {
            IconButton(onClick = { if (player.isPlaying) player.pause() else player.play() }) {
                if (player.isPlaying) {
                    Icon(painterResource(Res.drawable.ic_pause), stringResource(Res.string.media_pause), tint = Color.White)
                } else {
                    Icon(Icons.Default.PlayArrow, stringResource(Res.string.media_play), tint = Color.White)
                }
            }
            Text(player.positionText, color = Color.White, style = MaterialTheme.typography.labelMedium)
            ValueSlider(
                value = player.sliderPos,
                valueRange = 0f..SLIDER_MAX,
                onValueChange = { player.seekStart(it) },
                onValueChangeFinished = { player.seekFinished() },
                modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
            )
            Text(player.durationText, color = Color.White, style = MaterialTheme.typography.labelMedium)
            val muted = player.volume == 0f
            IconButton(onClick = { player.volume = if (muted) 1f else 0f }) {
                Icon(
                    painterResource(if (muted) Res.drawable.ic_volume_off else Res.drawable.ic_volume_up),
                    stringResource(if (muted) Res.string.media_unmute else Res.string.media_mute),
                    tint = Color.White,
                )
            }
        }
    }

    /** The system can't play it (a format it lacks): another app may. */
    @Composable
    private fun CannotPlay(path: String, modifier: Modifier) {
        val platform = LocalApp.current.platform
        Column(modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center) {
            Text(stringResource(Res.string.media_cannot_play), color = Color.White)
            Spacer(Modifier.height(12.dp))
            FilledTonalButton(onClick = { platform.openFile(path, null) }) { Text(stringResource(Res.string.media_open_elsewhere)) }
        }
    }

    /** An animated sticker (WhatsApp's zipped Lottie, Telegram's TGS), its still picture until it plays. */
    @Composable
    override fun Lottie(path: String, modifier: Modifier, fallback: @Composable () -> Unit) {
        val json by produceState<String?>(null, path) { value = withContext(Dispatchers.IO) { stickerAnimationJson(path) } }
        val animation = json
        if (animation == null) {
            fallback()
            return
        }
        val composition by rememberLottieComposition(path) { LottieCompositionSpec.JsonString(animation) }
        val ready = composition
        if (ready == null) {
            fallback()
            return
        }
        Image(rememberLottiePainter(ready, iterations = Compottie.IterateForever), contentDescription = null, modifier = modifier)
    }

    // PDF pages aren't drawn here yet: the file opens in the system's viewer.
    @Composable
    override fun PdfPage(path: String?, modifier: Modifier) = PlainMediaViews.PdfPage(path, modifier)

    /** Full screen; a video plays once with sound. */
    @Composable
    override fun ViewOnce(path: String, isVideo: Boolean, caption: String, onClose: () -> Unit) {
        if (!isVideo) {
            PlainMediaViews.ViewOnce(path, isVideo, caption, onClose)
            return
        }
        FullScreenDialog(onDismissRequest = onClose, systemBarsShown = true) {
            Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                Video(path, sound = true, modifier = Modifier.fillMaxSize(), onEnded = onClose, onProgress = null)
            }
        }
    }

    /** Animated GIFs and WebPs move ([AnimatedPicture]). */
    @Composable
    override fun Picture(path: String, contentDescription: String?, contentScale: ContentScale, modifier: Modifier) =
        AnimatedPicture(path, contentDescription, contentScale, modifier)

    /** ComposeMediaPlayer's slider runs from 0 to 1000. */
    private const val SLIDER_MAX = 1000f

    /** How long a video in a message is on screen before it opens. */
    private const val OPEN_DELAY_MS = 300L

    /** How long a release waits for an open in progress (see [release]). */
    private const val RELEASE_WAIT_MS = 5_000L
}
