package chat.estuary

import chat.estuary.notifications.from
import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.estuary.core.CoreState
import chat.estuary.notifications.ChatTarget
import chat.estuary.resources.*
import chat.estuary.ui.timeline.StandaloneChat
import org.jetbrains.compose.resources.stringResource

/**
 * One chat inside an Android conversation bubble. Launched by the system from a notification's
 * bubble metadata; each chat gets its own instance (documentLaunchMode="always").
 */
class BubbleActivity : EstuaryActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val target = ChatTarget.from(intent)
        if (target == null) {
            finish()
            return
        }
        setAppContent { BubbleChat(target, app) }
    }
}

@Composable
private fun BubbleChat(target: ChatTarget, app: EstuaryApplication) {
    val state by app.core.state.collectAsStateWithLifecycle()
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        when (val current = state) {
            CoreState.Starting -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            is CoreState.Failed -> Message(stringResource(Res.string.startup_failed, current.message))
            is CoreState.Running ->
                if (current.accounts.any { it.id == target.chat.accountId }) {
                    StandaloneChat(target, inBubble = true)
                } else {
                    Message(stringResource(Res.string.bubble_account_gone))
                }
        }
    }
}

@Composable
private fun Message(text: String) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(text, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge)
    }
}
