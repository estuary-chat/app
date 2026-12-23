package chat.estuary.desktop

import chat.estuary.widgets.LocalWidgetWindow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.rememberWindowState
import chat.estuary.app.LocalApp
import chat.estuary.notifications.ChatTarget
import chat.estuary.platform.ToastHost
import chat.estuary.privacy.PasscodeLockHost
import chat.estuary.ui.theme.EstuaryTheme
import chat.estuary.ui.timeline.TimelineScreen

/**
 * One chat in a window of its own, beside Estuary's (the chat's top bar opens it). Its threads
 * open in the same window; Escape goes back from one. Locked with the app.
 */
@Composable
internal fun ChatWindow(app: DesktopApp, target: ChatTarget, icon: Painter, onClose: () -> Unit) {
    // The thread shown, by its first message.
    var thread by remember { mutableStateOf<String?>(null) }
    Window(
        onCloseRequest = onClose,
        state = rememberWindowState(size = DpSize(520.dp, 760.dp)),
        title = target.name,
        icon = icon,
        onPreviewKeyEvent = { event ->
            if (thread != null && event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                thread = null
                true
            } else {
                false
            }
        },
    ) {
        window.minimumSize = java.awt.Dimension(360, 480)
        // Asked for again: forward.
        LaunchedEffect(target.chat) {
            app.platform.chatWindowToFront.collect { chat ->
                if (chat == target.chat) window.run { if (isMinimized()) restore(); toFront() }
            }
        }
        CompositionLocalProvider(LocalApp provides app, LocalWidgetWindow provides window) {
            EstuaryTheme {
                WindowFrameColors()
                ToastHost(app.platform.toasts) {
                    PasscodeLockHost(app.appLock) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            val root = thread
                            if (root == null) {
                                TimelineScreen(
                                    chat = target.chat,
                                    name = target.name,
                                    isDirect = target.isDirect,
                                    onBack = null,
                                    onOpenThread = { thread = it },
                                )
                            } else {
                                TimelineScreen(
                                    chat = target.chat,
                                    name = target.name,
                                    isDirect = false,
                                    onBack = { thread = null },
                                    threadRoot = root,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
