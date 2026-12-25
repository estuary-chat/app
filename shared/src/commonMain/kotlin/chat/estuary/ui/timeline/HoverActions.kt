package chat.estuary.ui.timeline

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.estuary.app.LocalApp
import chat.estuary.core.TimelineEvent
import chat.estuary.ui.emoji.EmojiPrefs
import chat.estuary.resources.Res
import chat.estuary.resources.ic_reply
import chat.estuary.resources.message_reply
import chat.estuary.resources.viewer_more
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * The desktop's actions over the message the mouse is on: three quick reactions (the user's
 * first), reply, and the rest ([onMore]: the message's actions, as right-click shows them).
 */
@Composable
internal fun MessageHoverBar(
    event: TimelineEvent,
    canReply: Boolean,
    onReact: (String) -> Unit,
    onReply: () -> Unit,
    onMore: () -> Unit,
    modifier: Modifier = Modifier,
    /** Reactions can be sent (not to a group the user left). */
    canReact: Boolean = true,
) {
    val emojiPrefsStore = LocalApp.current.preferences("emoji")
    val emojiPrefs = remember { EmojiPrefs(emojiPrefsStore) }
    val quick = remember { emojiPrefs.quickReactions().take(3) }
    // Only a message that reached the server takes reactions.
    val sent = event.eventId != null && canReact
    Surface(
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shadowElevation = 3.dp,
        modifier = modifier,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 4.dp)) {
            if (sent) {
                val own = event.reactions.filter { it.isOwn }.map { it.key }.toSet()
                quick.forEach { emoji ->
                    Text(
                        emoji,
                        fontSize = 18.sp,
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable {
                                if (emoji !in own) emojiPrefs.usedReaction(emoji)
                                onReact(emoji)
                            }
                            .padding(6.dp),
                    )
                }
            }
            if (canReply) {
                IconButton(onClick = onReply, modifier = Modifier.size(32.dp)) {
                    Icon(painterResource(Res.drawable.ic_reply), stringResource(Res.string.message_reply), Modifier.size(18.dp))
                }
            }
            IconButton(onClick = onMore, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Default.MoreVert, stringResource(Res.string.viewer_more), Modifier.size(18.dp))
            }
        }
    }
}

/**
 * A message's bubble with the desktop's hover bar ([bar], while it shows) beside it on its open
 * side (left of the user's own, right of others'), where it covers nothing; when the row has no
 * room there, over the bubble's far top corner. [gutter] is kept on the open side either way, and
 * like the bar's room it belongs to the message (hovering or pressing there acts on it).
 */
@Composable
internal fun BubbleWithHoverBar(
    own: Boolean,
    gutter: Dp,
    bar: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
    bubble: @Composable () -> Unit,
) {
    val barContent: @Composable () -> Unit = bar ?: {}
    Layout(contents = listOf(bubble, barContent), modifier = modifier) { (bubbles, bars), constraints ->
        val gutterPx = gutter.roundToPx()
        val gap = 4.dp.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val shown = bubbles.first().measure(loose.copy(maxWidth = (constraints.maxWidth - gutterPx).coerceAtLeast(0)))
        val barShown = bars.firstOrNull()?.measure(loose)
        // The bubble and the bar side by side, if the row has room for both.
        val besideWidth = barShown?.let { shown.width + gap + it.width }?.takeIf { it <= constraints.maxWidth }
        val beside = besideWidth != null
        val width = maxOf(shown.width + gutterPx, besideWidth ?: 0)
            .coerceIn(constraints.minWidth, constraints.maxWidth)
        // The bubble's height, so the row doesn't change as the bar comes and goes.
        val height = shown.height.coerceIn(constraints.minHeight, constraints.maxHeight)
        layout(width, height) {
            val bubbleX = if (own) width - shown.width else 0
            shown.placeRelative(bubbleX, 0)
            barShown?.let { b ->
                b.placeRelative(
                    x = when {
                        beside && own -> bubbleX - gap - b.width
                        beside -> shown.width + gap
                        own -> 0
                        else -> width - b.width
                    },
                    y = 0,
                )
            }
        }
    }
}
