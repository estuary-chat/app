package chat.estuary.ui.inbox

import chat.estuary.ui.common.onSecondaryClick
import chat.estuary.app.LocalApp
import org.jetbrains.compose.resources.painterResource
import chat.estuary.resources.*
import chat.estuary.ui.common.AppPopup
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import chat.estuary.core.ChatRef
import chat.estuary.core.ChatSummary
import chat.estuary.core.NetworkKind
import chat.estuary.core.SpaceSummary
import chat.estuary.prefs.groupsSpace
import chat.estuary.prefs.spaceGroupingKey
import chat.estuary.prefs.withSpaceGrouped
import chat.estuary.ui.common.InitialsAvatar
import chat.estuary.ui.common.chatNameStyle
import chat.estuary.ui.common.formatChatTimestamp
import chat.estuary.ui.theme.ListDensity
import chat.estuary.ui.theme.LocalAppearance
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

// A space's (Matrix) or community's (WhatsApp) chats under one row in the Chats list, like
// WhatsApp communities (Settings › Preferences › Chats, or per space from its menu or a long
// press on one of its chats). The row opens the space's screen, which lists them.

/** Spaces and communities are rounded squares, as in the Spaces tab. */
private val GroupShape = RoundedCornerShape(percent = 28)

/** A space's chats grouped under one row, newest first (never empty). */
data class SpaceGroup(val space: SpaceSummary, val chats: List<ChatSummary>)

/** One row of the Chats list: a chat, or a space's grouped chats. */
sealed interface ChatListEntry {
    val key: String

    data class Chat(val chat: ChatSummary) : ChatListEntry {
        override val key get() = "${chat.chat.accountId}:${chat.chat.id}"
    }

    data class Group(val group: SpaceGroup) : ChatListEntry {
        override val key get() = "group:${group.space.space.accountId}:${group.space.space.id}"
    }
}

/**
 * [chats] (in list order) with those in a grouped space ([grouped], a [chatSpaceMap] of the
 * grouped spaces) replaced by one row for it, where its newest chat would be.
 */
fun groupBySpace(chats: List<ChatSummary>, grouped: Map<String, SpaceSummary>): List<ChatListEntry> {
    if (grouped.isEmpty()) return chats.map { ChatListEntry.Chat(it) }
    // A chat, or the key of a group at its first (newest) chat.
    val slots = ArrayList<Any>(chats.size)
    val groups = HashMap<String, Pair<SpaceSummary, MutableList<ChatSummary>>>()
    for (chat in chats) {
        val space = grouped.spaceOf(chat)
        if (space == null) {
            slots += chat
        } else {
            val key = spaceGroupingKey(space.space.accountId, space.space.id)
            groups.getOrPut(key) {
                slots += key
                space to mutableListOf()
            }.second += chat
        }
    }
    return slots.map { slot ->
        if (slot is ChatSummary) {
            ChatListEntry.Chat(slot)
        } else {
            val (space, members) = groups.getValue(slot as String)
            ChatListEntry.Group(SpaceGroup(space, members))
        }
    }
}

/**
 * A space's grouped chats: its picture and name with how many chats, the newest chat's latest
 * message, and the unread messages of all of them (muted chats only quietly).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SpaceGroupRow(group: SpaceGroup, onClick: () -> Unit, onLongClick: () -> Unit, modifier: Modifier = Modifier, expanded: Boolean? = null) {
    val space = group.space
    val newest = group.chats.first()
    val loud = group.chats.filterNot { it.isMuted }
    val unreadCount = loud.sumOf { it.unreadCount.toLong() }
    val quietCount = group.chats.filter { it.isMuted }.sumOf { it.unreadCount.toLong() }
    val unread = unreadCount > 0 || loud.any { it.isMarkedUnread }
    val colors = MaterialTheme.colorScheme
    val appearance = LocalAppearance.current
    val compact = appearance.density == ListDensity.Compact
    val desktop = LocalApp.current.platform.mouseAndKeyboard
    val touch = LocalApp.current.platform.touch
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp)
            .clip(MaterialTheme.shapes.large)
            .background(colors.surface)
            .onSecondaryClick(onLongClick)
            .rowOptionsShortcut(if (desktop) onLongClick else null)
            .combinedClickable(onClick = onClick, onLongClick = if (!touch) null else onLongClick)
            .padding(horizontal = 8.dp, vertical = if (compact) 6.dp else 10.dp),
    ) {
        InitialsAvatar(
            name = space.name,
            id = space.space.id,
            network = space.space.network,
            size = if (compact) 40.dp else 52.dp,
            shape = GroupShape,
            avatarUrl = space.avatarUrl,
            accountId = space.space.accountId,
            onClick = onClick,
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // The name takes what the count leaves; the count follows it.
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    Text(
                        space.name,
                        style = chatNameStyle,
                        fontWeight = if (unread) FontWeight.Bold else FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Text(
                        pluralStringResource(Res.plurals.space_group_chats, group.chats.size, group.chats.size),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        modifier = Modifier
                            .padding(start = 6.dp)
                            .background(colors.onSurfaceVariant.copy(alpha = 0.12f), RoundedCornerShape(6.dp))
                            .padding(horizontal = 6.dp, vertical = 1.dp),
                    )
                }
                newest.lastActivityMs?.let { ms ->
                    Text(
                        remember(ms) { formatChatTimestamp(ms) },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (unread) FontWeight.Bold else FontWeight.Medium,
                        color = if (unread) colors.primary else colors.onSurfaceVariant,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
            if (appearance.previewLines > 0) {
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // The newest chat, then its latest message.
                    val preview = newest.preview?.let { previewText(it, newest.isDirect) }
                    Text(
                        buildAnnotatedString {
                            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(newest.name) }
                            if (preview != null && preview.isNotEmpty()) {
                                append(" · ")
                                append(preview)
                            }
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (unread) colors.onSurface else colors.onSurfaceVariant,
                        maxLines = if (compact) 1 else appearance.previewLines,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    GroupUnread(group, unreadCount, quietCount)
                }
            }
        }
        if (expanded != null) {
            Icon(if (expanded) Icons.Default.KeyboardArrowDown else Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
        }
    }
}

/** Like a chat's unread indicator, for all the group's chats together. */
@Composable
private fun GroupUnread(group: SpaceGroup, unreadCount: Long, quietCount: Long) {
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (group.chats.all { it.isMuted }) {
            Icon(
                painterResource(Res.drawable.ic_notifications_off),
                contentDescription = stringResource(Res.string.chat_muted),
                tint = colors.onSurfaceVariant,
                modifier = Modifier.padding(start = 6.dp).size(16.dp),
            )
        }
        if (group.chats.any { it.mentionCount > 0u }) {
            CountBadge("@", colors.primary, colors.onPrimary, stringResource(Res.string.chat_mentioned))
        }
        fun shown(count: Long) = if (count > 999) "999+" else count.toString()
        when {
            unreadCount > 0 -> CountBadge(shown(unreadCount), colors.primary, colors.onPrimary, null)
            quietCount > 0 -> CountBadge(shown(quietCount), colors.outline, colors.surface, null)
            group.chats.any { it.isMarkedUnread } -> CountBadge(null, colors.primary, colors.onPrimary, null)
        }
    }
}

/** Long-press options of a grouped space: show its chats separately again. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpaceGroupSheet(group: SpaceGroup, onDismiss: () -> Unit, onOpenSpace: (() -> Unit)? = null) {
    val app = LocalApp.current
    val space = group.space
    AppPopup(onDismissRequest = onDismiss, scrollable = true) {
        Column(Modifier.padding(bottom = 24.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            ) {
                InitialsAvatar(
                    space.name,
                    space.space.id,
                    size = 40.dp,
                    network = space.space.network,
                    shape = GroupShape,
                    avatarUrl = space.avatarUrl,
                    accountId = space.space.accountId,
                )
                Spacer(Modifier.width(12.dp))
                Text(space.name, style = chatNameStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (onOpenSpace != null) ListItem(
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable {
                    onDismiss()
                    onOpenSpace()
                },
            ) { Text(stringResource(Res.string.space_group_open)) }
            ListItem(
                supportingContent = { Text(stringResource(Res.string.space_group_separate_summary)) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable {
                    onDismiss()
                    app.prefs.update { it.withSpaceGrouped(space.space.accountId, space.space.id, grouped = false) }
                },
            ) { Text(stringResource(Res.string.space_group_separate)) }
        }
    }
}

/** A switch for grouping [space]'s chats in the Chats list (in a chat's long-press options). */
@Composable
fun SpaceGroupingOption(space: SpaceSummary) {
    val app = LocalApp.current
    val prefs by app.prefs.prefs.collectAsState()
    val ref = space.space
    val grouped = prefs.groupsSpace(ref.accountId, ref.id)
    val set = { on: Boolean -> app.prefs.update { it.withSpaceGrouped(ref.accountId, ref.id, on) } }
    ListItem(
        supportingContent = { Text(stringResource(groupingSummary(ref))) },
        leadingContent = {
            InitialsAvatar(space.name, ref.id, size = 24.dp, shape = GroupShape, avatarUrl = space.avatarUrl, accountId = ref.accountId)
        },
        trailingContent = { Switch(checked = grouped, onCheckedChange = set) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable { set(!grouped) },
    ) { Text(stringResource(Res.string.chat_option_group_under, space.name)) }
}

/** The same, as an item of a space screen's menu. */
@Composable
fun SpaceGroupingMenuItem(space: ChatRef) {
    val app = LocalApp.current
    val prefs by app.prefs.prefs.collectAsState()
    val grouped = prefs.groupsSpace(space.accountId, space.id)
    val set = { on: Boolean -> app.prefs.update { it.withSpaceGrouped(space.accountId, space.id, on) } }
    DropdownMenuItem(
        text = {
            Column {
                Text(stringResource(Res.string.space_group_title))
                Text(
                    stringResource(groupingSummary(space)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        trailingIcon = { Checkbox(checked = grouped, onCheckedChange = set) },
        onClick = { set(!grouped) },
    )
}

private fun groupingSummary(space: ChatRef) =
    if (space.network == NetworkKind.WHATS_APP) Res.string.space_group_summary_community else Res.string.space_group_summary_space
