package chat.estuary.calls

import android.Manifest
import android.app.Activity
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.PowerManager
import android.util.Rational
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import chat.estuary.EstuaryActivity
import chat.estuary.R
import chat.estuary.core.ChatRef
import chat.estuary.notifications.ChatTarget
import chat.estuary.notifications.from
import chat.estuary.notifications.writeTo
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * A call (see [ActiveCall]; Matrix, or WhatsApp in Estuary): asks for the microphone (and camera) and joins; shows who's in
 * the call with their video, and the controls. Also the full-screen "incoming call" screen
 * ([CallNotifier]'s ringing notification opens it, over the lock screen). Goes to
 * picture-in-picture when the user leaves it during a call.
 */
class CallActivity : EstuaryActivity() {

    companion object {
        private const val ACTION_CALL = "chat.estuary.action.CALL"
        const val ACTION_INCOMING = "chat.estuary.action.CALL_INCOMING"
        const val ACTION_ANSWER = "chat.estuary.action.CALL_ANSWER"
        const val EXTRA_VIDEO = "chat.estuary.extra.VIDEO"
        const val EXTRA_EVENT = "chat.estuary.extra.EVENT_ID"

        /** Who rings, for a group call (the chat is the group). */
        const val EXTRA_CALLER = "chat.estuary.extra.CALLER"

        /** Starts or joins the call in [chat]. */
        fun start(context: Context, chat: ChatRef, name: String, isDirect: Boolean, video: Boolean) {
            val intent = intent(context, ACTION_CALL, ChatTarget(chat, name, isDirect), video, null)
            if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }

        /** Joins the call of WhatsApp call link [link] with account [accountId], shown as [name]. */
        fun joinLink(context: Context, accountId: String, link: String, name: String, video: Boolean) {
            val target = ChatTarget(callLinkChat(accountId, link), name, isDirect = false)
            val intent = intent(context, ACTION_CALL, target, video, callLinkAnswer(link))
            if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }

        fun intent(context: Context, action: String, target: ChatTarget, video: Boolean, eventId: String?): Intent =
            target.writeTo(Intent(context, CallActivity::class.java).setAction(action))
                .putExtra(EXTRA_VIDEO, video)
                .putExtra(EXTRA_EVENT, eventId)
    }

    /** A call that rings, shown until answered or declined; [caller]: who rings a group. */
    private data class Ringing(val target: ChatTarget, val video: Boolean, val eventId: String?, val caller: String?)

    private val controls by lazy { AndroidCallControls(app) }
    private var ringing by mutableStateOf<Ringing?>(null)
    private var inPip by mutableStateOf(false)
    /** Waiting for permissions: the call to start, with video, and the call it answers. */
    private var pending: Triple<ChatTarget, Boolean, String?>? = null

    /** Android's screen capture prompt, for sharing the screen. */
    private val askScreen = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) ActiveCall.setScreenShare(result.data)
    }

    fun shareScreen(on: Boolean) {
        if (!on) {
            ActiveCall.setScreenShare(null)
            return
        }
        val projection = getSystemService(android.media.projection.MediaProjectionManager::class.java)
        val _ = runCatching { askScreen.launch(projection.createScreenCaptureIntent()) }
    }

    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        val (target, video, answer) = pending ?: return@registerForActivityResult
        pending = null
        if (granted[Manifest.permission.RECORD_AUDIO] == false) {
            Toast.makeText(this, R.string.call_needs_microphone, Toast.LENGTH_LONG).show()
            if (ActiveCall.state.value == null) finishAndRemoveTask()
            return@registerForActivityResult
        }
        // Without the camera, voice (or the video call answered with voice).
        val camera = video && granted[Manifest.permission.CAMERA] != false
        ActiveCall.start(app, target.chat, target.name, target.isDirect, camera, answer)
    }

    /** The camera turned on during a call, once it may be used. */
    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            ActiveCall.setCamera(app, true)
        } else {
            Toast.makeText(this, R.string.call_needs_camera, Toast.LENGTH_LONG).show()
        }
    }

    fun setCamera(on: Boolean) {
        if (on && checkSelfPermission(Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            askCamera.launch(Manifest.permission.CAMERA)
        } else {
            ActiveCall.setCamera(app, on)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (savedInstanceState == null) handle(intent)
        if (ringing == null && ActiveCall.state.value == null && pending == null) {
            finishAndRemoveTask()
            return
        }
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    // The call goes on: small with video, else as the system's call pill.
                    if (!enterPip()) finishAndRemoveTask()
                }
            },
        )
        // With video (any side), leaving the screen shows the call small (picture-in-picture);
        // a voice call just goes to the system's call pill (the ongoing-call notification).
        lifecycleScope.launch {
            ActiveCall.state.collect { state ->
                val video = state != null && state.hasVideo && state.phase !is CallPhase.Ended
                val _ = runCatching {
                    setPictureInPictureParams(
                        PictureInPictureParams.Builder()
                            .setAspectRatio(Rational(9, 16))
                            .setAutoEnterEnabled(video)
                            .setSeamlessResizeEnabled(true)
                            .build(),
                    )
                }
            }
        }
        // Held to the ear (earpiece, no camera): the screen goes off, like a phone call.
        lifecycleScope.launch {
            ActiveCall.state.collect { state ->
                val phase = state?.phase
                val atEar = state != null && !state.cameraOn && state.audioDevice?.kind == CallAudioDevice.Kind.Earpiece &&
                    (phase == CallPhase.Waiting || phase == CallPhase.Connected)
                setProximity(atEar)
            }
        }
        // The call ended: show why for a moment, then close.
        lifecycleScope.launch {
            ActiveCall.state.drop(1).collect { state ->
                val phase = state?.phase
                if (phase is CallPhase.Ended && ringing == null) {
                    phase.message?.let { Toast.makeText(this@CallActivity, it, Toast.LENGTH_LONG).show() }
                    delay(600)
                    ActiveCall.dismissEnded()
                    finishAndRemoveTask()
                }
            }
        }
        // Ringing here, then not any more without being answered here: answered or declined on
        // another device, given up by the caller, or timed out. The screen goes with it.
        lifecycleScope.launch {
            CallNotifier.ringingChats.collect { chats ->
                val ring = ringing ?: return@collect
                if (ring.target.chat !in chats) {
                    ringing = null
                    if (ActiveCall.state.value == null && pending == null) finishAndRemoveTask()
                }
            }
        }
        setAppContent {
            // The app's own colours (theme, light or dark, pure black), like its other screens.
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface, contentColor = MaterialTheme.colorScheme.onSurface) {
                val state by ActiveCall.state.collectAsStateWithLifecycle()
                // The user's arrangement of this call's screen (pins, order), for as long as it
                // lasts; picture-in-picture shows the pinned tile.
                val arrangement = remember(state?.chat) { CallArrangement() }
                // Full view: the system bars hide too (a swipe shows them for a moment).
                val immersive = state != null && arrangement.fullView && !inPip && ringing == null
                LaunchedEffect(immersive) { showSystemBars(!immersive) }
                val ring = ringing
                when {
                    ring != null -> IncomingCallScreen(
                        ring.target.chat,
                        ring.target.name,
                        CallNotifier.incomingText(LocalContext.current, ring.video, ring.caller),
                        onAnswer = { answer(ring) },
                        onDecline = { decline(ring) },
                    )
                    state != null -> CallScreen(state!!, controls, small = inPip, ::shareScreen, ::setCamera, arrangement)
                    else -> Box(Modifier.fillMaxSize())
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        // Opened again from the recent apps: that intent is the call as it was started, long
        // over. Acting on it would call again.
        if (intent != null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        when (intent?.action) {
            ACTION_INCOMING -> ChatTarget.from(intent, ACTION_INCOMING)?.let { target ->
                setShowWhenLocked(true)
                setTurnScreenOn(true)
                ringing = Ringing(
                    target,
                    intent.getBooleanExtra(EXTRA_VIDEO, false),
                    intent.getStringExtra(EXTRA_EVENT),
                    intent.getStringExtra(EXTRA_CALLER),
                )
            }
            ACTION_ANSWER -> ChatTarget.from(intent, ACTION_ANSWER)?.let { target ->
                setShowWhenLocked(true)
                CallNotifier.stopRinging(app, target.chat)
                begin(target, intent.getBooleanExtra(EXTRA_VIDEO, false), intent.getStringExtra(EXTRA_EVENT))
            }
            ACTION_CALL -> ChatTarget.from(intent, ACTION_CALL)?.let { target ->
                // A call link's call comes with its link (see callLinkAnswer); else none.
                begin(target, intent.getBooleanExtra(EXTRA_VIDEO, false), intent.getStringExtra(EXTRA_EVENT))
            }
        }
    }

    private fun answer(ring: Ringing) {
        ringing = null
        CallNotifier.stopRinging(app, ring.target.chat)
        begin(ring.target, ring.video, ring.eventId)
    }

    private fun decline(ring: Ringing) {
        ringing = null
        CallNotifier.decline(app, ring.target.chat, ring.eventId)
        if (ActiveCall.state.value == null) finishAndRemoveTask()
    }

    /**
     * Joins once the microphone (and for video the camera) may be used. [answer]: the ringing
     * call it answers (WhatsApp: its call id).
     */
    private fun begin(target: ChatTarget, video: Boolean, answer: String? = null) {
        val wanted = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (video) add(Manifest.permission.CAMERA)
            add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        val missing = wanted.filter { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            ActiveCall.start(app, target.chat, target.name, target.isDirect, video, answer)
        } else {
            pending = Triple(target, video, answer)
            askPermissions.launch(missing.toTypedArray())
        }
    }

    private var proximity: PowerManager.WakeLock? = null

    private fun setProximity(on: Boolean) {
        val held = proximity
        if (on && held == null) {
            val power = getSystemService(PowerManager::class.java)
            if (!power.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) return
            proximity = power.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "estuary:call").also { it.acquire() }
        } else if (!on && held != null) {
            if (held.isHeld) held.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
            proximity = null
        }
    }

    override fun onDestroy() {
        setProximity(false)
        super.onDestroy()
    }

    private fun showSystemBars(shown: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (shown) {
            controller.show(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    /** Picture-in-picture during a call with video; `false` otherwise (voice: the call pill). */
    private fun enterPip(): Boolean {
        val state = ActiveCall.state.value ?: return false
        if (state.phase is CallPhase.Ended || ringing != null || !state.hasVideo) return false
        return runCatching {
            enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(9, 16)).build())
        }.getOrDefault(false)
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
    }
}
