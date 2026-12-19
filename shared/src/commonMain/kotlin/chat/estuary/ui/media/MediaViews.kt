package chat.estuary.ui.media

import androidx.compose.ui.layout.ContentScale
import chat.estuary.resources.media_play

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.layout.onVisibilityChanged
import chat.estuary.app.LocalApp

/** WhatsApp's animated (Lottie) stickers' MIME type. */
const val LOTTIE_STICKER_TYPE = "application/was"

/**
 * Media views each app draws with its own players and renderers (Android: ExoPlayer, Lottie,
 * PdfRenderer). From [chat.estuary.app.AppServices.mediaViews]; screens use the functions below.
 */
interface MediaViews {
    @Composable
    fun Video(path: String, sound: Boolean, modifier: Modifier, onEnded: () -> Unit, onProgress: ((Float) -> Unit)?)

    /**
     * A downloaded video playing with the standard controls (the viewer's). [onControls]: they
     * were shown or hidden.
     */
    @Composable
    fun Player(path: String, loop: Boolean, onControls: (Boolean) -> Unit, modifier: Modifier)

    @Composable
    fun Lottie(path: String, modifier: Modifier, fallback: @Composable () -> Unit)

    @Composable
    fun PdfPage(path: String?, modifier: Modifier)

    /** A WhatsApp view-once photo or video, full screen, with screenshots blocked where it can. */
    @Composable
    fun ViewOnce(path: String, isVideo: Boolean, caption: String, onClose: () -> Unit)

    /**
     * A picture file (a sticker, a GIF, a photo); animated GIFs and WebPs move. Android: Coil,
     * which animates them itself; the desktop plays them with Skia.
     */
    @Composable
    fun Picture(path: String, contentDescription: String?, contentScale: ContentScale, modifier: Modifier) {
        coil3.compose.AsyncImage(model = path, contentDescription = contentDescription, contentScale = contentScale, modifier = modifier)
    }
}

/** A picture file, animated ones moving ([MediaViews.Picture]). */
@Composable
fun MediaPicture(path: String, contentDescription: String?, contentScale: ContentScale, modifier: Modifier = Modifier) =
    LocalApp.current.mediaViews.Picture(path, contentDescription, contentScale, modifier)

/**
 * A downloaded video playing in place, without controls, filling [modifier] (cropped). Muted
 * and looping, or with [sound] once from the start (then [onEnded]). [onProgress] gets how far it
 * has played, 0 to 1.
 */
@Composable
fun InlinePlayer(
    path: String,
    sound: Boolean,
    modifier: Modifier = Modifier,
    onEnded: () -> Unit = {},
    onProgress: ((Float) -> Unit)? = null,
) = LocalApp.current.mediaViews.Video(path, sound, modifier, onEnded, onProgress)

/** A downloaded video with the standard controls, filling [modifier]. */
@Composable
fun VideoPlayer(path: String, loop: Boolean = false, onControls: (Boolean) -> Unit = {}, modifier: Modifier = Modifier) =
    LocalApp.current.mediaViews.Player(path, loop, onControls, modifier)

/**
 * A Lottie sticker (WhatsApp's animated ones) playing, or [fallback] where it can't. It plays only
 * while (at least a quarter) on screen: each one playing redraws at the screen's full rate, and the
 * timeline composes messages a screen ahead, so unseen ones would play too. Off screen, [fallback]
 * (its still picture). [modifier] sizes it; [fallback] should fill it.
 */
@Composable
fun LottieSticker(path: String, modifier: Modifier = Modifier, fallback: @Composable () -> Unit) {
    var onScreen by remember(path) { mutableStateOf(false) }
    Box(modifier.onVisibilityChanged(minFractionVisible = 0.25f) { onScreen = it }, contentAlignment = Alignment.Center) {
        if (onScreen) LocalApp.current.mediaViews.Lottie(path, Modifier.fillMaxSize(), fallback) else fallback()
    }
}

/** The first page of the downloaded PDF at [path], top part, cropped to [modifier]'s size. */
@Composable
fun PdfPagePreview(path: String?, modifier: Modifier = Modifier) = LocalApp.current.mediaViews.PdfPage(path, modifier)

/** [MediaViews] of an app without players for them yet: still pictures and empty frames. */
object PlainMediaViews : MediaViews {
    @Composable
    override fun Video(path: String, sound: Boolean, modifier: Modifier, onEnded: () -> Unit, onProgress: ((Float) -> Unit)?) {
        Box(modifier)
    }

    /** No player here yet: the video opens in the system's. */
    @Composable
    override fun Player(path: String, loop: Boolean, onControls: (Boolean) -> Unit, modifier: Modifier) {
        val platform = chat.estuary.app.LocalApp.current.platform
        Box(modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center) {
            androidx.compose.material3.FilledTonalButton(onClick = { platform.openFile(path, null) }) {
                androidx.compose.material3.Text(org.jetbrains.compose.resources.stringResource(chat.estuary.resources.Res.string.media_play))
            }
        }
    }

    @Composable
    override fun Lottie(path: String, modifier: Modifier, fallback: @Composable () -> Unit) = fallback()

    @Composable
    override fun PdfPage(path: String?, modifier: Modifier) = Unit

    /** A photo full screen; videos can't play here yet. */
    @Composable
    override fun ViewOnce(path: String, isVideo: Boolean, caption: String, onClose: () -> Unit) {
        chat.estuary.platform.FullScreenDialog(onDismissRequest = onClose, systemBarsShown = true) {
            Box(androidx.compose.ui.Modifier.fillMaxSize()) {
                if (!isVideo) ZoomableImage(path, onTap = null, onDismiss = onClose)
            }
        }
    }
}
