package chat.estuary.ui.media

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import chat.estuary.core.MediaInfo
import coil3.compose.AsyncImage
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.compose.resources.painterResource
import chat.estuary.resources.*


/**
 * A round video note (WhatsApp), like WhatsApp shows it: a circle that plays muted and looping
 * once downloaded; a tap plays it from the start with sound, another tap mutes it again.
 */
@Composable
fun RoundVideo(media: MediaInfo, accountId: String) {
    val auto = rememberAutoDownload(MediaCategory.Video, media)
    val thumbnail = rememberMedia(accountId, media.thumbnail)
    val video = rememberMedia(accountId, media.source, auto = auto)
    var sound by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var onScreen by remember { mutableStateOf(false) }
    val file = video?.path
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(220.dp)
            .onScreen { onScreen = it }
            .clip(CircleShape)
            .background(Color.Black)
            .mediaClickable {
                if (file == null) {
                    video?.start()
                } else {
                    sound = !sound
                }
            },
    ) {
        thumbnail?.path?.let {
            AsyncImage(model = it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
        if (file != null) {
            // Muted, it plays only while on screen; with sound, until it ends or is muted.
            if (onScreen || sound) {
                InlinePlayer(
                    file,
                    sound = sound,
                    modifier = Modifier.fillMaxSize(),
                    onEnded = { sound = false },
                    // The progress ring shows only with sound: no polling for it otherwise.
                    onProgress = if (sound) { { progress = it } } else null,
                )
            }
            if (sound) {
                CircularProgressIndicator(
                    progress = { progress },
                    color = Color.White,
                    trackColor = Color.Transparent,
                    strokeWidth = 3.dp,
                    modifier = Modifier.fillMaxSize().padding(2.dp),
                )
            } else {
                Surface(
                    shape = CircleShape,
                    color = Color.Black.copy(alpha = 0.55f),
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp),
                ) {
                    Icon(
                        painterResource(Res.drawable.ic_volume_off),
                        stringResource(Res.string.media_tap_for_sound),
                        tint = Color.White,
                        modifier = Modifier.padding(6.dp).size(16.dp),
                    )
                }
            }
        } else {
            LoadBadge(video, media)
        }
        if (file == null || !sound) {
            media.durationMs?.let { ms ->
                Text(
                    formatDuration(ms.toLong()),
                    color = Color.White,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 14.dp)
                        .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
    }
}

/**
 * A GIF (on WhatsApp, a video marked to play like one): plays muted and looping in place once
 * downloaded, without controls; a tap opens it full screen.
 */
@Composable
fun GifVideo(media: MediaInfo, accountId: String, received: Boolean, aspect: Float, onOpen: () -> Unit) {
    // GIFs are small, and are pictures to people: the photo setting applies.
    val auto = rememberAutoDownload(MediaCategory.Photo, media)
    val thumbnail = rememberMedia(accountId, media.thumbnail)
    val video = rememberMedia(accountId, media.source, auto = auto)
    SaveToGalleryWhenDownloaded(video, accountId, media, received, "video/mp4")
    var onScreen by remember { mutableStateOf(false) }
    val file = video?.path
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .width(260.dp)
            .aspectRatio(aspect)
            .onScreen { onScreen = it }
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .mediaClickable { if (file != null) onOpen() else video?.start() },
    ) {
        thumbnail?.path?.let {
            AsyncImage(model = it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
        if (file != null) {
            if (onScreen) InlinePlayer(file, sound = false, modifier = Modifier.fillMaxSize())
        } else {
            when (video?.state) {
                MediaLoad.Idle -> Surface(shape = CircleShape, color = Color.Black.copy(alpha = 0.55f)) {
                    Icon(Icons.Default.PlayArrow, stringResource(Res.string.media_play), tint = Color.White, modifier = Modifier.padding(10.dp).size(32.dp))
                }
                else -> LoadBadge(video, media)
            }
        }
        Text(
            stringResource(Res.string.media_gif),
            color = Color.White,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(8.dp)
                .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                .padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

/**
 * Whether this is (at least a quarter) on screen. GIFs and round video notes play only then: each
 * playing one holds a video decoder and its buffers, and the timeline composes messages a screen
 * ahead of where it's scrolled, so they'd otherwise all play unseen at once. Off screen, the
 * still picture under the player shows.
 */
private fun Modifier.onScreen(onChange: (Boolean) -> Unit): Modifier =
    onVisibilityChanged(minFractionVisible = 0.25f, callback = onChange)
