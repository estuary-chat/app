package chat.estuary.calls

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import chat.estuary.core.CallMedia
import chat.estuary.core.CallMediaListener
import chat.estuary.core.CallMediaRemote
import chat.estuary.core.CallMediaState
import chat.estuary.core.CallParticipant
import chat.estuary.core.ChatRef
import chat.estuary.core.CoreHolder
import chat.estuary.core.CoreState
import chat.estuary.core.MatrixCall
import chat.estuary.core.MatrixCallListener
import chat.estuary.core.NetworkKind
import chat.estuary.core.ScreenShareSource
import chat.estuary.core.CallVideoFrame
import chat.estuary.core.screenShareSources
import chat.estuary.core.cameraCount
import chat.estuary.core.CallAudioOutput
import chat.estuary.core.WhatsAppCall
import chat.estuary.core.WhatsAppCallEnd
import chat.estuary.core.WhatsAppCallListener
import chat.estuary.core.WhatsAppCallParticipant
import chat.estuary.core.WhatsAppCallState
import chat.estuary.core.WhatsAppParticipantState
import chat.estuary.core.userMessage
import chat.estuary.platform.Platform
import chat.estuary.platform.epochMillis
import chat.estuary.prefs.AppPrefsStore
import chat.estuary.prefs.WhatsAppCallOption
import chat.estuary.prefs.whatsAppCallsInEstuary
import chat.estuary.resources.Res
import chat.estuary.resources.call_no_answer
import chat.estuary.resources.call_wa_connection_lost
import chat.estuary.resources.call_wa_declined
import chat.estuary.resources.call_wa_ringing_person
import chat.estuary.resources.call_wa_unsupported
import chat.estuary.resources.call_wa_video_refused
import chat.estuary.ui.common.asUiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString

/**
 * Calls whose media the core plays: the desktop app's. One at a time; the app shows [state] in a
 * call window.
 *
 * - **Matrix:** joins the room's MatrixRTC call through the core, as on Android; then the core
 *   connects to the call's LiveKit server ([MatrixCall.connectMedia]), end-to-end encrypted with
 *   each device's own key in encrypted rooms: the microphone and camera sent, the others played
 *   on the computer's sound devices, their video pulled as the tiles draw
 *   ([CallMedia.videoFrame]).
 * - **WhatsApp:** the core makes or answers the call ([WhatsAppCall]) and here does its sound
 *   and video too ([WhatsAppCall.startDeviceAudio]: microphone and speakers, echo cancelled;
 *   [WhatsAppCall.startDeviceVideo]: H.264 from and to the camera or a shared screen). With one
 *   person or a group (raised hands, reactions, ringing people in).
 *
 * Either can share a screen or a window ([shareScreen], from [screenSources]).
 */
class CoreCalls(
    private val core: CoreHolder,
    private val prefs: AppPrefsStore,
    private val platform: Platform,
) : CallLauncher, CallControls {

    /** In a direct chat, a call nobody joins ends after this. */
    private val ringTimeoutMs = 40_000L

    /** A WhatsApp group call's reaction shows this long. */
    private val reactionMs = 4_000L

    /** The call's state is kept on the UI thread. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Leaving runs apart from the UI thread, so quitting can wait for it. */
    private val leaving = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _state = MutableStateFlow<CallState?>(null)

    /** The call, or `null` when there's none. */
    val state: StateFlow<CallState?> = _state.asStateFlow()

    /** Counts calls: work for an earlier one (still joining, say) sees it's over. */
    private var generation = 0

    // Matrix.
    private var call: MatrixCall? = null
    private var media: CallMedia? = null

    /** Keys that came before the media connected. */
    private val pendingKeys = mutableListOf<Triple<String, UInt, ByteArray>>()
    private val members = HashMap<String, CallParticipant>()
    private var remote: List<CallMediaRemote> = emptyList()
    private var ownId: String? = null
    private var someoneJoined = false

    // WhatsApp.
    private var whatsApp: WhatsAppCall? = null

    /** When the other person said their camera went off (Unix ms). */
    private var peerVideoOffMs = 0L

    /** Where the tiles get their pictures: made once per call, so tiles compare equal. */
    private var frames: FrameSource? = null

    /** Group calls: recent reactions (emoji, shown until), by key ([OWN_TILE]: ours). */
    private val reactions = HashMap<String, Pair<String, Long>>()

    /** Group calls: the user's own name, for their tile. */
    private var ownName: String? = null

    override fun canCall(chat: ChatRef, isDirect: Boolean) = when (chat.network) {
        NetworkKind.MATRIX -> prefs.current.matrixCalls
        // Groups only (not channels or broadcast lists).
        NetworkKind.WHATS_APP -> isDirect || (chat.id.endsWith("@g.us") && prefs.current.whatsAppCallsInEstuary)
    }

    // Nothing hands WhatsApp calls to another app here.
    override val whatsAppOptions: Set<WhatsAppCallOption>
        get() = setOf(WhatsAppCallOption.Voice, WhatsAppCallOption.Video)

    override fun start(chat: ChatRef, name: String, isDirect: Boolean, video: Boolean) =
        begin(chat, name, isDirect, video, answer = null)

    override fun startWhatsApp(chat: ChatRef, name: String, isDirect: Boolean, option: WhatsAppCallOption) =
        begin(chat, name, isDirect, video = option == WhatsAppCallOption.Video, answer = null)

    override fun openInWhatsApp(chat: ChatRef) = Unit

    override fun joinWhatsAppLink(accountId: String, link: String, name: String, video: Boolean) =
        begin(callLinkChat(accountId, link), name, isDirect = false, video, answer = callLinkAnswer(link))

    /**
     * Answers a call ringing here: a WhatsApp call by its [callId]; a Matrix call is joined.
     * [video]: with the camera on.
     */
    fun answer(chat: ChatRef, name: String, isDirect: Boolean, video: Boolean, callId: String?) =
        begin(chat, name, isDirect, video, answer = callId)

    private fun begin(chat: ChatRef, name: String, isDirect: Boolean, video: Boolean, answer: String?) {
        val current = _state.value
        if (current != null && current.chat == chat && current.phase !is CallPhase.Ended) return
        if (current != null) hangUp()
        val gen = ++generation
        val isWhatsApp = chat.network == NetworkKind.WHATS_APP
        _state.value = CallState(
            chat = chat,
            name = name,
            isDirect = isDirect,
            phase = CallPhase.Connecting,
            micOn = true,
            cameraOn = false,
            sharingScreen = false,
            // A WhatsApp call shows the other person; a group its group until the participants
            // are known.
            tiles = if (isWhatsApp) listOf(personTile(chat, name)) else emptyList(),
            audioDevices = emptyList(),
            audioDevice = null,
            connectedAtMs = null,
            // WhatsApp calls are always end-to-end encrypted.
            encrypted = isWhatsApp,
            canFlipCamera = false,
        )
        reactions.clear()
        ownName = null
        peerVideoOffMs = 0L
        scope.launch {
            try {
                if (isWhatsApp) joinWhatsApp(chat, answer, video, gen) else joinMatrix(chat, isDirect, video, gen)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (gen == generation) end(e.userMessage())
            }
        }
    }

    private suspend fun joinMatrix(chat: ChatRef, isDirect: Boolean, video: Boolean, gen: Int) {
        val listener = object : MatrixCallListener {
            override fun onKey(participantId: String, index: UInt, key: ByteArray) {
                scope.launch {
                    if (gen != generation) return@launch
                    val connected = media
                    if (connected != null) {
                        val _ = runCatching { connected.setKey(participantId, index, key) }
                    } else {
                        pendingKeys.add(Triple(participantId, index, key))
                    }
                }
            }

            override fun onParticipants(participants: List<CallParticipant>) {
                scope.launch {
                    if (gen != generation) return@launch
                    members.clear()
                    participants.forEach { members[it.participantId] = it }
                    refresh()
                }
            }
        }
        val joined = core.get().matrixJoinCall(chat, video, listener)
        if (gen != generation) {
            leave(joined, null, null)
            return
        }
        call = joined
        val connection = joined.connection()
        ownId = connection.participantId
        _state.update { it?.copy(encrypted = connection.ownKey != null) }
        refresh()
        val connected = joined.connectMedia(mediaListener(gen))
        if (gen != generation) {
            // Hung up while connecting: the call itself is left already.
            leave(null, connected, null)
            return
        }
        media = connected
        frames = FrameSource { key, after, width, height -> connected.videoFrame(key, after, width, height) }
        loadDevices { connected.audioOutputs() }
        pendingKeys.forEach { (id, index, key) -> val _ = runCatching { connected.setKey(id, index, key) } }
        pendingKeys.clear()
        if (_state.value?.micOn == false) { val _ = runCatching { connected.setMicrophone(false) } }
        _state.update { it?.copy(phase = if (remote.isEmpty()) CallPhase.Waiting else CallPhase.Connected) }
        refresh()
        if (video) setCamera(true)
        if (isDirect) {
            delay(ringTimeoutMs)
            if (gen == generation && _state.value?.phase == CallPhase.Waiting) end(getString(Res.string.call_no_answer))
        }
    }

    private fun mediaListener(gen: Int) = object : CallMediaListener {
        override fun onState(state: CallMediaState) {
            scope.launch {
                if (gen == generation && state == CallMediaState.DISCONNECTED) end(null)
            }
        }

        override fun onRemote(remote: List<CallMediaRemote>) {
            scope.launch {
                if (gen != generation) return@launch
                this@CoreCalls.remote = remote
                if (remote.isNotEmpty()) {
                    someoneJoined = true
                    _state.update { it?.copy(phase = CallPhase.Connected, connectedAtMs = it.connectedAtMs ?: epochMillis()) }
                } else if (_state.value?.isDirect == true && someoneJoined) {
                    // A direct call ends when the other side leaves.
                    end(null)
                    return@launch
                }
                refresh()
            }
        }
    }

    /** Rebuilds a Matrix call's tiles: us, then everyone heard, with their video while it comes. */
    private fun refresh() {
        val own = ownId ?: return
        val state = _state.value ?: return
        val source = frames
        val tiles = buildList {
            add(
                tile(own, isOwn = true, speaking = false, micOn = state.micOn)
                    .copy(video = if (state.cameraOn && source != null) CorePicture(source, OWN_PICTURE, screen = false) else null),
            )
            remote.forEach { r ->
                val video = if (r.video && source != null) CorePicture(source, r.participantId, r.screen) else null
                add(tile(r.participantId, isOwn = false, speaking = r.speaking, micOn = !r.muted).copy(video = video, screen = video != null && r.screen))
            }
        }
        if (tiles != state.tiles) _state.update { it?.copy(tiles = tiles) }
    }

    private fun tile(id: String, isOwn: Boolean, speaking: Boolean, micOn: Boolean): CallTile {
        val member = members[id]
        val userId = member?.userId ?: id.substringBeforeLast(':')
        return CallTile(
            id = id,
            name = member?.name?.takeIf { it.isNotBlank() } ?: userId,
            avatarUrl = member?.avatarUrl,
            isOwn = isOwn,
            speaking = speaking,
            micOn = micOn,
            video = null,
            screen = false,
        )
    }

    /** Turns the camera on or off (a WhatsApp call's in place of a shared screen). */
    fun setCamera(on: Boolean) {
        val gen = generation
        val call = whatsApp
        val connected = media
        if (call == null && connected == null) return
        scope.launch {
            try {
                if (call != null) call.setDeviceCamera(on) else connected?.setCamera(on)
                if (gen != generation) return@launch
                _state.update { it?.copy(cameraOn = on, sharingScreen = if (call != null && on) false else it.sharingScreen) }
                if (call != null) refreshWhatsApp() else refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (gen == generation) platform.toast(e.userMessage().asUiText(), long = true)
            }
        }
    }

    /** What a call can share (the screens, then the windows). */
    suspend fun screenSources(): List<ScreenShareSource> =
        withContext(Dispatchers.Default) { runCatching { screenShareSources() }.getOrDefault(emptyList()) }

    /** Shares [source] (a WhatsApp call's in place of the camera), or stops sharing (`null`). */
    fun shareScreen(source: ScreenShareSource?) {
        val gen = generation
        val call = whatsApp
        val connected = media
        if (call == null && connected == null) return
        scope.launch {
            try {
                if (call != null) call.setDeviceScreen(source) else connected?.setScreenShare(source)
                if (gen != generation) return@launch
                val on = source != null
                _state.update { it?.copy(sharingScreen = on, cameraOn = if (call != null && on) false else it.cameraOn) }
                if (call != null) refreshWhatsApp() else refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (gen == generation) platform.toast(e.userMessage().asUiText(), long = true)
            }
        }
    }

    private suspend fun joinWhatsApp(chat: ChatRef, answer: String?, video: Boolean, gen: Int) {
        val listener = object : WhatsAppCallListener {
            override fun onState(state: WhatsAppCallState) {
                scope.launch { if (gen == generation) onWhatsAppState(state) }
            }

            override fun onParticipants(participants: List<WhatsAppCallParticipant>, videoCall: Boolean, handRaised: Boolean) {
                scope.launch {
                    if (gen != generation) return@launch
                    _state.update { it?.copy(group = true, participants = participants, handRaised = handRaised) }
                    refreshWhatsApp()
                }
            }

            override fun onReaction(participant: String, emoji: String?) {
                scope.launch {
                    if (gen != generation) return@launch
                    if (emoji.isNullOrEmpty()) {
                        reactions.remove(participant)
                    } else {
                        reactions[participant] = emoji to epochMillis() + reactionMs
                    }
                    refreshWhatsApp()
                }
            }

            override fun onPeerVideo(on: Boolean) {
                scope.launch {
                    if (gen != generation) return@launch
                    if (!on) peerVideoOffMs = epochMillis()
                    refreshWhatsApp()
                }
            }

            override fun onPeerMuted(muted: Boolean) {
                scope.launch {
                    if (gen != generation) return@launch
                    _state.update { it?.copy(peerMuted = muted) }
                    refreshWhatsApp()
                }
            }

            override fun onConnectionPoor(poor: Boolean) {
                scope.launch {
                    if (gen != generation) return@launch
                    _state.update { it?.copy(poorConnection = poor) }
                }
            }

            override fun onCameraRefused() {
                scope.launch {
                    if (gen != generation) return@launch
                    val state = _state.value ?: return@launch
                    if (state.cameraOn || state.sharingScreen) {
                        val _ = runCatching { whatsApp?.setDeviceCamera(false) }
                        _state.update { it?.copy(cameraOn = false, sharingScreen = false) }
                        refreshWhatsApp()
                        platform.toast(getString(Res.string.call_wa_video_refused, state.name).asUiText(), long = true)
                    }
                }
            }

            // The core plays the sound and shows the pictures itself here.
            override fun onAudio(packet: ByteArray) = Unit

            override fun onGroupAudio(pcm: ByteArray) = Unit

            override fun onVideo(data: ByteArray, keyframe: Boolean, rotation: UInt) = Unit

            override fun onParticipantVideo(participant: String, data: ByteArray, keyframe: Boolean, rotation: UInt) = Unit

            override fun onKeyframeNeeded() = Unit
        }
        val engine = core.get()
        val link = callLinkOf(answer)
        val joined = when {
            link != null -> engine.whatsappJoinCallLink(chat.accountId, link, false, listener)
            answer != null -> engine.whatsappAnswerCall(chat, answer, false, listener)
            else -> engine.whatsappStartCall(chat, video, listener)
        }
        if (gen != generation) {
            leave(null, null, joined)
            return
        }
        whatsApp = joined
        frames = FrameSource { key, after, width, height -> joined.videoFrame(key, after, width, height) }
        // The microphone and speakers, and the pictures, through the core (fails without
        // sound devices: the call ends).
        joined.startDeviceAudio()
        joined.startDeviceVideo()
        loadDevices { joined.audioOutputs() }
        if (video) setCamera(true)
        if (_state.value?.micOn == false) joined.setMuted(true)
        if (joined.isGroup()) {
            ownName = (core.state.value as? CoreState.Running)?.accounts
                ?.firstOrNull { it.id == chat.accountId }?.displayName
            _state.update { it?.copy(group = true) }
        }
        refreshWhatsApp()
        // Pictures start and stop coming, and reactions go after a moment.
        while (gen == generation) {
            delay(500)
            refreshWhatsApp()
        }
    }

    private suspend fun onWhatsAppState(state: WhatsAppCallState) {
        when (state) {
            WhatsAppCallState.Ringing -> _state.update {
                if (it?.phase == CallPhase.Connecting) it.copy(phase = CallPhase.Waiting) else it
            }
            WhatsAppCallState.Connected -> _state.update {
                it?.copy(phase = CallPhase.Connected, connectedAtMs = it.connectedAtMs ?: epochMillis())
            }
            is WhatsAppCallState.Ended -> end(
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

    private fun personTile(chat: ChatRef, name: String) = CallTile(
        id = chat.id,
        name = name,
        // WhatsApp people's pictures are named by their id.
        avatarUrl = chat.id,
        isOwn = false,
        speaking = false,
        micOn = true,
        video = null,
        screen = false,
    )

    /**
     * Rebuilds a WhatsApp call's tiles: the other person; in a group call ours, then everyone in
     * the call or being rung, with their hands and reactions.
     */
    private fun refreshWhatsApp() {
        val state = _state.value ?: return
        val now = epochMillis()
        reactions.entries.removeAll { it.value.second <= now }
        val call = whatsApp
        val source = frames
        // Someone's pictures, while they come (those still in flight as they turned it off don't
        // count).
        fun pictureOf(key: String, offMs: Long, screen: Boolean): CallVideo? {
            if (call == null || source == null) return null
            val age = runCatching { call.videoAgeMs(key) }.getOrNull()?.toLong() ?: return null
            val at = now - age
            return if (age < REMOTE_VIDEO_GONE_MS && at > offMs + 1_000) CorePicture(source, key, screen) else null
        }
        val own = if (state.cameraOn && source != null) CorePicture(source, OWN_PICTURE, screen = false) else null
        val tiles = if (!state.group) {
            buildList {
                add(
                    personTile(state.chat, state.name).copy(
                        video = pictureOf(PEER_PICTURE, peerVideoOffMs, screen = false),
                        micOn = !state.peerMuted,
                    ),
                )
                if (own != null) {
                    add(
                        CallTile(
                            id = OWN_TILE,
                            name = state.name,
                            avatarUrl = null,
                            isOwn = true,
                            speaking = false,
                            micOn = state.micOn,
                            video = own,
                            screen = false,
                        ),
                    )
                }
            }
        } else {
            buildList {
                add(
                    CallTile(
                        id = OWN_TILE,
                        name = ownName ?: state.name,
                        avatarUrl = null,
                        isOwn = true,
                        speaking = false,
                        micOn = state.micOn,
                        video = own,
                        screen = false,
                        handRaised = state.handRaised,
                        reaction = reactions[OWN_TILE]?.first,
                    ),
                )
                state.participants.filter { it.state != WhatsAppParticipantState.AWAY }.forEach { person ->
                    val video = if (person.video) pictureOf(person.key, 0L, person.screenSharing) else null
                    add(
                        CallTile(
                            id = person.key,
                            name = person.name,
                            avatarUrl = person.personId,
                            isOwn = false,
                            speaking = false,
                            micOn = !person.muted,
                            video = video,
                            screen = video != null && person.screenSharing,
                            handRaised = person.handRaised,
                            ringing = person.state == WhatsAppParticipantState.RINGING,
                            reaction = reactions[person.key]?.first,
                        ),
                    )
                }
            }
        }
        if (tiles != state.tiles) _state.update { it?.copy(tiles = tiles) }
    }

    private fun end(message: String?): Job? {
        val ended = _state.value ?: return null
        if (ended.phase is CallPhase.Ended) return null
        generation++
        _state.value = ended.copy(phase = CallPhase.Ended(message))
        val (call, media, whatsApp) = Triple(call, media, whatsApp)
        this.call = null
        this.media = null
        this.whatsApp = null
        frames = null
        ownId = null
        someoneJoined = false
        remote = emptyList()
        members.clear()
        pendingKeys.clear()
        reactions.clear()
        return if (call != null || media != null || whatsApp != null) {
            leaving.launch { leave(call, media, whatsApp) }
        } else {
            null
        }
    }

    private suspend fun leave(call: MatrixCall?, media: CallMedia?, whatsApp: WhatsAppCall?) = withContext(NonCancellable) {
        val _ = runCatching { media?.disconnect() }
        val _ = runCatching { call?.leave() }
        // Tells the other side (once the call is over the core ignores it).
        val _ = runCatching { whatsApp?.hangUp() }
        media?.close()
        call?.close()
        whatsApp?.close()
    }

    /** The call screen has shown the end: forget it. */
    fun dismissEnded() {
        if (_state.value?.phase is CallPhase.Ended) _state.value = null
    }

    /**
     * Leaves the call, if any, as the app quits (on the UI thread). The returned job, off the UI
     * thread, is done once the call is left.
     */
    fun leaveForQuit(): Job? = end(null).also { _state.value = null }

    override fun hangUp() {
        end(null)
    }

    override fun setMicrophone(on: Boolean) {
        // A failure in the media leaves the microphone as it was (and the screen saying so).
        val done = runCatching {
            media?.setMicrophone(on)
            whatsApp?.setMuted(!on)
        }
        if (done.isFailure) return
        _state.update { it?.copy(micOn = on) }
        if (whatsApp != null) refreshWhatsApp() else refresh()
    }

    override fun react(emoji: String) {
        val call = whatsApp ?: return
        if (runCatching { call.sendReaction(emoji) }.isFailure) return
        reactions[OWN_TILE] = emoji to epochMillis() + reactionMs
        refreshWhatsApp()
    }

    override fun setHandRaised(raised: Boolean) {
        val call = whatsApp ?: return
        _state.update { it?.copy(handRaised = raised) }
        refreshWhatsApp()
        scope.launch {
            try {
                call.setHandRaised(raised)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                _state.update { it?.copy(handRaised = !raised) }
                refreshWhatsApp()
                platform.toast(e.userMessage().asUiText(), long = true)
            }
        }
    }

    override fun ring(userId: String, name: String) {
        val call = whatsApp ?: return
        scope.launch {
            try {
                call.ring(userId)
                platform.toast(getString(Res.string.call_wa_ringing_person, name).asUiText())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                platform.toast(e.userMessage().asUiText(), long = true)
            }
        }
    }

    /** The sound outputs the call can play on, and whether there's a camera to switch to. */
    private suspend fun loadDevices(outputs: () -> List<CallAudioOutput>) {
        val gen = generation
        val (found, cameras) = withContext(Dispatchers.Default) {
            runCatching { outputs() }.getOrDefault(emptyList()) to runCatching { cameraCount() }.getOrDefault(0u)
        }
        if (gen != generation) return
        _state.update {
            it?.copy(
                audioDevices = found.map { o -> CallAudioDevice(o.id, o.name, CallAudioDevice.Kind.Other) },
                canFlipCamera = cameras > 1u,
            )
        }
    }

    /** The next camera (with several). */
    override fun flipCamera() {
        val (call, connected) = whatsApp to media
        val gen = generation
        scope.launch {
            try {
                if (call != null) call.flipDeviceCamera() else connected?.flipCamera()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (gen == generation) platform.toast(e.userMessage().asUiText(), long = true)
            }
        }
    }

    /** Plays the call on [device] (one of [CallState.audioDevices]). */
    override fun selectAudio(device: CallAudioDevice) {
        val done = runCatching {
            whatsApp?.setAudioOutput(device.id)
            media?.setAudioOutput(device.id)
        }
        if (done.isFailure) {
            platform.toast(done.exceptionOrNull()!!.userMessage().asUiText(), long = true)
            return
        }
        _state.update { it?.copy(audioDevice = device) }
    }

    /**
     * A participant's video ([CorePicture]): their latest picture, asked of the core whenever the
     * tile draws (off the UI thread), no bigger than the tile needs.
     */
    @Composable
    override fun Video(video: CallVideo, mirror: Boolean, modifier: Modifier) {
        val picture = video as? CorePicture ?: return
        var image by remember(picture) { mutableStateOf<ImageBitmap?>(null) }
        BoxWithConstraints(modifier) {
            // A camera may fill its tile (cropped), so it's asked for big enough to cover it; a
            // shared screen shows whole.
            val width = constraints.maxWidth.coerceIn(64, 1920)
            val height = constraints.maxHeight.coerceIn(64, 1920)
            val side = maxOf(width, height)
            val (askWidth, askHeight) = if (picture.screen) width to height else side to side
            LaunchedEffect(picture, askWidth, askHeight) {
                var serial = 0uL
                while (true) {
                    withFrameNanos { }
                    val next = withContext(Dispatchers.Default) {
                        runCatching {
                            picture.source.frame(picture.key, serial, askWidth.toUInt(), askHeight.toUInt())
                        }.getOrNull()?.let { frame ->
                            frame.serial to rgbaImage(frame.width.toInt(), frame.height.toInt(), frame.rgba)
                        }
                    }
                    if (next != null) {
                        serial = next.first
                        image = next.second
                    }
                }
            }
            image?.let { shown ->
                // A camera fills its tile when their shapes are near (a little cropped); one of
                // another shape (a phone held upright in a wide tile) shows whole, as does a shared
                // screen, rather than losing most of the picture.
                val tileShape = width.toFloat() / height
                val pictureShape = shown.width.toFloat() / shown.height
                val near = maxOf(tileShape, pictureShape) / minOf(tileShape, pictureShape) < 1.4f
                Image(
                    shown,
                    contentDescription = null,
                    contentScale = if (!picture.screen && near) ContentScale.Crop else ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().graphicsLayer { if (mirror) scaleX = -1f },
                )
            }
        }
    }

    private companion object {
        /** Our own tile's id in a WhatsApp group call. */
        const val OWN_TILE = "own"

        /** The core's name for our own camera's picture. */
        const val OWN_PICTURE = ""

        /** The core's name for the other person's pictures in a WhatsApp call with one person. */
        const val PEER_PICTURE = "peer"

        /** The other side's pictures stopped this long ago: their tile shows them no more. */
        const val REMOTE_VIDEO_GONE_MS = 3_000L
    }
}

/** Where a call's pictures come from: the core's Matrix media or WhatsApp call. */
private fun interface FrameSource {
    fun frame(key: String, after: ULong, maxWidth: UInt, maxHeight: UInt): CallVideoFrame?
}

/** Someone's video in a call whose media the core plays (by [key]; [OWN_PICTURE]'s: ours). */
private data class CorePicture(val source: FrameSource, val key: String, val screen: Boolean) : CallVideo
