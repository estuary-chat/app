package chat.estuary.calls

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.estuary.core.ChatRef
import chat.estuary.core.NetworkKind
import chat.estuary.platform.epochMillis
import chat.estuary.resources.*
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
 * A call: its name and how it goes, a tile per device in it, and the controls. [small]: only the
 * most relevant tile (a picture-in-picture window). [onCamera] and [onShareScreen] turn the
 * camera and screen sharing on or off (each app asks for permission its own way).
 */
@Composable
fun CallScreen(
    state: CallState,
    controls: CallControls,
    small: Boolean,
    onShareScreen: (Boolean) -> Unit,
    onCamera: (Boolean) -> Unit,
) {
    val remote = state.tiles.filter { !it.isOwn }
    val own = state.tiles.firstOrNull { it.isOwn }
    if (small) {
        // Only the most relevant person: whoever speaks, else who shows video, else the first
        // other one, else us.
        val shown = remote.firstOrNull { it.speaking } ?: remote.firstOrNull { it.video != null } ?: remote.firstOrNull() ?: own
        if (shown != null) Tile(shown, state, controls, Modifier.fillMaxSize())
        return
    }
    var people by remember { mutableStateOf(false) }
    if (people && state.group) ParticipantsSheet(state, controls, onDismiss = { people = false })
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Header(state) {
            if (state.group) GroupActions(state, controls, onPeople = { people = true })
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(8.dp)) {
            // Tiles follow the space's shape: tall on a phone, wide in a desktop window.
            val wide = maxWidth > maxHeight
            val tileShape = if (wide) 4f / 3f else 3f / 4f
            when {
                remote.isEmpty() && own != null -> Tile(own, state, controls, Modifier.fillMaxSize())
                remote.size == 1 -> {
                    Tile(remote.single(), state, controls, Modifier.fillMaxSize())
                    if (own != null) {
                        Tile(
                            own,
                            state,
                            controls,
                            Modifier
                                .align(Alignment.BottomEnd)
                                .padding(12.dp)
                                .width(if (wide) 200.dp else 110.dp)
                                .aspectRatio(tileShape),
                        )
                    }
                }
                else -> LazyVerticalGrid(
                    // Two columns on a phone, more as the window widens.
                    columns = GridCells.Adaptive(minSize = if (wide) 240.dp else 150.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(state.tiles, key = { it.id }) { tile ->
                        Tile(tile, state, controls, Modifier.fillMaxWidth().aspectRatio(tileShape))
                    }
                }
            }
        }
        Controls(state, controls, onShareScreen, onCamera)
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
private fun Tile(tile: CallTile, state: CallState, controls: CallControls, modifier: Modifier) {
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .then(if (tile.speaking) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, shape) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        val video = tile.video
        if (video != null) {
            controls.Video(video, mirror = tile.mirror, modifier = Modifier.fillMaxSize())
        } else {
            InitialsAvatar(
                name = tile.name,
                id = tile.id.substringBeforeLast(':'),
                size = 88.dp,
                network = state.chat.network,
                avatarUrl = tile.avatarUrl,
                accountId = state.chat.accountId,
                // Someone still being rung shows faded.
                modifier = if (tile.ringing) Modifier.alpha(0.5f) else Modifier,
            )
        }
        TileMarks(tile, Modifier.align(Alignment.TopEnd).padding(8.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(8.dp)
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                .padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            // Over a camera picture too: light on a dark scrim, whatever the theme.
            if (!tile.micOn) {
                Icon(painterResource(Res.drawable.ic_mic_off), stringResource(Res.string.call_muted), Modifier.size(14.dp), tint = Color.White)
                Spacer(Modifier.width(4.dp))
            }
            val label = if (tile.isOwn) stringResource(Res.string.call_you) else tile.name
            Text(
                if (tile.ringing) stringResource(Res.string.call_participant_ringing_tile, label) else label,
                style = MaterialTheme.typography.labelMedium,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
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
