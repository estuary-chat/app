package chat.estuary.calls

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.widget.Toast
import androidx.core.content.ContextCompat
import chat.estuary.EstuaryApplication
import chat.estuary.R
import chat.estuary.core.CallConnection
import chat.estuary.core.CallParticipant
import chat.estuary.core.ChatRef
import chat.estuary.core.MatrixCall
import chat.estuary.core.MatrixCallListener
import chat.estuary.core.NetworkKind
import chat.estuary.core.CoreState
import chat.estuary.core.WhatsAppCall
import chat.estuary.core.WhatsAppCallEnd
import chat.estuary.core.WhatsAppCallListener
import chat.estuary.core.WhatsAppCallParticipant
import chat.estuary.resources.Res
import chat.estuary.resources.call_no_answer
import chat.estuary.resources.call_wa_connection_lost
import chat.estuary.resources.call_wa_declined
import chat.estuary.resources.call_wa_ringing_person
import chat.estuary.resources.call_wa_unsupported
import chat.estuary.resources.call_wa_video_refused
import org.jetbrains.compose.resources.getString
import chat.estuary.core.WhatsAppCallState
import chat.estuary.core.WhatsAppParticipantState
import chat.estuary.core.userMessage
import com.twilio.audioswitch.AudioDevice
import com.twilio.audioswitch.AudioSwitch
import io.livekit.android.ConnectOptions
import io.livekit.android.LiveKit
import io.livekit.android.RoomOptions
import io.livekit.android.e2ee.BaseKeyProvider
import io.livekit.android.e2ee.E2EEOptions
import io.livekit.android.events.RoomEvent
import io.livekit.android.renderer.TextureViewRenderer
import io.livekit.android.room.Room
import io.livekit.android.room.participant.Participant
import io.livekit.android.room.track.CameraPosition
import io.livekit.android.room.track.LocalVideoTrack
import io.livekit.android.room.track.Track
import io.livekit.android.room.track.VideoTrack
import io.livekit.android.room.track.screencapture.ScreenCaptureParams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import livekit.org.webrtc.FrameCryptorKeyDerivationAlgorithm
import livekit.org.webrtc.PeerConnection
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * The call Estuary is in (one at a time). Lives apart from the call screen, so the call goes on
 * in picture-in-picture and with the screen recreated.
 *
 * A Matrix call joins the room's MatrixRTC call through the core, then plays its media with
 * LiveKit, end-to-end encrypted with each device's own key in encrypted rooms. A WhatsApp call
 * (with one person or a group, voice or video) has its signalling and encryption in the core, its
 * sound in [WhatsAppAudio] and its pictures in [WhatsAppVideo]; AudioSwitch picks the earpiece,
 * speaker or headset (the speaker once there's video). A WhatsApp group call shows a tile for us
 * and for everyone in it or being rung, from the participants the core reports.
 *
 * Media servers: only the LiveKit server the call uses (the homeserver's, or the oldest
 * member's) and the homeserver's TURN servers. LiveKit's own fallback (Google's STUN servers)
 * and STUN servers a LiveKit server names are never used: the connection is given the
 * homeserver's TURN servers and the LiveKit server itself instead.
 */
object ActiveCall {

    /** In a direct chat, a call nobody joins ends after this. */
    private const val RING_TIMEOUT_MS = 40_000L

    private val _state = MutableStateFlow<CallState?>(null)

    /** The call, or `null` when there's none. */
    val state: StateFlow<CallState?> = _state.asStateFlow()

    private var scope: CoroutineScope? = null
    private var room: Room? = null
    private var call: MatrixCall? = null
    /** Read by the microphone's thread. */
    @Volatile
    private var whatsApp: WhatsAppCall? = null
    private var whatsAppAudio: WhatsAppAudio? = null

    /** Read by the views' threads. */
    @Volatile
    private var whatsAppVideo: WhatsAppVideo? = null
    private var audioSwitch: AudioSwitch? = null

    /** The user picked the sound output (it then stays, video or not). */
    private var audioChosen = false

    /** When the other side said their camera went off ([SystemClock.elapsedRealtime]). */
    private var peerVideoOffMs = 0L
    private val members = ConcurrentHashMap<String, CallParticipant>()

    /** WhatsApp group calls: when each person said their camera went off, by key. */
    private val groupVideoOffMs = HashMap<String, Long>()

    /** WhatsApp group calls: recent reactions (emoji, shown until), by key ([OWN_TILE]: ours). */
    private val reactions = HashMap<String, Pair<String, Long>>()

    /** WhatsApp group calls: the user's own name, for their tile. */
    private var ownName: String? = null

    /** Our own tile's id in a WhatsApp group call. */
    private const val OWN_TILE = "own"

    /** A reaction shows this long. */
    private const val REACTION_MS = 4_000L

    /**
     * Joins the call in [chat] (starting it if needed), unless already in it. For WhatsApp,
     * [answer] is the ringing call to answer (else the person is called).
     */
    fun start(app: EstuaryApplication, chat: ChatRef, name: String, isDirect: Boolean, video: Boolean, answer: String? = null) {
        val current = _state.value
        if (current != null && current.chat == chat && current.phase !is CallPhase.Ended) return
        if (current != null) hangUp(app)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        this.scope = scope
        members.clear()
        groupVideoOffMs.clear()
        reactions.clear()
        audioChosen = false
        peerVideoOffMs = 0L
        val isWhatsApp = chat.network == NetworkKind.WHATS_APP
        _state.value = CallState(
            chat = chat,
            name = name,
            isDirect = isDirect,
            phase = CallPhase.Connecting,
            micOn = true,
            cameraOn = video,
            sharingScreen = false,
            // A WhatsApp call shows the other person (and the camera once it's on); a group call
            // its group until the participants are known.
            tiles = if (isWhatsApp) listOf(personTile(chat, name)) else emptyList(),
            audioDevices = emptyList(),
            audioDevice = null,
            connectedAtMs = null,
            // WhatsApp calls are always end-to-end encrypted.
            encrypted = isWhatsApp,
        )
        OngoingCall.started(chat)
        scope.launch {
            try {
                if (isWhatsApp) joinWhatsApp(app, scope, chat, name, answer, video) else join(app, chat, video, isDirect)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Native media errors (LinkageError and the like) end the call, not the app.
                end(app, e.userMessage())
            }
        }
    }

    private suspend fun join(app: EstuaryApplication, chat: ChatRef, video: Boolean, isDirect: Boolean) {
        // Loads WebRTC's native library, which the key provider below needs (LiveKit.create
        // would load it too, but later).
        LiveKit.init(app)
        // Per-device keys (not one shared key), derived with HKDF as Element Call does.
        val keys = BaseKeyProvider(
            enableSharedKey = false,
            ratchetWindowSize = 0,
            keyRingSize = 256,
            keyDerivationAlgorithm = FrameCryptorKeyDerivationAlgorithm.HKDF,
        )
        val listener = object : MatrixCallListener {
            override fun onKey(participantId: String, index: UInt, key: ByteArray) {
                // Raw bytes (BaseKeyProvider.setKey would take them as text).
                keys.rtcKeyProvider.setKey(participantId, index.toInt(), key)
            }

            override fun onParticipants(participants: List<CallParticipant>) {
                members.clear()
                participants.forEach { members[it.participantId] = it }
                scope?.launch { refresh() }
            }
        }
        val joined = app.core.get().matrixJoinCall(chat, video, listener)
        call = joined
        val connection = joined.connection()
        val ownKey = connection.ownKey
        if (ownKey != null) keys.rtcKeyProvider.setKey(connection.participantId, 0, ownKey)
        val room = LiveKit.create(
            app,
            RoomOptions(
                adaptiveStream = true,
                dynacast = true,
                e2eeOptions = ownKey?.let { E2EEOptions(keyProvider = keys) },
            ),
        )
        this.room = room
        _state.update { it?.copy(encrypted = ownKey != null) }
        scope?.launch { room.events.events.collect { event -> onEvent(app, event) } }
        room.connect(connection.serverUrl, connection.token, ConnectOptions(rtcConfig = rtcConfig(connection)))
        // The token names this device; its key must be under the same name.
        val identity = room.localParticipant.identity?.value
        if (ownKey != null && identity != null && identity != connection.participantId) {
            keys.rtcKeyProvider.setKey(identity, 0, ownKey)
        }
        room.localParticipant.setMicrophoneEnabled(true)
        if (video && permitted(app, Manifest.permission.CAMERA)) room.localParticipant.setCameraEnabled(true)
        _state.update { it?.copy(phase = if (room.remoteParticipants.isEmpty()) CallPhase.Waiting else CallPhase.Connected) }
        CallService.start(app, _state.value?.name.orEmpty())
        refresh()
        if (isDirect) {
            scope?.launch {
                delay(RING_TIMEOUT_MS)
                if (_state.value?.phase == CallPhase.Waiting) end(app, getString(Res.string.call_no_answer))
            }
        }
    }

    private fun personTile(chat: ChatRef, name: String) = CallTile(
        id = chat.id,
        name = name,
        avatarUrl = chat.id,
        isOwn = false,
        speaking = false,
        micOn = true,
        video = null,
        screen = false,
    )

    /**
     * Calls the WhatsApp person of [chat], or answers their call [answer]; [video]: with the
     * camera on (it shows while it rings).
     */
    private suspend fun joinWhatsApp(
        app: EstuaryApplication,
        scope: CoroutineScope,
        chat: ChatRef,
        name: String,
        answer: String?,
        video: Boolean,
    ) {
        if (!WhatsAppAudio.available()) {
            end(app, app.getString(R.string.call_wa_no_codec))
            return
        }
        val audio = WhatsAppAudio { packet -> whatsApp?.sendAudio(packet) }
        // Loads WebRTC's native library (its video classes are used without LiveKit's room).
        LiveKit.init(app)
        val pictures = WhatsAppVideo(
            app,
            send = { data, timeUs -> whatsApp?.sendVideo(data, timeUs.toULong()) ?: true },
            askKeyframe = { whatsApp?.requestKeyframe() },
        )
        whatsAppVideo = pictures
        val listener = object : WhatsAppCallListener {
            override fun onState(state: WhatsAppCallState) {
                scope.launch { onWhatsAppState(app, state) }
            }

            override fun onAudio(packet: ByteArray) = audio.play(packet)

            override fun onVideo(data: ByteArray, keyframe: Boolean, rotation: UInt) =
                pictures.play(data, keyframe, rotation.toInt())

            override fun onKeyframeNeeded() = pictures.requestKeyframe()

            override fun onPeerVideo(on: Boolean) {
                scope.launch {
                    if (!on) peerVideoOffMs = SystemClock.elapsedRealtime()
                    refreshWhatsApp()
                }
            }

            override fun onPeerMuted(muted: Boolean) {
                scope.launch {
                    _state.update { it?.copy(peerMuted = muted) }
                    refreshWhatsApp()
                }
            }

            override fun onConnectionPoor(poor: Boolean) {
                scope.launch { _state.update { it?.copy(poorConnection = poor) } }
            }

            override fun onCameraRefused() {
                scope.launch {
                    val state = _state.value
                    if (state != null && (state.cameraOn || state.sharingScreen)) {
                        whatsAppVideo?.stopCamera()
                        whatsAppVideo?.stopScreen()
                        _state.update { it?.copy(cameraOn = false, sharingScreen = false) }
                        refreshWhatsApp()
                        Toast.makeText(app, getString(Res.string.call_wa_video_refused, name), Toast.LENGTH_LONG).show()
                    }
                }
            }

            override fun onGroupAudio(pcm: ByteArray) = audio.playMixed(pcm)

            override fun onParticipants(participants: List<WhatsAppCallParticipant>, videoCall: Boolean, handRaised: Boolean) {
                scope.launch { onGroupParticipants(participants, videoCall, handRaised) }
            }

            override fun onParticipantVideo(participant: String, data: ByteArray, keyframe: Boolean, rotation: UInt) =
                pictures.playFrom(participant, data, keyframe, rotation.toInt())

            override fun onReaction(participant: String, emoji: String?) {
                scope.launch {
                    if (emoji.isNullOrEmpty()) {
                        reactions.remove(participant)
                    } else {
                        reactions[participant] = emoji to SystemClock.elapsedRealtime() + REACTION_MS
                    }
                    refreshWhatsApp()
                }
            }
        }
        val camera = video && permitted(app, Manifest.permission.CAMERA) && pictures.startCamera()
        _state.update { it?.copy(cameraOn = camera) }
        refreshWhatsApp()
        val core = app.core.get()
        val link = callLinkOf(answer)
        val call = when {
            link != null -> core.whatsappJoinCallLink(chat.accountId, link, camera, listener)
            answer != null -> core.whatsappAnswerCall(chat, answer, camera, listener)
            else -> core.whatsappStartCall(chat, camera, listener)
        }
        if (_state.value?.chat != chat || _state.value?.phase is CallPhase.Ended) {
            call.hangUp()
            call.close()
            return
        }
        whatsApp = call
        whatsAppAudio = audio
        if (call.isGroup()) {
            // Everyone's sound comes mixed; the camera can be used once it's a video call.
            audio.group = true
            ownName = (app.core.state.value as? CoreState.Running)?.accounts
                ?.firstOrNull { it.id == chat.accountId }?.displayName
            // Until the participants say what kind of call it is: the kind asked for.
            _state.update { it?.copy(group = true, canVideo = if (it.participants.isEmpty()) video else it.canVideo) }
            refreshWhatsApp()
        }
        val switch = AudioSwitch(app)
        audioSwitch = switch
        switch.start { devices, selected ->
            _state.update { it?.copy(audioDevices = devices.map { d -> d.shared() }, audioDevice = selected?.shared()) }
        }
        switch.activate()
        audio.start()
        CallService.start(app, name)
        // The other side's camera shows once its pictures come, and goes when they stop.
        scope.launch {
            while (true) {
                delay(500)
                refreshWhatsApp()
            }
        }
    }

    /** The other side's pictures stopped this long ago: their tile shows them no more. */
    private const val REMOTE_VIDEO_GONE_MS = 3_000L

    /** A WhatsApp group call's participants changed (or it became a video call). */
    private fun onGroupParticipants(participants: List<WhatsAppCallParticipant>, videoCall: Boolean, handRaised: Boolean) {
        val before = _state.value?.participants.orEmpty().associateBy { it.key }
        val now = SystemClock.elapsedRealtime()
        participants.forEach { p -> if (before[p.key]?.video == true && !p.video) groupVideoOffMs[p.key] = now }
        // Pictures of people who left go with their decoders.
        whatsAppVideo?.retainPeople(participants.filter { it.state != WhatsAppParticipantState.AWAY }.map { it.key }.toSet())
        _state.update { it?.copy(group = true, participants = participants, handRaised = handRaised, canVideo = videoCall) }
        refreshWhatsApp()
    }

    /** Rebuilds a WhatsApp call's tiles: the other side (their camera while it sends), and our camera. */
    private fun refreshWhatsApp() {
        val pictures = whatsAppVideo ?: return
        val state = _state.value ?: return
        if (state.group) {
            refreshWhatsAppGroup(pictures, state)
            return
        }
        val last = pictures.lastRemoteFrameMs
        // Pictures still in flight when they turned it off don't count.
        val remoteOn = last > 0 && SystemClock.elapsedRealtime() - last < REMOTE_VIDEO_GONE_MS &&
            last > peerVideoOffMs + 1_000
        val tiles = buildList {
            add(
                personTile(state.chat, state.name).copy(
                    video = if (remoteOn) pictures.remote else null,
                    micOn = !state.peerMuted,
                ),
            )
            if (state.cameraOn) {
                add(
                    CallTile(
                        id = "own",
                        name = state.name,
                        avatarUrl = null,
                        isOwn = true,
                        speaking = false,
                        micOn = state.micOn,
                        video = pictures.local,
                        screen = false,
                        mirror = pictures.frontCamera,
                    ),
                )
            }
        }
        if (tiles != state.tiles) _state.update { it?.copy(tiles = tiles) }
        if (remoteOn || state.cameraOn) preferSpeaker()
    }

    /**
     * A WhatsApp group call's tiles: ours (with the camera while it's on), then everyone in the
     * call or being rung, with their camera or screen while it sends.
     */
    private fun refreshWhatsAppGroup(pictures: WhatsAppVideo, state: CallState) {
        val now = SystemClock.elapsedRealtime()
        reactions.entries.removeAll { it.value.second <= now }
        val tiles = buildList {
            add(
                CallTile(
                    id = OWN_TILE,
                    name = ownName ?: state.name,
                    avatarUrl = null,
                    isOwn = true,
                    speaking = false,
                    micOn = state.micOn,
                    video = if (state.cameraOn) pictures.local else null,
                    screen = false,
                    mirror = pictures.frontCamera,
                    handRaised = state.handRaised,
                    reaction = reactions[OWN_TILE]?.first,
                ),
            )
            state.participants.filter { it.state != WhatsAppParticipantState.AWAY }.forEach { person ->
                val last = pictures.lastFrameOf(person.key)
                // Pictures still in flight when they turned it off don't count.
                val on = last > 0 && now - last < REMOTE_VIDEO_GONE_MS && last > (groupVideoOffMs[person.key] ?: 0L) + 1_000
                add(
                    CallTile(
                        id = person.key,
                        name = person.name,
                        // WhatsApp people's pictures are named by their id.
                        avatarUrl = person.personId,
                        isOwn = false,
                        speaking = false,
                        micOn = !person.muted,
                        video = if (on) pictures.remoteOf(person.key) else null,
                        screen = on && person.screenSharing,
                        handRaised = person.handRaised,
                        ringing = person.state == WhatsAppParticipantState.RINGING,
                        reaction = reactions[person.key]?.first,
                    ),
                )
            }
        }
        if (tiles != state.tiles) _state.update { it?.copy(tiles = tiles) }
        if (state.cameraOn || tiles.any { !it.isOwn && it.video != null }) preferSpeaker()
    }

    /** With video, the sound comes from the speaker rather than the earpiece (unless the user chose). */
    private fun preferSpeaker() {
        val switch = audioSwitch ?: return
        if (audioChosen || switch.selectedAudioDevice !is AudioDevice.Earpiece) return
        val speaker = switch.availableAudioDevices.firstOrNull { it is AudioDevice.Speakerphone } ?: return
        switch.selectDevice(speaker)
        _state.update { it?.copy(audioDevice = switch.selectedAudioDevice?.shared()) }
    }

    private suspend fun onWhatsAppState(app: EstuaryApplication, state: WhatsAppCallState) {
        when (state) {
            WhatsAppCallState.Ringing -> _state.update {
                if (it?.phase == CallPhase.Connecting) it.copy(phase = CallPhase.Waiting) else it
            }
            WhatsAppCallState.Connected -> _state.update {
                it?.copy(phase = CallPhase.Connected, connectedAtMs = it.connectedAtMs ?: System.currentTimeMillis())
            }
            is WhatsAppCallState.Ended -> end(
                app,
                when (state.reason) {
                    WhatsAppCallEnd.DECLINED -> getString(Res.string.call_wa_declined)
                    WhatsAppCallEnd.NO_ANSWER -> getString(Res.string.call_no_answer)
                    WhatsAppCallEnd.CONNECTION_LOST -> getString(Res.string.call_wa_connection_lost)
                    WhatsAppCallEnd.UNSUPPORTED -> getString(Res.string.call_wa_unsupported)
                    null -> null
                },
            )
        }
    }

    /**
     * ICE servers: the homeserver's TURN servers and the LiveKit server's host. Giving any makes
     * LiveKit ignore both the servers its server names and its Google STUN fallback.
     */
    private fun rtcConfig(connection: CallConnection): PeerConnection.RTCConfiguration {
        val servers = connection.iceServers.map { server ->
            PeerConnection.IceServer.builder(server.urls)
                .setUsername(server.username.orEmpty())
                .setPassword(server.credential.orEmpty())
                .createIceServer()
        }.toMutableList()
        val host = runCatching { URI(connection.serverUrl).host }.getOrNull()
        if (host != null) servers += PeerConnection.IceServer.builder("stun:$host:3478").createIceServer()
        return PeerConnection.RTCConfiguration(servers)
    }

    private var someoneJoined = false

    private fun onEvent(app: EstuaryApplication, event: RoomEvent) {
        when (event) {
            is RoomEvent.Disconnected -> {
                if (_state.value?.phase !is CallPhase.Ended) end(app, null)
                return
            }
            is RoomEvent.ParticipantConnected -> {
                someoneJoined = true
                _state.update {
                    it?.copy(phase = CallPhase.Connected, connectedAtMs = it.connectedAtMs ?: System.currentTimeMillis())
                }
            }
            is RoomEvent.ParticipantDisconnected -> {
                val room = room ?: return
                // A direct call ends when the other side leaves.
                if (_state.value?.isDirect == true && someoneJoined && room.remoteParticipants.isEmpty()) {
                    end(app, null)
                    return
                }
            }
            else -> Unit
        }
        refresh()
    }

    /** Rebuilds the tiles and devices from the room. */
    private fun refresh() {
        val room = room ?: return
        val local = room.localParticipant
        val tiles = buildList {
            add(tile(local, isOwn = true))
            room.remoteParticipants.values.forEach { add(tile(it, isOwn = false)) }
        }
        val audio = room.audioSwitchHandler
        _state.update {
            it?.copy(
                tiles = tiles,
                micOn = local.isMicrophoneEnabled,
                cameraOn = local.isCameraEnabled,
                sharingScreen = local.isScreenShareEnabled,
                audioDevices = audio?.availableAudioDevices.orEmpty().map { it.shared() },
                audioDevice = audio?.selectedAudioDevice?.shared(),
            )
        }
    }

    private fun tile(participant: Participant, isOwn: Boolean): CallTile {
        val id = participant.identity?.value.orEmpty()
        val member = members[id]
        val userId = member?.userId ?: id.substringBeforeLast(':')
        val screen = participant.getTrackPublication(Track.Source.SCREEN_SHARE)
            ?.takeIf { !it.muted }
            ?.track as? VideoTrack
        val camera = participant.getTrackPublication(Track.Source.CAMERA)
            ?.takeIf { !it.muted }
            ?.track as? VideoTrack
        // Our own shared screen isn't shown back to us (it's the screen itself).
        val video = (if (isOwn) null else screen) ?: camera
        return CallTile(
            id = id,
            name = member?.name ?: participant.name?.takeIf { it.isNotBlank() } ?: userId,
            avatarUrl = member?.avatarUrl,
            isOwn = isOwn,
            speaking = participant.isSpeaking,
            micOn = participant.isMicrophoneEnabled,
            video = video?.let(::LiveKitVideo),
            screen = video != null && video == screen,
        )
    }

    /** Prepares a video view for this call's media. */
    fun initRenderer(renderer: TextureViewRenderer) {
        val pictures = whatsAppVideo
        if (pictures != null) {
            renderer.init(pictures.egl.eglBaseContext, null)
        } else {
            room?.initVideoRenderer(renderer)
        }
    }

    fun setMicrophone(on: Boolean) {
        whatsAppAudio?.let { audio ->
            audio.muted = !on
            // A group is told (with one person this does nothing: they just hear silence).
            whatsApp?.setMuted(!on)
            _state.update { it?.copy(micOn = on) }
            refreshWhatsApp()
            return
        }
        val room = room ?: return
        scope?.launch {
            room.localParticipant.setMicrophoneEnabled(on)
            refresh()
        }
    }

    fun setCamera(app: EstuaryApplication, on: Boolean) {
        if (on && !permitted(app, Manifest.permission.CAMERA)) return
        whatsAppVideo?.let { pictures ->
            val call = whatsApp ?: return
            val state = _state.value ?: return
            // The camera takes over from a shared screen.
            val sending = state.cameraOn || state.sharingScreen
            pictures.stopScreen()
            val camera = if (on) {
                pictures.startCamera().also { started ->
                    if (!started) Toast.makeText(app, R.string.call_no_camera, Toast.LENGTH_LONG).show()
                }
            } else {
                pictures.stopCamera()
                false
            }
            // Again, so the call may use the camera in the background now.
            if (camera) CallService.start(app, state.name)
            // A group is also told the screen isn't shared any more.
            if (camera != sending || state.group) call.setCamera(camera)
            _state.update { it?.copy(cameraOn = camera, sharingScreen = false) }
            refreshWhatsApp()
            return
        }
        val room = room ?: return
        scope?.launch {
            room.localParticipant.setCameraEnabled(on)
            refresh()
        }
    }

    /**
     * Shares the screen with [permission] (the result of Android's screen capture prompt), or
     * stops sharing it (`null`).
     */
    fun setScreenShare(permission: Intent?) {
        whatsAppVideo?.let { pictures ->
            val call = whatsApp ?: return
            val scope = scope ?: return
            if (permission == null) {
                stopWhatsAppScreen()
                return
            }
            scope.launch {
                val state = _state.value
                val sending = state?.let { it.cameraOn || it.sharingScreen } == true
                val shared = pictures.startScreen(permission) { scope.launch { stopWhatsAppScreen() } }
                // The camera stopped either way. A group is told it's the screen.
                if (state?.group == true) {
                    call.setScreenShare(shared)
                } else if (shared != sending) {
                    call.setCamera(shared)
                }
                _state.update { it?.copy(cameraOn = false, sharingScreen = shared) }
                refreshWhatsApp()
            }
            return
        }
        val room = room ?: return
        scope?.launch {
            val _ = runCatching {
                if (permission == null) {
                    room.localParticipant.setScreenShareEnabled(false)
                } else {
                    room.localParticipant.setScreenShareEnabled(
                        true,
                        ScreenCaptureParams(permission, onStop = { scope?.launch { refresh() } }),
                    )
                }
            }
            refresh()
        }
    }

    /** Stops sharing the screen in a WhatsApp call (our video goes off). */
    private fun stopWhatsAppScreen() {
        val pictures = whatsAppVideo ?: return
        if (_state.value?.sharingScreen != true) return
        pictures.stopScreen()
        whatsApp?.setCamera(false)
        _state.update { it?.copy(sharingScreen = false) }
        refreshWhatsApp()
    }

    fun flipCamera() {
        whatsAppVideo?.let { pictures ->
            pictures.flipCamera()
            return
        }
        val room = room ?: return
        val track = room.localParticipant.getTrackPublication(Track.Source.CAMERA)?.track as? LocalVideoTrack ?: return
        val front = track.options.position != CameraPosition.BACK
        track.switchCamera(position = if (front) CameraPosition.BACK else CameraPosition.FRONT)
    }

    /** WhatsApp group calls: raises or lowers the user's hand (everyone sees it). */
    fun setHandRaised(app: EstuaryApplication, raised: Boolean) {
        val call = whatsApp ?: return
        _state.update { it?.copy(handRaised = raised) }
        refreshWhatsApp()
        scope?.launch {
            runCatching { call.setHandRaised(raised) }.onFailure { e ->
                if (e is CancellationException) throw e
                _state.update { it?.copy(handRaised = !raised) }
                refreshWhatsApp()
                Toast.makeText(app, e.userMessage(), Toast.LENGTH_LONG).show()
            }
        }
    }

    /** WhatsApp group calls: shows [emoji] to everyone for a moment (on our tile too). */
    fun react(emoji: String) {
        val call = whatsApp ?: return
        if (runCatching { call.sendReaction(emoji) }.isFailure) return
        reactions[OWN_TILE] = emoji to SystemClock.elapsedRealtime() + REACTION_MS
        refreshWhatsApp()
    }

    /**
     * WhatsApp group calls: rings [person] into the call (a participant who isn't in it, by their
     * key, or a group member who isn't listed, by their id).
     */
    fun ring(app: EstuaryApplication, person: String, name: String) {
        val call = whatsApp ?: return
        scope?.launch {
            runCatching { call.ring(person) }
                .onSuccess { Toast.makeText(app, getString(Res.string.call_wa_ringing_person, name), Toast.LENGTH_SHORT).show() }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    Toast.makeText(app, e.userMessage(), Toast.LENGTH_LONG).show()
                }
        }
    }

    fun selectAudio(device: CallAudioDevice) {
        audioChosen = true
        audioSwitch?.let { switch ->
            switch.selectDevice(switch.availableAudioDevices.firstOrNull { it.shared() == device } ?: return)
            _state.update { it?.copy(audioDevice = switch.selectedAudioDevice?.shared()) }
            return
        }
        val handler = room?.audioSwitchHandler ?: return
        handler.selectDevice(handler.availableAudioDevices.firstOrNull { it.shared() == device } ?: return)
        refresh()
    }

    /** [this] as the call screen shows it. */
    private fun AudioDevice.shared() = CallAudioDevice(
        id = "${this::class.simpleName}:$name",
        name = name,
        kind = when (this) {
            is AudioDevice.Speakerphone -> CallAudioDevice.Kind.Speaker
            is AudioDevice.Earpiece -> CallAudioDevice.Kind.Earpiece
            is AudioDevice.WiredHeadset -> CallAudioDevice.Kind.Wired
            is AudioDevice.BluetoothHeadset -> CallAudioDevice.Kind.Bluetooth
        },
    )

    /** Leaves the call. */
    fun hangUp(app: EstuaryApplication) = end(app, null)

    private fun end(app: EstuaryApplication, message: String?) {
        val ended = _state.value ?: return
        if (ended.phase is CallPhase.Ended) return
        _state.value = ended.copy(phase = CallPhase.Ended(message))
        val (room, call, scope) = Triple(room, call, scope)
        val (waCall, audio, switch) = Triple(whatsApp, whatsAppAudio, audioSwitch)
        val pictures = whatsAppVideo
        this.room = null
        this.call = null
        this.scope = null
        this.whatsApp = null
        this.whatsAppAudio = null
        this.whatsAppVideo = null
        this.audioSwitch = null
        someoneJoined = false
        ownName = null
        room?.disconnect()
        room?.release()
        audio?.stop()
        pictures?.release()
        switch?.stop()
        // Tells the other side (once the call is over the core ignores it).
        waCall?.hangUp()
        waCall?.close()
        CallService.stop(app)
        OngoingCall.ended(ended.chat)
        app.appScope.launch {
            withContext(NonCancellable) { call?.leave() }
            call?.close()
        }
        scope?.cancel()
    }

    /** The screen has shown the end: forget it. */
    fun dismissEnded() {
        if (_state.value?.phase is CallPhase.Ended) _state.value = null
    }

    private fun permitted(app: EstuaryApplication, permission: String) =
        ContextCompat.checkSelfPermission(app, permission) == PackageManager.PERMISSION_GRANTED
}
