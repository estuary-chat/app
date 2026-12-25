package chat.estuary.ui.timeline

import chat.estuary.app.LocalApp
import chat.estuary.resources.Res
import chat.estuary.resources.gallery_select_album
import chat.estuary.resources.gallery_deselect_album
import chat.estuary.resources.media_save_all
import chat.estuary.ui.common.onSecondaryClick
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import chat.estuary.core.EventContent
import chat.estuary.core.MediaKind
import chat.estuary.core.MessageBody
import chat.estuary.core.ReactionGroup
import chat.estuary.core.SendState
import chat.estuary.core.TimelineEvent
import chat.estuary.ui.common.InitialsAvatar
import chat.estuary.ui.common.formatTime
import chat.estuary.ui.media.LoadBadge
import chat.estuary.ui.media.ViewerItem
import chat.estuary.ui.media.rememberTile
import org.jetbrains.compose.resources.stringResource

// Photos and videos sent together (a WhatsApp album, or several picked at once on either network)
// show as one grid, like WhatsApp: four or more in a row from one person, without captions or
// replies, each within a minute of the one before. Tapping a tile opens it in the viewer, which
// swipes on through the chat's photos and has reply, react and forward for the one on screen. The
// grid itself acts as one message: a long press selects all of its photos (to forward or delete
// them together), and its reactions show under it, all photos' together.

/** Fewer than this many in a row stay separate messages. */
private const val GALLERY_MIN = 4

/** The messages a row shows: a bubble's one, a gallery's photos and videos, none for the others. */
val TimelineRow.messages: List<TimelineEvent>
    get() = when (this) {
        is TimelineRow.Bubble -> listOf(event)
        is TimelineRow.Gallery -> events
        else -> emptyList()
    }

/**
 * Whether the row shows message [eventId]: a bubble that is it, or a gallery with it among its
 * photos (so jumping to a photo that is in a gallery lands on the gallery).
 */
fun TimelineRow.shows(eventId: String): Boolean = when (this) {
    is TimelineRow.Bubble -> event.eventId == eventId
    is TimelineRow.Gallery -> events.any { it.eventId == eventId }
    else -> false
}

/**
 * The reactions to a gallery's photos, together: one per emoji (in the order first given), with
 * everyone who gave it to any of them (each counted once), marked the user's own if they did.
 */
fun galleryReactions(events: List<TimelineEvent>): List<ReactionGroup> {
    val byKey = LinkedHashMap<String, ReactionGroup>()
    for (event in events) {
        for (group in event.reactions) {
            val seen = byKey[group.key]
            byKey[group.key] = if (seen == null) {
                group
            } else {
                // Someone who reacted to several photos the same way counts once.
                val reactors = (seen.reactors + group.reactors).distinctBy { it.userId }
                seen.copy(
                    count = if (reactors.isNotEmpty()) reactors.size.toUInt() else seen.count + group.count,
                    senders = if (reactors.isNotEmpty()) reactors.map { it.name } else (seen.senders + group.senders).distinct(),
                    reactors = reactors,
                    isOwn = seen.isOwn || group.isOwn,
                )
            }
        }
    }
    return byKey.values.toList()
}

/**
 * Tapping a gallery's reaction [key]: takes the user's own back from every photo that has it, or,
 * if they haven't given it, adds it to the first photo someone else gave it to (joining in, as
 * tapping a message's reaction does).
 */
fun toggleGalleryReaction(events: List<TimelineEvent>, key: String, toggle: (TimelineEvent, String) -> Unit) {
    val own = events.filter { event -> event.reactions.any { it.key == key && it.isOwn } }
    if (own.isNotEmpty()) {
        own.forEach { toggle(it, key) }
    } else {
        events.firstOrNull { event -> event.reactions.any { it.key == key } }?.let { toggle(it, key) }
    }
}

/** Each photo of a gallery comes at most this long after the one before. */
private const val GALLERY_WINDOW_MS = 60_000L

/** A photo or video that can be part of a gallery. */
private fun TimelineEvent.galleryMedia(): MessageBody.Media? {
    val body = (content as? EventContent.Message)?.body as? MessageBody.Media ?: return null
    val media = body.media ?: return null
    val ok = (body.kind == MediaKind.IMAGE || (body.kind == MediaKind.VIDEO && !media.isRound)) &&
        body.caption.isBlank() && !media.viewOnce && inReplyTo == null && thread == null &&
        eventId != null && sendState == SendState.Sent
    return body.takeIf { ok }
}

/** [rows] with runs of photos sent together made [TimelineRow.Gallery]s. */
fun withGalleries(rows: List<TimelineRow>): List<TimelineRow> {
    val out = ArrayList<TimelineRow>(rows.size)
    var run = ArrayList<TimelineRow.Bubble>()
    fun flush() {
        if (run.size >= GALLERY_MIN) {
            val first = run.first()
            out += TimelineRow.Gallery(
                key = "gallery:${first.key}",
                events = run.map { it.event },
                groupStart = first.groupStart,
                groupEnd = run.last().groupEnd,
                showSender = first.showSender,
                avatarSlot = first.avatarSlot,
            )
        } else {
            out += run
        }
        run = ArrayList()
    }
    for (row in rows) {
        val bubble = row as? TimelineRow.Bubble
        val previous = run.lastOrNull()?.event
        val joins = bubble != null && bubble.event.galleryMedia() != null && (
            previous == null || (
                previous.senderId == bubble.event.senderId &&
                    bubble.event.timestampMs.toLong() - previous.timestampMs.toLong() in 0..GALLERY_WINDOW_MS
                )
            )
        if (joins) {
            run += bubble
            continue
        }
        flush()
        if (bubble != null && bubble.event.galleryMedia() != null) run += bubble else out += row
    }
    flush()
    return out
}

/**
 * A [TimelineRow.Gallery]: the sender, a 2×2 grid ("+N" on the last tile), the time, and the
 * photos' reactions. A long press anywhere on it ([onToggleSelect]) selects all of its photos, as
 * does a tap while [selecting]; otherwise a tap on a tile opens that photo ([onOpen]).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun GalleryRow(
    row: TimelineRow.Gallery,
    accountId: String,
    onOpen: (TimelineEvent, ViewerItem) -> Unit,
    selecting: Boolean,
    albumSelected: Boolean,
    onToggleSelect: () -> Unit,
    onToggleReaction: (TimelineEvent, String) -> Unit,
    /** Saves all of the album's photos and videos to the device. */
    onSaveAll: () -> Unit,
) {
    val first = row.events.first()
    val own = first.isOwn
    val colors = MaterialTheme.colorScheme
    val desktop = LocalApp.current.platform.mouseAndKeyboard
    val touch = LocalApp.current.platform.touch
    var showOptions by remember { mutableStateOf(false) }
    val reactions = remember(row.events) { galleryReactions(row.events) }
    Box(Modifier.fillMaxWidth().padding(top = if (row.groupStart) 8.dp else 2.dp)) {
        if (row.avatarSlot && row.groupEnd) {
            InitialsAvatar(
                name = first.senderName ?: first.senderId,
                id = first.senderId,
                size = 30.dp,
                avatarUrl = first.senderAvatar,
                accountId = accountId,
                modifier = Modifier.align(Alignment.BottomStart).padding(bottom = 2.dp).clip(CircleShape),
            )
        }
        Column(
            horizontalAlignment = if (own) Alignment.End else Alignment.Start,
            modifier = Modifier.fillMaxWidth().padding(start = if (row.avatarSlot) 38.dp else 0.dp),
        ) {
            if (row.showSender) {
                Text(
                    first.senderName ?: first.senderId,
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.primary,
                    modifier = Modifier.padding(start = 4.dp, bottom = 2.dp),
                )
            }
            val shown = row.events.take(GALLERY_MIN)
            val more = row.events.size - shown.size
            // The gallery's touch area (the grid, its time and reactions): presses here act on all
            // of its photos at once, like a message's.
            Column(
                horizontalAlignment = if (own) Alignment.End else Alignment.Start,
                modifier = Modifier.combinedClickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = { if (selecting) onToggleSelect() },
                    onLongClick = if (desktop) null else onToggleSelect,
                ),
            ) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                    modifier = Modifier.width(260.dp).clip(RoundedCornerShape(14.dp))
                        .onSecondaryClick(if (desktop) ({ showOptions = true }) else null),
                ) {
                    DropdownMenu(expanded = showOptions, onDismissRequest = { showOptions = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(if (albumSelected) Res.string.gallery_deselect_album else Res.string.gallery_select_album)) },
                            onClick = { showOptions = false; onToggleSelect() },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(Res.string.media_save_all)) },
                            onClick = { showOptions = false; onSaveAll() },
                        )
                    }
                    shown.chunked(2).forEachIndexed { r, pair ->
                        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            pair.forEachIndexed { c, event ->
                                val body = event.galleryMedia() ?: return@forEachIndexed
                                val media = body.media ?: return@forEachIndexed
                                val video = body.kind == MediaKind.VIDEO
                                val handle = rememberTile(accountId, media, video)
                                val item = remember(media) {
                                    if (video) ViewerItem.Video(accountId, media) else ViewerItem.Image(accountId, media)
                                }
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .weight(1f)
                                        .aspectRatio(1f)
                                        .background(colors.surfaceVariant)
                                        .combinedClickable(
                                            onClick = { if (selecting) onToggleSelect() else onOpen(event, item) },
                                            onLongClick = if (!touch) null else onToggleSelect,
                                        ),
                                ) {
                                    handle?.path?.let { file ->
                                        coil3.compose.AsyncImage(
                                            model = file,
                                            contentDescription = null,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    }
                                    // The photo itself (it has no thumbnail) can be big, or not
                                    // downloaded by itself.
                                    if (media.thumbnail == null) LoadBadge(handle, media)
                                    if (video) {
                                        Icon(
                                            Icons.Default.PlayArrow,
                                            contentDescription = null,
                                            tint = Color.White,
                                            modifier = Modifier.size(36.dp).background(Color.Black.copy(alpha = 0.4f), CircleShape),
                                        )
                                    }
                                    if (r == 1 && c == 1 && more > 0) {
                                        Box(
                                            contentAlignment = Alignment.Center,
                                            modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.5f)),
                                        ) {
                                            Text("+$more", color = Color.White, style = MaterialTheme.typography.headlineMedium)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                Text(
                    remember(row.events.last().timestampMs) { formatTime(row.events.last().timestampMs) },
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                )
                if (reactions.isNotEmpty()) {
                    ReactionChips(reactions, accountId) { key -> toggleGalleryReaction(row.events, key, onToggleReaction) }
                }
            }
        }
    }
}
