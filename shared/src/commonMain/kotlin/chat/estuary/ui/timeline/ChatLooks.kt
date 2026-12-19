package chat.estuary.ui.timeline

import chat.estuary.platform.isEmojiCluster
import chat.estuary.platform.previousCharacterStart
import chat.estuary.prefs.parseArgbColor
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import chat.estuary.resources.*
import coil3.compose.AsyncImage
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

// The chat screen's look and feel from the app's preferences: wallpaper, large emoji, the
// "Forwarded" label and the incognito keyboard.

/**
 * The chat background behind the messages: nothing for `null`, a colour for `#RRGGBB`, else a
 * picture file in the app's storage, cropped to fill and darkened by [dim] (0 to 1).
 */
@Composable
fun ChatWallpaper(wallpaper: String?, dim: Float, modifier: Modifier = Modifier) {
    if (wallpaper.isNullOrBlank()) return
    if (wallpaper.startsWith("#")) {
        val color = remember(wallpaper) {
            runCatching { Color(parseArgbColor(wallpaper)) }.getOrNull()
        } ?: return
        Box(modifier.fillMaxSize().background(color))
        return
    }
    Box(modifier.fillMaxSize()) {
        AsyncImage(
            model = wallpaper,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        val alpha = dim.coerceIn(0f, 1f)
        if (alpha > 0f) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = alpha)))
    }
}

/** "Forwarded" above a message forwarded from another chat, like WhatsApp. */
@Composable
fun ForwardedLabel(modifier: Modifier = Modifier) {
    val muted = LocalContentColor.current.copy(alpha = 0.7f)
    Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier.padding(bottom = 4.dp)) {
        Icon(painterResource(Res.drawable.ic_forward), contentDescription = null, tint = muted, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(4.dp))
        Text(
            stringResource(Res.string.chat_forwarded),
            style = MaterialTheme.typography.labelMedium,
            fontStyle = FontStyle.Italic,
            color = muted,
        )
    }
}

/**
 * With [enabled] ("Enter sends"), a hardware keyboard's Enter calls [onSend] and Shift+Enter
 * starts a new line: [onNewLine], or (null) the text field's own. Soft keyboards show a Send key
 * instead (`ImeAction.Send`).
 */
fun Modifier.sendOnEnter(enabled: Boolean, onNewLine: (() -> Unit)?, onSend: () -> Unit): Modifier =
    if (!enabled) {
        this
    } else {
        onPreviewKeyEvent { event ->
            if (event.key != Key.Enter && event.key != Key.NumPadEnter) return@onPreviewKeyEvent false
            if (event.isShiftPressed && onNewLine == null) return@onPreviewKeyEvent false
            if (event.type == KeyEventType.KeyDown) {
                if (event.isShiftPressed) onNewLine?.invoke() else onSend()
            }
            true
        }
    }

/**
 * Composer keys of a hardware keyboard, for going through the chat's messages without leaving
 * the field:
 * - Esc calls [onEscape] (dropping the highlighted message, a reply or an edit) when given, else
 *   goes on to mean back.
 * - ↑ past the start of the text ([atStart]: an empty field, or the caret at its very beginning,
 *   where the first ↑ on the first line takes it) calls [onWalk] with -1: the message above.
 *   ↓ while one is highlighted ([walking]) calls it with 1. `null`: not now (editing).
 * - Enter in an empty field ([empty]), Shift+F10 or the Menu key, while one is highlighted,
 *   calls [onMenu]: its actions.
 * - Page Up and Page Down call [onPage] (-1, 1): the messages scroll a page.
 */
fun Modifier.composerKeys(
    onEscape: (() -> Unit)?,
    onWalk: ((Int) -> Boolean)?,
    walking: Boolean,
    atStart: () -> Boolean,
    empty: () -> Boolean,
    onMenu: () -> Unit,
    onPage: (Int) -> Unit,
): Modifier =
    onPreviewKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        val plain = !event.isShiftPressed && !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed
        when {
            event.key == Key.Escape && onEscape != null -> {
                onEscape()
                true
            }
            event.key == Key.DirectionUp && plain && onWalk != null && atStart() -> onWalk(-1)
            event.key == Key.DirectionDown && plain && onWalk != null && walking -> onWalk(1)
            walking && (event.key == Key.Enter || event.key == Key.NumPadEnter) && plain && empty() -> {
                onMenu()
                true
            }
            walking && (event.key == Key.Menu || (event.key == Key.F10 && event.isShiftPressed)) -> {
                onMenu()
                true
            }
            (event.key == Key.PageUp || event.key == Key.PageDown) && plain -> {
                onPage(if (event.key == Key.PageUp) -1 else 1)
                true
            }
            else -> false
        }
    }

/**
 * While [count] suggestions show over the composer, a hardware keyboard's ↑ and ↓ move between
 * them ([onMove] with -1 or 1), and Tab, or Enter without Shift, picks the highlighted one
 * ([onPick]) instead of moving focus or sending.
 */
fun Modifier.suggestionKeys(count: Int, onMove: (Int) -> Unit, onPick: () -> Unit): Modifier =
    onPreviewKeyEvent { event ->
        if (count == 0) return@onPreviewKeyEvent false
        val down = event.type == KeyEventType.KeyDown
        val enter = (event.key == Key.Enter || event.key == Key.NumPadEnter) && !event.isShiftPressed
        when {
            event.key == Key.DirectionUp || event.key == Key.DirectionDown -> {
                if (down) onMove(if (event.key == Key.DirectionUp) -1 else 1)
                true
            }
            event.key == Key.Tab || enter -> {
                if (down) onPick()
                true
            }
            else -> false
        }
    }

/** A suggestion row's look while the keyboard is on it ([on]). */
@Composable
fun Modifier.highlighted(on: Boolean): Modifier =
    if (on) background(MaterialTheme.colorScheme.secondaryContainer) else this

/** The most emoji a message may have to show them large. */
private const val LARGE_EMOJI_MAX = 3

/**
 * How many emoji [text] is when it is nothing but 1 to 3 emoji (spaces between them are fine),
 * else 0. Emoji made of several code points (skin tones, families, flags, keycaps) count once.
 */
fun largeEmojiCount(text: String): Int {
    val trimmed = text.trim()
    // Three emoji of the longest kinds (ZWJ families, tag flags) stay well under this.
    if (trimmed.isEmpty() || trimmed.length > 48) return 0
    var count = 0
    var end = trimmed.length
    while (end > 0) {
        val start = previousCharacterStart(trimmed, end)
        val cluster = trimmed.substring(start, end)
        if (cluster.isNotBlank()) {
            if (!isEmojiCluster(cluster)) return 0
            count++
            if (count > LARGE_EMOJI_MAX) return 0
        }
        end = start
    }
    return count
}

/** A message of [count] emoji ([largeEmojiCount]), shown large without a bubble. */
@Composable
fun LargeEmojiText(text: String, count: Int) {
    val base = MaterialTheme.typography.bodyLarge.fontSize.takeIf { it.isSpecified } ?: 16.sp
    val scale = when (count) {
        1 -> 3f
        2 -> 2.5f
        else -> 2.1f
    }
    Text(text.trim(), fontSize = base * scale, lineHeight = base * scale * 1.2f)
}
