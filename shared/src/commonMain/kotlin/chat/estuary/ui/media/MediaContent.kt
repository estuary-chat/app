package chat.estuary.ui.media

import chat.estuary.platform.toast
import androidx.compose.material3.IconButton
import chat.estuary.app.LocalApp
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import chat.estuary.media.Playback
import chat.estuary.media.Transcript
import chat.estuary.media.TranscriptFailure
import chat.estuary.resources.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import androidx.compose.foundation.clickable

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import chat.estuary.core.MediaInfo
import chat.estuary.core.MediaKind
import chat.estuary.core.MessageBody
import chat.estuary.ui.common.mediaLabel
import chat.estuary.ui.timeline.MessageText
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/** Something to show full screen. */
sealed interface ViewerItem {
    val accountId: String
    val media: MediaInfo

    data class Image(override val accountId: String, override val media: MediaInfo) : ViewerItem
    data class Video(override val accountId: String, override val media: MediaInfo) : ViewerItem
}

/**
 * A media message inside its bubble: the picture, video, voice note or file, then its caption.
 * Files download by themselves as Settings allow; [received] ones (not the user's own) are also
 * saved to the gallery if the user wants that.
 */
@Composable
fun MediaContent(body: MessageBody.Media, accountId: String, onOpen: (ViewerItem) -> Unit, received: Boolean = false) {
    val media = body.media
    // WhatsApp view once: opened only once, in its own viewer (ViewOnce.kt).
    if (media != null && media.viewOnce) {
        ViewOnceMedia(body, media, accountId)
        return
    }
    Column {
        when {
            media == null -> Text(mediaLabel(body.kind), style = MaterialTheme.typography.bodyLarge)
            body.kind == MediaKind.IMAGE -> Picture(media, accountId, sticker = false, received = received) { onOpen(ViewerItem.Image(accountId, media)) }
            body.kind == MediaKind.STICKER -> Picture(media, accountId, sticker = true, received = false) { onOpen(ViewerItem.Image(accountId, media)) }
            body.kind == MediaKind.VIDEO && media.isRound -> RoundVideo(media, accountId)
            body.kind == MediaKind.VIDEO && media.isGif -> GifVideo(media, accountId, received, media.aspect()) { onOpen(ViewerItem.Video(accountId, media)) }
            body.kind == MediaKind.VIDEO -> VideoThumbnail(media, accountId, received) { onOpen(ViewerItem.Video(accountId, media)) }
            body.kind == MediaKind.AUDIO -> AudioPlayer(media, accountId)
            else -> FileRow(media, accountId, body.kind)
        }
        if (body.caption.isNotBlank() && body.kind != MediaKind.STICKER) {
            Spacer(Modifier.height(6.dp))
            MessageText(body.caption, body.captionHtml, MaterialTheme.typography.bodyLarge, readMore = true)
        }
    }
}

private fun MediaInfo.aspect(): Float {
    val w = width?.toFloat() ?: return 4f / 3f
    val h = height?.toFloat()?.takeIf { it > 0f } ?: return 4f / 3f
    return (w / h).coerceIn(0.6f, 1.9f)
}

@Composable
private fun Picture(media: MediaInfo, accountId: String, sticker: Boolean, received: Boolean, onClick: () -> Unit) {
    // Stickers are small: they always download.
    val allowed = rememberAutoDownload(MediaCategory.Photo, media)
    val thumbnail = rememberMedia(accountId, media.thumbnail)
    val full = rememberMedia(accountId, media.source, auto = allowed || sticker)
    SaveToGalleryWhenDownloaded(full, accountId, media, received && !sticker, "image/jpeg")
    val file = full?.path ?: thumbnail?.path
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .width(if (sticker) 160.dp else 260.dp)
            .aspectRatio(media.aspect())
            .clip(RoundedCornerShape(12.dp))
            .background(if (sticker) Color.Transparent else MaterialTheme.colorScheme.surfaceVariant)
            .mediaClickable {
                // An animated sticker plays where it is (the viewer shows pictures).
                if (full?.path == null) full?.start() else if (media.mimetype != LOTTIE_STICKER_TYPE) onClick()
            },
    ) {
        val still: @Composable () -> Unit = {
            thumbnail?.path?.let {
                AsyncImage(model = it, contentDescription = media.filename, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
            }
        }
        val animation = full?.path
        if (sticker && media.mimetype == LOTTIE_STICKER_TYPE) {
            // An animated WhatsApp sticker: its animation, its still picture until then.
            if (animation != null) LottieSticker(animation, Modifier.fillMaxSize(), fallback = still) else still()
        } else if (file != null) {
            MediaPicture(
                file,
                contentDescription = media.filename,
                contentScale = if (sticker) ContentScale.Fit else ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        LoadBadge(full, media)
    }
}

/** Spinner while downloading, a download button for big files, retry after a failure. */
@Composable
fun LoadBadge(handle: MediaHandle?, media: MediaInfo) {
    when (handle?.state) {
        MediaLoad.Loading -> CircularProgressIndicator(Modifier.size(36.dp), color = Color.White, strokeWidth = 3.dp)
        is MediaLoad.Failed -> FilledTonalIconButton(onClick = { handle.start() }) {
            Icon(Icons.Default.Refresh, stringResource(Res.string.media_retry))
        }
        MediaLoad.Idle -> Surface(shape = RoundedCornerShape(16.dp), color = Color.Black.copy(alpha = 0.55f), onClick = { handle.start() }) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                Icon(painterResource(Res.drawable.ic_download), null, tint = Color.White, modifier = Modifier.size(18.dp))
                formatSize(media.size)?.let { Text(" $it", color = Color.White, style = MaterialTheme.typography.labelLarge) }
            }
        }
        else -> Unit
    }
}

/**
 * The picture of a photo or [video] in a grid of small tiles: its thumbnail. A photo without one
 * is shown itself, downloaded only as Settings allow ([LoadBadge] offers it otherwise). A video
 * without one has none (`null`): its file isn't a picture, and would be downloaded whole only to
 * show nothing.
 */
@Composable
fun rememberTile(accountId: String, media: MediaInfo, video: Boolean): MediaHandle? = when {
    media.thumbnail != null -> rememberMedia(accountId, media.thumbnail)
    video -> null
    else -> rememberMedia(accountId, media.source, auto = rememberAutoDownload(MediaCategory.Photo, media))
}

/** A video's preview with a play button; it downloads ahead (as Settings allow) to play at once. */
@Composable
private fun VideoThumbnail(media: MediaInfo, accountId: String, received: Boolean, onClick: () -> Unit) {
    val thumbnail = rememberMedia(accountId, media.thumbnail)
    val auto = rememberAutoDownload(MediaCategory.Video, media)
    val video = rememberMedia(accountId, media.source, auto = auto)
    SaveToGalleryWhenDownloaded(video, accountId, media, received, "video/mp4")
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .width(260.dp)
            .aspectRatio(media.aspect())
            .clip(RoundedCornerShape(12.dp))
            .background(Color.Black)
            .mediaClickable(onClick = onClick),
    ) {
        thumbnail?.path?.let {
            AsyncImage(model = it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
        Surface(shape = CircleShape, color = Color.Black.copy(alpha = 0.55f)) {
            Icon(Icons.Default.PlayArrow, stringResource(Res.string.media_play), tint = Color.White, modifier = Modifier.padding(10.dp).size(32.dp))
        }
        if (video?.state == MediaLoad.Loading) {
            CircularProgressIndicator(Modifier.size(56.dp), color = Color.White, strokeWidth = 3.dp)
        }
        if (video?.path == null) {
            formatSize(media.size)?.let { size ->
                Text(
                    size,
                    color = Color.White,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
        media.durationMs?.let { ms ->
            Text(
                formatDuration(ms.toLong()),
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
}

/** What an item that isn't the one in the player has. */
private val NotPlaying = Playback()

/** This playback if it's of item [id]. */
private fun Playback.of(id: String): Playback = if (this.id == id) this else NotPlaying

/** Play / pause, a waveform (voice notes) or progress bar to seek in, and the time. */
@Composable
private fun AudioPlayer(media: MediaInfo, accountId: String) {
    val app = LocalApp.current
    val player = app.audioPlayer
    // Only this item's: the player's state changes several times a second, and the other voice
    // notes on screen have nothing to do with it. The position moves the waveform without
    // recomposing (it's read when drawn), so this one recomposes once a second, for the time.
    val before = remember(player, media.source) { player.state.value.of(media.source) }
    val playback = remember(player, media.source) {
        player.state.map { it.of(media.source) }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(before)
    val current by remember(playback, media.source) { derivedStateOf { playback.value.id == media.source } }
    val playing by remember(playback) { derivedStateOf { playback.value.playing } }
    val speed by remember(playback) { derivedStateOf { playback.value.speed } }
    val time by remember(playback, media.durationMs) {
        derivedStateOf {
            val now = playback.value
            formatDuration(if (now.playing) now.positionMs else media.durationMs?.toLong() ?: now.durationMs)
        }
    }
    // Voice notes are small: they always download. Other audio is a file.
    val allowed = rememberAutoDownload(MediaCategory.File, media)
    val handle = rememberMedia(accountId, media.source, auto = media.isVoice || allowed)
    var playWhenReady by remember { mutableStateOf(false) }
    val title = media.filename ?: stringResource(if (media.isVoice) Res.string.media_voice else Res.string.media_audio)
    LaunchedEffect(handle?.path, playWhenReady) {
        val file = handle?.path
        if (playWhenReady && file != null) {
            playWhenReady = false
            player.toggle(media.source, file, title)
        }
    }
    val content = LocalContentColor.current
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.widthIn(min = 220.dp, max = 280.dp)) {
        FilledTonalIconButton(onClick = {
            val file = handle?.path
            if (file != null) {
                player.toggle(media.source, file, title)
            } else {
                playWhenReady = true
                handle?.start()
            }
        }) {
            when {
                handle?.state == MediaLoad.Loading -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                playing -> Icon(painterResource(Res.drawable.ic_pause), stringResource(Res.string.media_pause))
                else -> Icon(Icons.Default.PlayArrow, stringResource(Res.string.media_play))
            }
        }
        Column(Modifier.weight(1f).padding(start = 8.dp)) {
            Waveform(
                samples = media.waveform,
                progress = { playback.value.let { if (it.durationMs > 0) it.positionMs.toFloat() / it.durationMs else 0f } },
                color = content,
                onSeek = { fraction -> if (current) player.seek(media.source, fraction) },
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    time,
                    style = MaterialTheme.typography.labelSmall,
                    color = content.copy(alpha = 0.7f),
                    modifier = Modifier.weight(1f),
                )
                // The speed, while this one is playing or paused: tap for the next one.
                if (current) SpeedButton(speed, content) { player.nextSpeed() }
            }
        }
    }
    (handle?.state as? MediaLoad.Failed)?.let {
        Text(it.message, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
    }
    if (media.isVoice) VoiceTranscript(media, handle?.path)
}

/** "1×", "1.5×" or "2×" in a small pill; tapping it goes to the next speed. */
@Composable
private fun SpeedButton(speed: Float, color: Color, onClick: () -> Unit) {
    val label = if (speed % 1f == 0f) "${speed.toInt()}×" else "$speed×"
    val description = stringResource(Res.string.media_speed, label)
    Text(
        label,
        style = MaterialTheme.typography.labelSmall,
        color = color,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(color.copy(alpha = 0.12f))
            .semantics { contentDescription = description }
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

/** A voice note's text, made on the phone when asked for (Android 13+ with on-device speech). */
@Composable
private fun VoiceTranscript(media: MediaInfo, path: String?) {
    val file = path
    val transcriber = LocalApp.current.transcriber
    if (!remember { transcriber.available }) return
    val app = LocalApp.current
    val transcripts by transcriber.transcripts.collectAsStateWithLifecycle()
    val muted = LocalContentColor.current.copy(alpha = 0.7f)
    when (val transcript = transcripts[media.source]) {
        null -> if (file != null) {
            Text(
                stringResource(Res.string.voice_transcribe),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .padding(top = 4.dp)
                    .clickable { app.appScope.launch { transcriber.transcribe(media.source, file) } },
            )
        }
        Transcript.Working -> Text(
            stringResource(Res.string.voice_transcribing),
            style = MaterialTheme.typography.labelMedium,
            color = muted,
            modifier = Modifier.padding(top = 4.dp),
        )
        is Transcript.Text -> Text(
            transcript.text,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 4.dp).widthIn(max = 280.dp),
        )
        is Transcript.Failed -> Text(
            stringResource(
                when (transcript.reason) {
                    TranscriptFailure.Unavailable -> Res.string.voice_transcribe_unavailable
                    TranscriptFailure.NoSpeech -> Res.string.voice_transcribe_nothing
                    TranscriptFailure.Language -> Res.string.voice_transcribe_language
                    TranscriptFailure.Other -> Res.string.voice_transcribe_failed
                },
            ),
            style = MaterialTheme.typography.labelMedium,
            color = muted,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

/**
 * Bars of the voice note's loudness (flat when unknown), filled up to [progress], from the left in
 * every language (like the taps that seek). Drawn on one canvas that asks for [progress] itself:
 * playing only draws it again, and a chat full of voice notes has no box per bar to lay out.
 */
@Composable
private fun Waveform(samples: List<Float>, progress: () -> Float, color: Color, onSeek: (Float) -> Unit) {
    val bars = remember(samples) { if (samples.isEmpty()) List(40) { 0.3f } else resample(samples, 40) }
    val seek by rememberUpdatedState(onSeek)
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(28.dp)
            .pointerInput(Unit) {
                detectTapGestures { offset -> seek(offset.x / size.width) }
            },
    ) {
        val gap = 2.dp.toPx()
        val barWidth = (size.width - gap * (bars.size - 1)) / bars.size
        if (barWidth <= 0f) return@Canvas
        val corner = CornerRadius(minOf(2.dp.toPx(), barWidth / 2))
        val filled = progress()
        bars.forEachIndexed { i, level ->
            val barHeight = size.height * level.coerceIn(0.12f, 1f)
            drawRoundRect(
                color = if ((i + 0.5f) / bars.size <= filled) color else color.copy(alpha = 0.35f),
                topLeft = Offset(i * (barWidth + gap), (size.height - barHeight) / 2),
                size = Size(barWidth, barHeight),
                cornerRadius = corner,
            )
        }
    }
}

private fun resample(samples: List<Float>, count: Int): List<Float> = List(count) { i ->
    val from = i * samples.size / count
    val to = ((i + 1) * samples.size / count).coerceAtLeast(from + 1).coerceAtMost(samples.size)
    samples.subList(from, to).maxOrNull() ?: 0f
}

/**
 * A document: icon, name and size (with a PDF's first page above them once downloaded); tapping
 * downloads it and opens it in another app.
 */
@Composable
private fun FileRow(media: MediaInfo, accountId: String, kind: MediaKind) {
    val platform = LocalApp.current.platform
    val allowed = rememberAutoDownload(MediaCategory.File, media)
    val handle = rememberMedia(accountId, media.source, auto = allowed)
    var openWhenReady by remember { mutableStateOf(false) }
    LaunchedEffect(handle?.path, openWhenReady) {
        val file = handle?.path
        if (openWhenReady && file != null) {
            openWhenReady = false
            platform.openFile(file, media.mimetype)
        }
    }
    val content = LocalContentColor.current
    Column(
        Modifier
            .widthIn(min = 200.dp, max = 300.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(content.copy(alpha = 0.08f))
            .mediaClickable {
                val file = handle?.path
                if (file != null) platform.openFile(file, media.mimetype) else {
                    openWhenReady = true
                    handle?.start()
                }
            },
    ) {
        if (media.isPdf()) PdfPagePreview(handle?.path, Modifier.fillMaxWidth().height(140.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(10.dp),
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(40.dp)) {
                if (handle?.state == MediaLoad.Loading) {
                    CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp)
                } else {
                    Icon(painterResource(Res.drawable.ic_file), contentDescription = null, modifier = Modifier.size(32.dp))
                }
            }
            Column(Modifier.padding(start = 10.dp).weight(1f, fill = false)) {
                Text(
                    media.filename ?: mediaLabel(kind),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val details = listOfNotNull(
                    formatSize(media.size),
                    media.mimetype?.substringAfter('/')?.uppercase()?.take(8),
                ).joinToString(" · ")
                if (details.isNotEmpty()) {
                    Text(details, style = MaterialTheme.typography.labelSmall, color = content.copy(alpha = 0.7f))
                }
                (handle?.state as? MediaLoad.Failed)?.let {
                    Text(it.message, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error, maxLines = 2)
                }
            }
            // Keeping a copy on the device (Downloads), downloaded first if need be.
            val app = LocalApp.current
            IconButton(
                onClick = {
                    app.appScope.launch {
                        val path = handle?.path ?: runCatching { app.core.get().loadMedia(accountId, media.source) }.getOrNull()
                        if (path == null) {
                            platform.toast(Res.string.media_save_failed)
                        } else {
                            platform.saveForUser(path, media.mimetype, media.filename)
                        }
                    }
                },
                modifier = Modifier.padding(start = 4.dp).size(36.dp),
            ) {
                Icon(painterResource(Res.drawable.ic_download), stringResource(Res.string.media_save), Modifier.size(20.dp))
            }
        }
    }
}
