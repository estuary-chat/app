package chat.estuary.calls

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.plus
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.estuary.app.LocalApp
import chat.estuary.core.ChatRef
import chat.estuary.core.NetworkKind
import chat.estuary.platform.epochMillis
import chat.estuary.prefs.CallLayoutMode
import chat.estuary.resources.*
import chat.estuary.ui.common.AppBackHandler
import chat.estuary.ui.common.InitialsAvatar
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/** A call ringing: who calls ([name], [chat]), how ([subtitle]), and answering or declining. */
@Composable
fun IncomingCallScreen(chat: ChatRef, name: String, subtitle: String, onAnswer: () -> Unit, onDecline: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
    ) {
        Spacer(Modifier.height(64.dp))
        InitialsAvatar(
            name = name,
            id = chat.id,
            size = 112.dp,
            network = chat.network,
            // WhatsApp people's pictures are named by their id.
            avatarUrl = chat.id.takeIf { chat.network == NetworkKind.WHATS_APP },
            accountId = chat.accountId,
        )
        Spacer(Modifier.height(20.dp))
        Text(name, style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
        Text(
            subtitle,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.weight(1f))
        Row(horizontalArrangement = Arrangement.SpaceEvenly, modifier = Modifier.fillMaxWidth().padding(bottom = 32.dp)) {
            RoundButton(
                Res.drawable.ic_call_end,
                stringResource(Res.string.call_decline),
                MaterialTheme.colorScheme.error,
                onDecline,
                tint = MaterialTheme.colorScheme.onError,
            )
            // Answering stays green, as on every phone.
            RoundButton(Res.drawable.ic_call, stringResource(Res.string.call_answer), ANSWER_GREEN, onAnswer, tint = Color.White)
        }
    }
}

/**
 * A call: its name and how it goes, its tiles (a tile per device in it) and the controls.
 * [small]: only the most relevant tile (a picture-in-picture window): the pinned one, else whoever
 * speaks or shows video. [onCamera] and [onShareScreen] turn the camera and screen sharing on or
 * off (each app asks for permission its own way).
 *
 * The tiles follow the user's layout (Auto, Spotlight or Grid, a preference) and their
 * [arrangement] of this call: someone pinned large (the others in a strip) or alone in full view,
 * the grid's order, our own small tile moved to another corner or hidden. [window]: the desktop's
 * call window, which can go full screen and open tiles in windows of their own.
 */
@Composable
fun CallScreen(
    state: CallState,
    controls: CallControls,
    small: Boolean,
    onShareScreen: (Boolean) -> Unit,
    onCamera: (Boolean) -> Unit,
    arrangement: CallArrangement = rememberCallArrangement(),
    window: CallWindowing? = null,
) {
    val app = LocalApp.current
    val ids = remember(state.tiles) { state.tiles.map { it.id } }
    // A pin or window of someone who left goes with them.
    LaunchedEffect(ids) { arrangement.forgetGone(ids) }
    // Who the large view follows with nobody pinned; worked out as the tiles change.
    val spotlight = remember(state.tiles) { arrangement.followSpotlight(state.tiles) }
    if (small) {
        val shown = pictureInPictureTile(state.tiles, arrangement.pinned)
        if (shown != null) TileView(shown, state, controls, Modifier.fillMaxSize())
        return
    }
    val prefs by app.prefs.prefs.collectAsState()
    var people by remember { mutableStateOf(false) }
    if (people && state.group) ParticipantsSheet(state, controls, onDismiss = { people = false })
    val tiles = remember(state.tiles, arrangement.order, arrangement.popOuts) {
        orderTiles(state.tiles.filter { it.id !in arrangement.popOuts }, arrangement.order)
    }
    val plan = planLayout(tiles, prefs.callLayout, arrangement.pinned, spotlight, arrangement.selfHidden, arrangement.fullView)
    val host = TileHost(state, controls, arrangement, canPopOut = window != null, mouse = app.platform.mouseAndKeyboard)
    val stage = plan.stage
    if (plan.fullView && stage != null) {
        FullView(stage, host, window, onShareScreen, onCamera)
        return
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Header(state) {
            if (state.tiles.any { !it.isOwn }) LayoutButton(prefs.callLayout, arrangement)
            if (window != null) FullScreenButton(window)
            if (state.group) GroupActions(state, controls, onPeople = { people = true })
        }
        Box(Modifier.weight(1f).fillMaxWidth().padding(8.dp)) {
            if (stage != null) {
                StageLayout(plan, host, Modifier.fillMaxSize())
            } else {
                TileGrid(plan.others, host, Modifier.fillMaxSize())
                if (plan.selfHidden) ShowSelfButton(arrangement)
            }
        }
        Controls(state, controls, onShareScreen, onCamera)
    }
}

/**
 * Only [stage], filling the screen; the header and controls show over it while the user moves the
 * mouse or touches the screen, and hide a few seconds after. Back, Escape (the desktop) or a
 * double-click leaves it.
 */
@Composable
private fun FullView(
    stage: CallTile,
    host: TileHost,
    window: CallWindowing?,
    onShareScreen: (Boolean) -> Unit,
    onCamera: (Boolean) -> Unit,
) {
    val arrangement = host.arrangement
    AppBackHandler { arrangement.leaveFullView() }
    var shown by remember { mutableStateOf(true) }
    var poked by remember { mutableIntStateOf(0) }
    // Kept while a control has the keyboard's focus.
    var focusInside by remember { mutableStateOf(false) }
    LaunchedEffect(poked, focusInside) {
        shown = true
        if (!focusInside) {
            delay(3_000)
            shown = false
        }
    }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.type == PointerEventType.Move || event.type == PointerEventType.Press) poked++
                    }
                }
            }
            .onPreviewKeyEvent {
                poked++
                false
            },
    ) {
        CallTileBox(
            stage,
            host,
            TilePlace.Stage,
            Modifier.fillMaxSize(),
            shape = RectangleShape,
            onDoubleClick = { arrangement.leaveFullView() },
            buttons = false,
        )
        val bar = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)
        AnimatedVisibility(shown, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.TopCenter)) {
            Box(Modifier.fillMaxWidth().background(bar).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
                Header(host.state) {
                    IconButton(onClick = { arrangement.leaveFullView() }) {
                        Icon(painterResource(Res.drawable.ic_fullscreen_exit), stringResource(Res.string.call_exit_full_view))
                    }
                    if (window != null) FullScreenButton(window)
                }
            }
        }
        AnimatedVisibility(shown, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.BottomCenter)) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .background(bar)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                    .onFocusChanged { focusInside = it.hasFocus },
            ) {
                Controls(host.state, host.controls, onShareScreen, onCamera)
            }
        }
    }
}

/** The layout chooser (Auto, Spotlight, Grid; remembered), with undoing the user's arrangement. */
@Composable
private fun LayoutButton(layout: CallLayoutMode, arrangement: CallArrangement) {
    val app = LocalApp.current
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(painterResource(Res.drawable.ic_grid_view), stringResource(Res.string.call_layout))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            listOf(
                CallLayoutMode.Auto to Res.string.call_layout_auto,
                CallLayoutMode.Spotlight to Res.string.call_layout_spotlight,
                CallLayoutMode.Grid to Res.string.call_layout_grid,
            ).forEach { (mode, label) ->
                DropdownMenuItem(
                    text = { Text(stringResource(label)) },
                    trailingIcon = if (mode == layout) ({ Icon(Icons.Default.Check, null) }) else null,
                    modifier = Modifier.semantics { selected = mode == layout },
                    onClick = {
                        open = false
                        // A layout chosen shows as chosen: a pin would hide it.
                        arrangement.pin(null)
                        app.prefs.update { it.copy(callLayout = mode) }
                    },
                )
            }
            val pinned = arrangement.pinned
            if (pinned != null || arrangement.selfHidden || arrangement.order.isNotEmpty()) HorizontalDivider()
            if (pinned != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(Res.string.call_unpin)) },
                    leadingIcon = { Icon(painterResource(Res.drawable.ic_pin), null) },
                    onClick = {
                        open = false
                        arrangement.pin(null)
                    },
                )
            }
            if (arrangement.selfHidden) {
                DropdownMenuItem(
                    text = { Text(stringResource(Res.string.call_show_self)) },
                    leadingIcon = { Icon(Icons.Default.Person, null) },
                    onClick = {
                        open = false
                        arrangement.selfHidden = false
                    },
                )
            }
            if (arrangement.order.isNotEmpty()) {
                DropdownMenuItem(
                    text = { Text(stringResource(Res.string.call_layout_reset_order)) },
                    leadingIcon = { Icon(Icons.Default.Refresh, null) },
                    onClick = {
                        open = false
                        arrangement.resetOrder()
                    },
                )
            }
        }
    }
}

/** The desktop's call window, full screen or back. */
@Composable
private fun FullScreenButton(window: CallWindowing) {
    val on = window.fullScreen
    IconButton(onClick = { window.setFullScreen(!on) }) {
        Icon(
            painterResource(if (on) Res.drawable.ic_fullscreen_exit else Res.drawable.ic_fullscreen),
            stringResource(if (on) Res.string.call_exit_full_screen else Res.string.call_full_screen),
        )
    }
}

/** The call's name and how it goes; [actions] at its end (a group call's). */
@Composable
private fun Header(state: CallState, actions: @Composable () -> Unit = {}) {
    var now by remember { mutableLongStateOf(epochMillis()) }
    LaunchedEffect(state.connectedAtMs) {
        while (state.connectedAtMs != null) {
            now = epochMillis()
            delay(1000)
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(end = 8.dp)) {
        HeaderText(state, now, Modifier.weight(1f))
        actions()
    }
}

@Composable
private fun HeaderText(state: CallState, now: Long, modifier: Modifier) {
    Column(modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
        Text(state.name, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val status = when (val phase = state.phase) {
            CallPhase.Connecting -> stringResource(Res.string.call_connecting)
            CallPhase.Waiting -> stringResource(if (state.isDirect) Res.string.call_ringing else Res.string.call_waiting)
            CallPhase.Connected -> state.connectedAtMs?.let { callDuration(now - it) } ?: ""
            // Why, when it says (desktop shows it here; Android also as a toast).
            is CallPhase.Ended -> phase.message ?: stringResource(Res.string.call_ended)
        }
        // Whether it's encrypted is known once joined.
        val lock = when {
            state.phase == CallPhase.Connecting -> null
            state.encrypted -> stringResource(Res.string.call_encrypted)
            else -> stringResource(Res.string.call_not_encrypted)
        }
        val poor = stringResource(Res.string.call_poor_connection).takeIf {
            state.poorConnection && state.phase == CallPhase.Connected
        }
        Text(
            listOfNotNull(status.takeIf { it.isNotEmpty() }, poor ?: lock).joinToString(" · "),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** [ms] as `m:ss`, or `h:mm:ss` from an hour. */
internal fun callDuration(ms: Long): String {
    val seconds = (ms / 1000).coerceAtLeast(0)
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    fun two(n: Long) = n.toString().padStart(2, '0')
    return if (h > 0) "$h:${two(m)}:${two(s)}" else "$m:${two(s)}"
}

@Composable
private fun Controls(state: CallState, controls: CallControls, onShareScreen: (Boolean) -> Unit, onCamera: (Boolean) -> Unit) {
    Row(
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
    ) {
        // A control in its usual state, and one switched to stand out (muted, camera off,
        // sharing the screen).
        val colors = MaterialTheme.colorScheme
        val normal = colors.surfaceContainerHighest
        val marked = colors.inverseSurface
        RoundButton(
            if (state.micOn) Res.drawable.ic_mic else Res.drawable.ic_mic_off,
            stringResource(if (state.micOn) Res.string.call_mute else Res.string.call_unmute),
            if (state.micOn) normal else marked,
            { controls.setMicrophone(!state.micOn) },
            tint = if (state.micOn) colors.onSurface else colors.inverseOnSurface,
        )
        if (state.canVideo) {
            RoundButton(
                if (state.cameraOn) Res.drawable.ic_videocam else Res.drawable.ic_videocam_off,
                stringResource(if (state.cameraOn) Res.string.call_camera_off else Res.string.call_camera_on),
                if (state.cameraOn) normal else marked,
                { onCamera(!state.cameraOn) },
                tint = if (state.cameraOn) colors.onSurface else colors.inverseOnSurface,
            )
            if (state.cameraOn && state.canFlipCamera) {
                RoundButton(Res.drawable.ic_flip_camera, stringResource(Res.string.call_flip_camera), normal, { controls.flipCamera() }, tint = colors.onSurface)
            }
            if (state.canShareScreen) {
                RoundButton(
                    if (state.sharingScreen) Res.drawable.ic_stop_screen_share else Res.drawable.ic_screen_share,
                    stringResource(if (state.sharingScreen) Res.string.call_stop_sharing else Res.string.call_share_screen),
                    if (state.sharingScreen) marked else normal,
                    { onShareScreen(!state.sharingScreen) },
                    tint = if (state.sharingScreen) colors.inverseOnSurface else colors.onSurface,
                )
            }
        }
        // Only with a choice to make.
        if (state.audioDevices.size > 1) AudioButton(state, controls)
        RoundButton(
            Res.drawable.ic_call_end,
            stringResource(Res.string.call_hang_up),
            colors.error,
            { controls.hangUp() },
            tint = colors.onError,
        )
    }
}

@Composable
private fun AudioButton(state: CallState, controls: CallControls) {
    var open by remember { mutableStateOf(false) }
    val selected = state.audioDevice
    Box {
        RoundButton(
            // Loud (a speaker, or a computer's outputs, named) or held to the ear.
            if (selected?.kind == CallAudioDevice.Kind.Speaker || selected?.kind == CallAudioDevice.Kind.Other ||
                (selected == null && state.audioDevices.all { it.kind == CallAudioDevice.Kind.Other })
            ) {
                Res.drawable.ic_volume_up
            } else {
                Res.drawable.ic_hearing
            },
            stringResource(Res.string.call_audio_output),
            MaterialTheme.colorScheme.surfaceContainerHighest,
            { open = true },
            tint = MaterialTheme.colorScheme.onSurface,
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            state.audioDevices.forEach { device ->
                DropdownMenuItem(
                    text = {
                        Text(
                            when (device.kind) {
                                CallAudioDevice.Kind.Speaker -> stringResource(Res.string.call_audio_speaker)
                                CallAudioDevice.Kind.Earpiece -> stringResource(Res.string.call_audio_earpiece)
                                CallAudioDevice.Kind.Wired -> stringResource(Res.string.call_audio_wired)
                                else -> device.name
                            } + if (device == selected) " ✓" else "",
                        )
                    },
                    onClick = {
                        open = false
                        controls.selectAudio(device)
                    },
                )
            }
        }
    }
}

/** The answer button's green (every phone's), the one colour not from the app's theme. */
private val ANSWER_GREEN = Color(0xFF1E8E3E)

@Composable
private fun RoundButton(icon: DrawableResource, label: String, background: Color, onClick: () -> Unit, tint: Color) {
    FilledIconButton(
        onClick = onClick,
        shape = CircleShape,
        colors = IconButtonDefaults.filledIconButtonColors(containerColor = background, contentColor = tint),
        modifier = Modifier.size(54.dp),
    ) {
        Icon(painterResource(icon), contentDescription = label, modifier = Modifier.size(24.dp))
    }
}
