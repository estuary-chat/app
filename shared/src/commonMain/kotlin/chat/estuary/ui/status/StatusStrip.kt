package chat.estuary.ui.status

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.estuary.app.LocalApp
import chat.estuary.core.StatusAuthor
import chat.estuary.core.whatsAppStatusesFlow
import chat.estuary.resources.Res
import chat.estuary.resources.status_add
import chat.estuary.resources.status_my
import chat.estuary.ui.common.InitialsAvatar
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.jetbrains.compose.resources.stringResource

/**
 * WhatsApp status updates of every account, by author (Settings › WhatsApp): kept
 * current while the app is on screen (each change reads them all again, so not in the
 * background); empty while [enabled] is off.
 */
@Composable
fun rememberStatuses(enabled: Boolean): List<StatusAuthor> {
    val app = LocalApp.current
    val updates: Flow<List<StatusAuthor>> = remember(enabled) {
        if (enabled) flow { emitAll(app.core.get().whatsAppStatusesFlow()) } else flowOf(emptyList())
    }
    val statuses by updates.collectAsStateWithLifecycle(emptyList())
    return statuses
}

/**
 * The strip of status circles at the top of the Chats list: the user's own first (with a + to
 * post one), then their contacts', unseen ones ringed in the accent colour.
 */
@Composable
fun StatusStrip(
    authors: List<StatusAuthor>,
    onOpen: (StatusAuthor) -> Unit,
    onPost: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val own = authors.filter { it.isOwn }
    val others = authors.filterNot { it.isOwn }
    LazyRow(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        modifier = modifier,
    ) {
        if (own.isEmpty()) {
            item(key = "status:add") {
                StatusCircle(
                    label = stringResource(Res.string.status_add),
                    onClick = onPost,
                    ring = null,
                    badge = true,
                ) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.size(CIRCLE),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.Add, null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
                        }
                    }
                }
            }
        }
        items(own, key = { "status:own:${it.accountId}" }) { author ->
            StatusCircle(
                label = stringResource(Res.string.status_my),
                onClick = { onOpen(author) },
                ring = MaterialTheme.colorScheme.outline,
                badge = true,
                onBadge = onPost,
            ) {
                InitialsAvatar(author.name, author.userId, size = CIRCLE, avatarUrl = author.avatarUrl, accountId = author.accountId)
            }
        }
        items(others, key = { "status:${it.accountId}:${it.userId}" }) { author ->
            StatusCircle(
                label = author.name,
                onClick = { onOpen(author) },
                ring = if (author.allSeen) MaterialTheme.colorScheme.outlineVariant else MaterialTheme.colorScheme.primary,
                thickRing = !author.allSeen,
            ) {
                InitialsAvatar(author.name, author.userId, size = CIRCLE, avatarUrl = author.avatarUrl, accountId = author.accountId)
            }
        }
    }
}

private val CIRCLE = 56.dp

@Composable
private fun StatusCircle(
    label: String,
    onClick: () -> Unit,
    ring: androidx.compose.ui.graphics.Color?,
    thickRing: Boolean = false,
    badge: Boolean = false,
    onBadge: (() -> Unit)? = null,
    picture: @Composable () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .width(68.dp)
            .clip(MaterialTheme.shapes.medium)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 4.dp),
    ) {
        Box {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(CIRCLE + 8.dp)
                    .then(
                        if (ring != null) {
                            Modifier.border(if (thickRing) 2.5.dp else 1.5.dp, ring, CircleShape)
                        } else {
                            Modifier
                        },
                    ),
            ) { picture() }
            if (badge) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .size(22.dp)
                        .border(2.dp, MaterialTheme.colorScheme.background, CircleShape)
                        .then(if (onBadge != null) Modifier.clip(CircleShape).clickable(role = Role.Button, onClick = onBadge) else Modifier),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Default.Add, stringResource(Res.string.status_add), Modifier.size(16.dp))
                    }
                }
            }
        }
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}
