package chat.estuary.ui.timeline

import chat.estuary.app.LocalApp
import chat.estuary.app.AppServices
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import chat.estuary.resources.*
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.compose.resources.painterResource
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.estuary.core.ChatRef
import chat.estuary.core.NetworkKind
import chat.estuary.core.callStateFlow
import chat.estuary.prefs.WhatsAppCallOption
import chat.estuary.ui.settings.whatsAppCallOptionLabel
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/**
 * The chat's call button, in its top bar: "Join" while a Matrix call is going on in it; else a
 * call button that asks voice or video in direct chats called in Estuary (and WhatsApp groups),
 * and calls at once otherwise (WhatsApp calls handed over: straight to the WhatsApp or phone app).
 */
@Composable
fun CallButton(chat: ChatRef, name: String, isDirect: Boolean) {
    val app = LocalApp.current
    // Read so the button follows the Matrix calls switch.
    val prefs by app.prefs.prefs.collectAsStateWithLifecycle()
    if (!app.calls.canCall(chat, isDirect)) return
    val ongoing = rememberOngoingCall(chat)
    var menu by remember { mutableStateOf(false) }
    val start = { video: Boolean -> app.calls.start(chat, name, isDirect, video) }
    if (ongoing) {
        // Joins with the camera off; it can be turned on in the call.
        FilledTonalButton(
            onClick = { start(false) },
            contentPadding = PaddingValues(horizontal = 12.dp),
            colors = ButtonDefaults.filledTonalButtonColors(),
        ) {
            Icon(painterResource(Res.drawable.ic_call), contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(Res.string.call_join))
        }
        return
    }
    if (chat.network == NetworkKind.WHATS_APP) {
        WhatsAppCallButton(app, chat, name, isDirect, prefs.whatsAppCallOptions)
        return
    }
    // Matrix: voice or video in direct chats (where video can be had); a room's call starts with
    // the camera off.
    val choose = isDirect && app.calls.canVideo
    Box {
        IconButton(onClick = { if (choose) menu = true else start(false) }) {
            Icon(painterResource(Res.drawable.ic_call), stringResource(Res.string.call_action))
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(Res.string.call_voice)) },
                leadingIcon = { Icon(painterResource(Res.drawable.ic_call), contentDescription = null) },
                onClick = {
                    menu = false
                    start(false)
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(Res.string.call_video)) },
                leadingIcon = { Icon(painterResource(Res.drawable.ic_videocam), contentDescription = null) },
                onClick = {
                    menu = false
                    start(true)
                },
            )
        }
    }
}

/**
 * A WhatsApp chat's call button: the user's one way to call at once, or a menu of the ways they
 * picked (Settings › Calls). A group is never called by phone.
 */
@Composable
private fun WhatsAppCallButton(
    app: AppServices,
    chat: ChatRef,
    name: String,
    isDirect: Boolean,
    options: Set<WhatsAppCallOption>,
) {
    // The user's picks this app can do; else what it can do (picks made for another device).
    val possible = WhatsAppCallOption.entries.filter { it in app.calls.whatsAppOptions && (isDirect || it != WhatsAppCallOption.Phone) }
    val offered = possible.filter { it in options }.ifEmpty { possible }
    if (offered.isEmpty()) return
    val call = { option: WhatsAppCallOption -> app.calls.startWhatsApp(chat, name, isDirect, option) }
    var menu by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { if (offered.size == 1) call(offered.single()) else menu = true }) {
            val only = offered.singleOrNull()
            Icon(
                painterResource(if (only == WhatsAppCallOption.Video) Res.drawable.ic_videocam else Res.drawable.ic_call),
                stringResource(only?.let(::whatsAppCallOptionLabel) ?: Res.string.call_action),
            )
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            offered.forEach { option ->
                DropdownMenuItem(
                    text = { Text(stringResource(whatsAppCallOptionLabel(option))) },
                    leadingIcon = {
                        Icon(
                            painterResource(
                                when (option) {
                                    WhatsAppCallOption.Voice -> Res.drawable.ic_call
                                    WhatsAppCallOption.Video -> Res.drawable.ic_videocam
                                    WhatsAppCallOption.WhatsApp -> Res.drawable.ic_network_whatsapp
                                    WhatsAppCallOption.Phone -> Res.drawable.ic_dialpad
                                },
                            ),
                            contentDescription = null,
                            modifier = Modifier.size(24.dp),
                        )
                    },
                    onClick = {
                        menu = false
                        call(option)
                    },
                )
            }
        }
    }
}

/** Whether a call is going on in [chat] (Matrix rooms; always `false` for WhatsApp). */
@Composable
fun rememberOngoingCall(chat: ChatRef): Boolean {
    if (chat.network != NetworkKind.MATRIX) return false
    val app = LocalApp.current
    val flow = remember(chat) {
        flow { emitAll(app.core.get().callStateFlow(chat)) }.catch { emit(false) }
    }
    val ongoing by flow.collectAsStateWithLifecycle(initialValue = false)
    return ongoing
}
