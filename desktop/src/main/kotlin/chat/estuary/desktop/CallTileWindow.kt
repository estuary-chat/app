package chat.estuary.desktop

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.rememberWindowState
import chat.estuary.app.LocalApp
import chat.estuary.calls.CallState
import chat.estuary.calls.CallTileAlone
import chat.estuary.calls.CallTileButton
import chat.estuary.resources.Res
import chat.estuary.resources.call_exit_full_screen
import chat.estuary.resources.call_full_screen
import chat.estuary.resources.call_keep_on_top
import chat.estuary.resources.call_you
import chat.estuary.resources.ic_fullscreen
import chat.estuary.resources.ic_fullscreen_exit
import chat.estuary.resources.ic_pin
import chat.estuary.ui.theme.EstuaryTheme
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * One tile of the call ([tileId]) in a window of its own (a tile's menu, "Open in new window"),
 * titled with their name: resizable, kept over other windows if the user wants (its pin button),
 * full screen with a double-click or F11 (Escape leaves). Closing it ([onClose]) puts the tile
 * back in the call window; it closes by itself when they leave or the call ends (nothing to show).
 */
@Composable
internal fun CallTileWindow(app: DesktopApp, state: CallState, tileId: String, icon: Painter, onClose: () -> Unit) {
    val tile = state.tiles.firstOrNull { it.id == tileId } ?: return
    var onTop by remember { mutableStateOf(false) }
    val windowState = rememberWindowState(size = DpSize(480.dp, 360.dp))
    val fullScreen = windowState.placement == WindowPlacement.Fullscreen
    val setFullScreen = { on: Boolean -> windowState.placement = if (on) WindowPlacement.Fullscreen else WindowPlacement.Floating }
    Window(
        onCloseRequest = onClose,
        state = windowState,
        title = if (tile.isOwn) stringResource(Res.string.call_you) else tile.name,
        icon = icon,
        alwaysOnTop = onTop,
        onPreviewKeyEvent = { event ->
            val placement = windowState.placement
            when {
                event.type != KeyEventType.KeyDown -> false
                event.key == Key.F11 -> {
                    setFullScreen(placement != WindowPlacement.Fullscreen)
                    true
                }
                event.key == Key.Escape && placement == WindowPlacement.Fullscreen -> {
                    setFullScreen(false)
                    true
                }
                else -> false
            }
        },
    ) {
        window.minimumSize = java.awt.Dimension(200, 150)
        CompositionLocalProvider(LocalApp provides app) {
            EstuaryTheme {
                WindowFrameColors()
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface, contentColor = MaterialTheme.colorScheme.onSurface) {
                    CallTileAlone(state, tile, app.calls, onDoubleClick = { setFullScreen(!fullScreen) }) {
                        CallTileButton(
                            painterResource(Res.drawable.ic_pin),
                            stringResource(Res.string.call_keep_on_top),
                            onClick = { onTop = !onTop },
                            selected = onTop,
                        )
                        CallTileButton(
                            painterResource(if (fullScreen) Res.drawable.ic_fullscreen_exit else Res.drawable.ic_fullscreen),
                            stringResource(if (fullScreen) Res.string.call_exit_full_screen else Res.string.call_full_screen),
                            onClick = { setFullScreen(!fullScreen) },
                        )
                    }
                }
            }
        }
    }
}
