package chat.estuary.ui.inbox

import androidx.compose.runtime.getValue
import org.jetbrains.compose.resources.stringResource
import chat.estuary.resources.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import chat.estuary.core.ChatSummary
import chat.estuary.core.CoreException
import chat.estuary.core.CoreHolder
import chat.estuary.core.NetworkKind
import chat.estuary.core.SpaceSummary
import chat.estuary.core.spacesFlow
import chat.estuary.ui.common.coreViewModel
import chat.estuary.ui.common.identityColor
import chat.estuary.ui.common.initialsOf
import chat.estuary.ui.media.rememberAvatarPath
import coil3.compose.AsyncImage
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn

// The space (Matrix) or community (WhatsApp) of each chat in the chat list, like WhatsApp shows a
// group's community: a small rounded square on the avatar and the name after the chat's
// (Settings › Chat list › Show spaces in the chat list).

/** Spaces and communities are rounded squares, as in the Spaces tab. */
private val SpaceBadgeShape = RoundedCornerShape(percent = 28)

/** The space's badge, as a fraction of the avatar it sits on. */
private const val BadgeFraction = 0.42f

/** Space between the chat's name and its space. */
private val TagGap = 6.dp

/** When the name and the space don't both fit, the space keeps this share of the line… */
private const val TagShare = 0.4f

/** …and at least this much (or all it needs, if less). */
private val MinTagWidth = 48.dp

/**
 * The space each chat is in, by [chatSpaceKey]; built once per change of the core's spaces, and
 * empty (with nothing subscribed) while [enabled] is off. A chat in several spaces gets a
 * top-level one first, then the first by name.
 */
@Composable
fun rememberChatSpaces(enabled: Boolean): Map<String, SpaceSummary> {
    val current = rememberSpaces(enabled)
    return remember(current) { chatSpaceMap(current) }
}

/**
 * All spaces and communities of all accounts, kept while the user is on another tab or in a chat:
 * coming back, the first frame has them. (Starting empty each time, the list was drawn without its
 * groups and tags first, then again with them, and lost its place.)
 */
class ChatSpacesViewModel(holder: CoreHolder) : ViewModel() {
    val spaces: StateFlow<List<SpaceSummary>> = flow { emitAll(holder.get().spacesFlow()) }
        // Only decoration: without spaces the list still works.
        .catch { e -> if (e is CoreException) emit(emptyList()) else throw e }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
}

/** All spaces and communities of all accounts, kept current; empty (nothing subscribed) while off. */
@Composable
fun rememberSpaces(enabled: Boolean): List<SpaceSummary> {
    if (!enabled) return emptyList()
    val spaces by coreViewModel { ChatSpacesViewModel(it) }.spaces.collectAsStateWithLifecycle()
    return spaces
}

/** [chat]'s space from a [rememberChatSpaces] map; `null` for direct chats and chats in none. */
fun Map<String, SpaceSummary>.spaceOf(chat: ChatSummary): SpaceSummary? =
    if (chat.isDirect || isEmpty()) null else get(chatSpaceKey(chat.chat.accountId, chat.chat.id))

private fun chatSpaceKey(accountId: String, chatId: String) = "$accountId/$chatId"

/** Each chat's space among [spaces], by [chatSpaceKey] (read it with [spaceOf]). */
fun chatSpaceMap(spaces: List<SpaceSummary>): Map<String, SpaceSummary> {
    if (spaces.isEmpty()) return emptyMap()
    val byChat = HashMap<String, SpaceSummary>()
    spaces
        .sortedWith(
            compareBy<SpaceSummary> { !it.isTopLevel }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
                .thenBy { it.space.id },
        )
        .forEach { space ->
            space.chatIds.forEach { id -> byChat.putIfAbsent(chatSpaceKey(space.space.accountId, id), space) }
        }
    return byChat
}

/**
 * [space]'s picture (or initial) on a small rounded square, for the corner of an avatar of
 * [avatarSize]; [ring] (the row's background) sets it off from the avatar. Decorative: the name
 * after the chat's ([NameWithSpace]) is what screen readers read.
 */
@Composable
fun SpaceBadge(space: SpaceSummary, avatarSize: Dp, ring: Color, modifier: Modifier = Modifier) {
    val size = avatarSize * BadgeFraction
    val picture = rememberAvatarPath(space.space.accountId, space.avatarUrl)
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(size)
            .clearAndSetSemantics { },
    ) {
        if (picture != null) {
            AsyncImage(
                model = picture,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().clip(SpaceBadgeShape),
            )
        } else {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.fillMaxSize().background(identityColor(space.space.id), SpaceBadgeShape),
            ) {
                Text(
                    initialsOf(space.name),
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    // Sized to the badge, not the text size settings, so it always fits.
                    fontSize = with(LocalDensity.current) { (size * 0.5f).toSp() },
                    maxLines = 1,
                )
            }
        }
        // Drawn over the picture's edge, like the network badge's ring.
        Box(Modifier.fillMaxSize().border(1.5.dp, ring, SpaceBadgeShape))
    }
}

/**
 * The chat's [name], then its [space] as a small muted tag on the same line. The name comes
 * first, but leaves the tag enough to be recognised when both don't fit.
 */
@Composable
fun NameWithSpace(space: SpaceSummary, modifier: Modifier = Modifier, name: @Composable () -> Unit) {
    Layout(content = { name(); SpaceTag(space) }, modifier = modifier) { measurables, constraints ->
        val (nameMeasurable, tagMeasurable) = measurables
        val gap = TagGap.roundToPx()
        val nameNatural = nameMeasurable.maxIntrinsicWidth(constraints.maxHeight)
        val tagNatural = tagMeasurable.maxIntrinsicWidth(constraints.maxHeight)
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth else nameNatural + gap + tagNatural
        val tagReserve = minOf(tagNatural, maxOf(MinTagWidth.roundToPx(), (width * TagShare).toInt()))
        val nameWidth = minOf(nameNatural, width - gap - tagReserve).coerceAtLeast(0)
        val tagWidth = minOf(tagNatural, width - gap - nameWidth).coerceAtLeast(0)
        val namePlaceable = nameMeasurable.measure(Constraints(maxWidth = nameWidth, maxHeight = constraints.maxHeight))
        val tagPlaceable = tagMeasurable.measure(Constraints(maxWidth = tagWidth, maxHeight = constraints.maxHeight))
        val height = maxOf(namePlaceable.height, tagPlaceable.height)
            .coerceIn(constraints.minHeight, constraints.maxHeight)
        val used = (namePlaceable.width + gap + tagPlaceable.width).coerceIn(constraints.minWidth, constraints.maxWidth)
        layout(used, height) {
            namePlaceable.placeRelative(0, (height - namePlaceable.height) / 2)
            tagPlaceable.placeRelative(namePlaceable.width + gap, (height - tagPlaceable.height) / 2)
        }
    }
}

/** The space's name in a muted pill; read out as "In space …" / "In community …". */
@Composable
private fun SpaceTag(space: SpaceSummary) {
    val colors = MaterialTheme.colorScheme
    val spoken = stringResource(
        if (space.space.network == NetworkKind.WHATS_APP) Res.string.chat_list_in_community else Res.string.chat_list_in_space,
        space.name,
    )
    Text(
        space.name,
        style = MaterialTheme.typography.labelSmall,
        color = colors.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .clearAndSetSemantics { text = AnnotatedString(spoken) }
            // Translucent, so it reads on a selected row too.
            .background(colors.onSurfaceVariant.copy(alpha = 0.12f), RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 1.dp),
    )
}
