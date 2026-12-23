package chat.estuary.calls

import org.jetbrains.compose.resources.painterResource
import chat.estuary.resources.*
import chat.estuary.ui.common.AppPopup
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Face
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.estuary.core.ChatMember
import chat.estuary.core.CoreState
import chat.estuary.core.MemberState
import chat.estuary.core.WhatsAppCallParticipant
import chat.estuary.core.WhatsAppParticipantState
import chat.estuary.ui.common.InitialsAvatar
import chat.estuary.app.LocalApp
import org.jetbrains.compose.resources.stringResource

/** The reactions a WhatsApp group call offers (WhatsApp's own few). */
private val REACTIONS = listOf("👍", "❤️", "😂", "😮", "😢", "🙏")

/** A raised hand, on tiles and in the participants list. */
private const val HAND = "✋"

/**
 * A WhatsApp group call's actions, at the end of its header: react, raise the hand, and the
 * participants (to see who's in it and ring more people).
 */
@Composable
internal fun GroupActions(state: CallState, controls: CallControls, onPeople: () -> Unit) {
    var reacting by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { reacting = true }) {
            Icon(Icons.Default.Face, stringResource(Res.string.call_react))
        }
        DropdownMenu(expanded = reacting, onDismissRequest = { reacting = false }) {
            Row(Modifier.padding(horizontal = 8.dp)) {
                REACTIONS.forEach { emoji ->
                    TextButton(
                        onClick = {
                            reacting = false
                            controls.react(emoji)
                        },
                    ) { Text(emoji, fontSize = 22.sp) }
                }
            }
        }
    }
    val hand = stringResource(if (state.handRaised) Res.string.call_lower_hand else Res.string.call_raise_hand)
    FilledIconToggleButton(
        checked = state.handRaised,
        onCheckedChange = { controls.setHandRaised(it) },
        modifier = Modifier.semantics { contentDescription = hand },
    ) { Text(HAND, fontSize = 18.sp) }
    IconButton(onClick = onPeople) {
        Icon(painterResource(Res.drawable.ic_contact), stringResource(Res.string.call_participants))
    }
}

/** A tile's marks, at its top: a reaction just sent, and a raised hand. */
@Composable
internal fun TileMarks(tile: CallTile, modifier: Modifier) {
    if (tile.reaction == null && !tile.handRaised) return
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
            .padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        tile.reaction?.let { Text(it, fontSize = 26.sp) }
        if (tile.handRaised) Text(HAND, fontSize = 20.sp)
    }
}

/**
 * A WhatsApp group call's participants: everyone in the call's list (in it, being rung, or not),
 * with a button to ring those who aren't in it; then the group's members who aren't in the list,
 * to add.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ParticipantsSheet(state: CallState, controls: CallControls, onDismiss: () -> Unit) {
    val app = LocalApp.current
    var members by remember { mutableStateOf<List<ChatMember>>(emptyList()) }
    LaunchedEffect(state.chat) {
        if (state.isDirect) return@LaunchedEffect
        members = runCatching { app.core.get().chatMembers(state.chat) }.getOrDefault(emptyList())
    }
    // The user's own number, to leave them out of the members.
    val ownDigits = (app.core.state.value as? CoreState.Running)?.accounts
        ?.firstOrNull { it.id == state.chat.accountId }?.userId?.filter { it.isDigit() }
    val listed = state.participants.flatMap { listOf(it.key, it.personId) }.toSet()
    val others = members.filter { member ->
        member.state == MemberState.JOINED &&
            member.userId !in listed && member.avatarUrl !in listed &&
            listOfNotNull(member.userId, member.avatarUrl).none { id ->
                ownDigits != null && ownDigits.isNotEmpty() && id.substringBefore('@') == ownDigits
            }
    }
    AppPopup(onDismissRequest = onDismiss) {
        LazyColumn(Modifier.padding(bottom = 24.dp)) {
            item {
                SheetTitle(stringResource(Res.string.call_participants))
            }
            items(state.participants, key = { it.key }) { person ->
                Person(
                    name = person.name + if (person.handRaised) " $HAND" else "",
                    id = person.key,
                    avatarUrl = person.personId,
                    status = participantStatus(person),
                    accountId = state.chat.accountId,
                    action = stringResource(Res.string.call_ring).takeIf { person.state == WhatsAppParticipantState.AWAY },
                    onAction = { controls.ring(person.key, person.name) },
                )
            }
            if (others.isNotEmpty()) {
                item { SheetTitle(stringResource(Res.string.call_add_from_group)) }
                items(others, key = { "member:${it.userId}" }) { member ->
                    Person(
                        name = member.name,
                        id = member.userId,
                        avatarUrl = member.avatarUrl,
                        status = null,
                        accountId = state.chat.accountId,
                        action = stringResource(Res.string.call_add),
                        onAction = { controls.ring(member.userId, member.name) },
                    )
                }
            }
        }
    }
}

@Composable
private fun participantStatus(person: WhatsAppCallParticipant): String = when (person.state) {
    WhatsAppParticipantState.IN_CALL -> stringResource(
        when {
            person.screenSharing -> Res.string.call_participant_sharing
            person.video -> Res.string.call_participant_video
            else -> Res.string.call_participant_in_call
        },
    )
    WhatsAppParticipantState.RINGING -> stringResource(Res.string.call_participant_ringing)
    WhatsAppParticipantState.AWAY -> stringResource(Res.string.call_participant_away)
}

@Composable
private fun SheetTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 4.dp),
    )
}

@Composable
private fun Person(
    name: String,
    id: String,
    avatarUrl: String?,
    status: String?,
    accountId: String,
    action: String?,
    onAction: () -> Unit,
) {
    ListItem(
        // On the sheet's own colour.
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        leadingContent = {
            InitialsAvatar(name = name, id = id, size = 40.dp, avatarUrl = avatarUrl, accountId = accountId)
        },
        supportingContent = status?.let { { Text(it) } },
        trailingContent = action?.let { label -> { TextButton(onClick = onAction) { Text(label) } } },
        modifier = Modifier.padding(horizontal = 8.dp),
    ) { Text(name) }
}
