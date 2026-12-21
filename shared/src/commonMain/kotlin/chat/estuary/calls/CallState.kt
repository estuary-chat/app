package chat.estuary.calls

import chat.estuary.core.ChatRef
import chat.estuary.core.WhatsAppCallParticipant

/** Video a call tile shows (a camera or a shared screen), drawn by [CallControls.Video]. */
interface CallVideo

/** Where a call's sound plays. */
data class CallAudioDevice(
    /** Tells devices of the same [kind] apart. */
    val id: String,
    val name: String,
    val kind: Kind,
) {
    enum class Kind { Speaker, Earpiece, Wired, Bluetooth, Other }
}

/** One tile of the call screen: a device in the call. */
data class CallTile(
    /** `@user:server:DEVICE`. */
    val id: String,
    val name: String,
    val avatarUrl: String?,
    val isOwn: Boolean,
    val speaking: Boolean,
    val micOn: Boolean,
    /** Its shared screen, else its camera, while on and received. */
    val video: CallVideo?,
    /** [video] is a shared screen (shown whole, never mirrored). */
    val screen: Boolean,
    /** [video] shows mirrored: our own camera (the front one, in WhatsApp calls). */
    val mirror: Boolean = isOwn && !screen,
    /** WhatsApp group calls: their hand is raised. */
    val handRaised: Boolean = false,
    /** WhatsApp group calls: being rung, not in the call yet. */
    val ringing: Boolean = false,
    /** WhatsApp group calls: the emoji they just reacted with. */
    val reaction: String? = null,
)

/** Where a call is. */
sealed interface CallPhase {
    data object Connecting : CallPhase

    /** In the call; nobody else is in it yet (it rings for the others in a direct chat). */
    data object Waiting : CallPhase

    data object Connected : CallPhase

    /** Over; [message] says why when it wasn't the user hanging up. */
    data class Ended(val message: String?) : CallPhase
}

/** What the call screen shows. */
data class CallState(
    val chat: ChatRef,
    val name: String,
    val isDirect: Boolean,
    val phase: CallPhase,
    val micOn: Boolean,
    val cameraOn: Boolean,
    /** This device shares its screen. */
    val sharingScreen: Boolean,
    val tiles: List<CallTile>,
    val audioDevices: List<CallAudioDevice>,
    val audioDevice: CallAudioDevice?,
    /** When someone else first joined (Unix ms), for the call's length. */
    val connectedAtMs: Long?,
    val encrypted: Boolean,
    /** The camera and screen sharing can be used. */
    val canVideo: Boolean = true,
    /** With [canVideo]: there's another camera to switch to. */
    val canFlipCamera: Boolean = true,
    /** With [canVideo]: the screen can be shared. */
    val canShareScreen: Boolean = true,
    /** A WhatsApp group call: everyone else is in [participants]; hands and reactions. */
    val group: Boolean = false,
    /** WhatsApp group calls: everyone else, in the call or not. */
    val participants: List<WhatsAppCallParticipant> = emptyList(),
    /** WhatsApp group calls: the user's hand is raised. */
    val handRaised: Boolean = false,
    /** WhatsApp calls with one person: they muted their microphone. */
    val peerMuted: Boolean = false,
    /** WhatsApp calls: the others' sound stopped coming through. */
    val poorConnection: Boolean = false,
) {
    /** Video from any side (a camera or a shared screen): leaving the screen shows it small. */
    val hasVideo: Boolean get() = cameraOn || sharingScreen || tiles.any { it.video != null }
}
