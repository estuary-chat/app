package chat.estuary.ui.timeline

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import chat.estuary.app.LocalApp
import chat.estuary.core.ChatRef
import chat.estuary.core.CoreException
import chat.estuary.core.MessageBody
import chat.estuary.core.userMessage
import chat.estuary.platform.epochMillis
import chat.estuary.resources.*
import chat.estuary.notifications.ChatTarget
import chat.estuary.platform.toast
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/**
 * An invitation to a WhatsApp group sent in the chat (a card, not a link): its name and note, and
 * Join ([canJoin]: someone else's invitation) while it's valid, which joins and opens the group.
 */
@Composable
fun GroupInviteCard(body: MessageBody.GroupInvite, chat: ChatRef?, eventId: String?, canJoin: Boolean) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var joining by remember { mutableStateOf(false) }
    val expired = body.expiresMs?.let { it < epochMillis() } == true
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = Modifier.widthIn(min = 220.dp, max = 300.dp),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(Res.string.invite_card_title), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            Text(body.name.ifBlank { stringResource(Res.string.invite_card_group) }, style = MaterialTheme.typography.titleSmall)
            body.caption?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            when {
                expired -> Text(
                    stringResource(Res.string.invite_card_expired),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                canJoin && chat != null && eventId != null -> FilledTonalButton(
                    enabled = !joining,
                    onClick = {
                        joining = true
                        scope.launch {
                            try {
                                val group = app.core.get().whatsappAcceptInvite(chat, eventId)
                                app.requestOpenChat(ChatTarget(group.chat, group.name, group.isDirect))
                            } catch (e: CoreException) {
                                app.platform.toast(e.userMessage())
                            }
                            joining = false
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                ) { Text(stringResource(Res.string.invite_card_join)) }
            }
        }
    }
}
