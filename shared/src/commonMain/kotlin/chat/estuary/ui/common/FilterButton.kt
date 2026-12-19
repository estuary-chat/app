package chat.estuary.ui.common

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import chat.estuary.resources.Res
import chat.estuary.resources.filter_menu
import chat.estuary.resources.filter_more
import chat.estuary.resources.filter_unread_only
import chat.estuary.resources.ic_filter
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * The desktop's filter button, at the right of a list's title bar: a dot and the accent colour
 * while [active] filters are on, and what they are on hover.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FilterButton(active: List<String>, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val label = stringResource(Res.string.filter_menu)
    val description = if (active.isEmpty()) label else "$label: ${active.joinToString(", ")}"
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
        state = rememberTooltipState(),
        tooltip = { PlainTooltip { Text(description) } },
        modifier = modifier,
    ) {
        IconButton(onClick = onClick) {
            BadgedBox(badge = { if (active.isNotEmpty()) Badge() }) {
                Icon(
                    painterResource(Res.drawable.ic_filter),
                    contentDescription = description,
                    tint = if (active.isNotEmpty()) MaterialTheme.colorScheme.primary else LocalContentColor.current,
                )
            }
        }
    }
}

/**
 * The desktop chat list's filter button, in two: a click on the filter shows only unread chats
 * (and again, all of them), the arrow beside it the other filters ([onMenu]). [unread]: that's
 * on; [others]: the other filters on, for the arrow's badge and tooltip.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UnreadFilterButton(
    unread: Boolean,
    others: List<String>,
    onUnread: () -> Unit,
    onMenu: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val unreadLabel = stringResource(Res.string.filter_unread_only)
    val more = stringResource(Res.string.filter_more)
    val description = if (others.isEmpty()) more else "${stringResource(Res.string.filter_menu)}: ${others.joinToString(", ")}"
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
            state = rememberTooltipState(),
            tooltip = { PlainTooltip { Text(unreadLabel) } },
        ) {
            IconToggleButton(checked = unread, onCheckedChange = { onUnread() }) {
                Icon(painterResource(Res.drawable.ic_filter), contentDescription = unreadLabel)
            }
        }
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
            state = rememberTooltipState(),
            tooltip = { PlainTooltip { Text(description) } },
        ) {
            IconButton(onClick = onMenu, modifier = Modifier.width(32.dp)) {
                BadgedBox(badge = { if (others.isNotEmpty()) Badge() }) {
                    Icon(
                        Icons.Default.ArrowDropDown,
                        contentDescription = description,
                        tint = if (others.isNotEmpty()) MaterialTheme.colorScheme.primary else LocalContentColor.current,
                    )
                }
            }
        }
    }
}
