package chat.estuary.privacy

import android.app.KeyguardManager
import android.content.Context
import android.os.SystemClock
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import chat.estuary.R
import chat.estuary.prefs.AppPrefs
import chat.estuary.prefs.AppPrefsStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The app lock (Settings › Privacy). While [AppPrefs.appLock] is on, the app's
 * screens are replaced by a lock screen ([AppLockHost]) until the user unlocks with fingerprint,
 * face or the phone's screen lock ([LockPrompt]): when the process starts, and when the app comes
 * back after more than [AppPrefs.appLockDelaySeconds] in the background. Notifications are not
 * affected.
 *
 * A trip away that the app started itself (a picker, the camera, a link, the share sheet; see
 * [onLaunchedOther]) counts only after [LAUNCH_GRACE_MS], so "immediately" doesn't ask again after
 * every attachment.
 *
 * The lock needs a screen lock on the phone; if that is removed, the app lock turns itself off
 * (it could not be unlocked otherwise).
 *
 * Create on the main thread, when the process starts: it watches [ProcessLifecycleOwner].
 */
class AppLock(context: Context, private val prefs: AppPrefsStore) : DefaultLifecycleObserver {

    private val keyguard = context.getSystemService(KeyguardManager::class.java)

    private val _locked = MutableStateFlow(false)

    /** The app's screens are covered until the user unlocks. */
    val locked: StateFlow<Boolean> = _locked.asStateFlow()

    /** When the app went to the background ([SystemClock.elapsedRealtime]); `null` in the foreground. */
    private var backgroundSince: Long? = null

    /** The app opened another app's screen and none of its own screens has come back since. */
    private var launchedOther = false

    /** The current trip away began with the app opening another app's screen. */
    private var awayByLaunch = false

    /** The prompt that is up confirms turning the lock on (rather than unlocking). */
    private var enabling = false

    /**
     * A prompt is up. Leaving for it (some phones show the screen lock as a separate screen) is
     * no trip away, and the lock screen doesn't ask a second time.
     */
    var isPrompting: Boolean = false
        private set

    init {
        _locked.value = lockEnabled()
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
    }

    /** Whether the phone has a screen lock (PIN, pattern or password); the app lock needs one. */
    fun isDeviceSecure(): Boolean = keyguard?.isDeviceSecure == true

    /** Turns the app lock off (no confirmation needed: only reachable while unlocked). */
    fun disable() {
        prefs.update { it.copy(appLock = false) }
        _locked.value = false
    }

    /** The app opened another app's screen (picker, camera, link, share sheet). */
    fun onLaunchedOther() {
        launchedOther = true
    }

    /** One of the app's own screens is in front again. */
    fun onScreenResumed() {
        launchedOther = false
    }

    override fun onStop(owner: LifecycleOwner) {
        backgroundSince = if (isPrompting) null else SystemClock.elapsedRealtime()
        awayByLaunch = launchedOther
        launchedOther = false
    }

    override fun onStart(owner: LifecycleOwner) {
        val since = backgroundSince
        backgroundSince = null
        isPrompting = false
        if (!lockEnabled()) {
            // Turned off, or the phone's screen lock is gone: nothing could unlock it.
            _locked.value = false
            return
        }
        if (since == null) return
        val delayMs = prefs.current.appLockDelaySeconds.coerceAtLeast(0) * 1000L
        val lockAfterMs = if (awayByLaunch) maxOf(delayMs, LAUNCH_GRACE_MS) else delayMs
        if (SystemClock.elapsedRealtime() - since >= lockAfterMs) _locked.value = true
    }

    internal fun onPromptShown(enable: Boolean) {
        isPrompting = true
        enabling = enable
    }

    internal fun onAuthenticated() {
        if (enabling) prefs.update { it.copy(appLock = true) }
        isPrompting = false
        enabling = false
        _locked.value = false
    }

    internal fun onPromptClosed() {
        isPrompting = false
        enabling = false
        // The screen lock was removed while the app was locked.
        if (_locked.value && !lockEnabled()) _locked.value = false
    }

    /** The lock is on and can be unlocked; turns it off if the phone's screen lock was removed. */
    private fun lockEnabled(): Boolean {
        if (!prefs.current.appLock) return false
        if (isDeviceSecure()) return true
        prefs.update { it.copy(appLock = false) }
        return false
    }

    private companion object {
        /** How long a trip to a screen the app opened itself may last before it locks. */
        const val LAUNCH_GRACE_MS = 60_000L
    }
}

/**
 * Asks for fingerprint, face or the screen lock with androidx.biometric's [BiometricPrompt], for
 * [AppLock]. Create one per activity in `onCreate`: the prompt's result then reaches the new
 * activity after it is recreated (e.g. rotated) mid-prompt.
 */
class LockPrompt(private val activity: FragmentActivity, private val lock: AppLock) : UserCheck {

    private val _error = MutableStateFlow<String?>(null)

    /** Why the last attempt failed (the system's words), to show; `null` after a cancel. */
    val error: StateFlow<String?> = _error.asStateFlow()

    private val prompt = BiometricPrompt(
        activity,
        activity.mainExecutor,
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                _error.value = null
                val action = pendingAction
                pendingAction = null
                if (action != null) {
                    lock.onPromptClosed()
                    action()
                } else {
                    lock.onAuthenticated()
                }
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                pendingAction = null
                lock.onPromptClosed()
                _error.value = when (errorCode) {
                    BiometricPrompt.ERROR_USER_CANCELED,
                    BiometricPrompt.ERROR_CANCELED,
                    BiometricPrompt.ERROR_NEGATIVE_BUTTON,
                    -> null
                    else -> errString.toString()
                }
            }
        },
    )

    /** Shows the prompt: to unlock the app, or with [enable] to confirm turning the app lock on. */
    fun authenticate(enable: Boolean = false) {
        val appName = activity.getString(R.string.app_name)
        val title = if (enable) {
            activity.getString(R.string.app_lock_enable_title)
        } else {
            activity.getString(R.string.app_lock_prompt_title, appName)
        }
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(activity.getString(R.string.app_lock_prompt_subtitle))
            // Fingerprint or face, with the PIN, pattern or password as the way around (no
            // negative button then).
            .setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
            .setConfirmationRequired(false)
            .build()
        _error.value = null
        lock.onPromptShown(enable)
        prompt.authenticate(info)
    }

    /** What to do once the current prompt succeeds, for prompts other than the app lock's. */
    private var pendingAction: (() -> Unit)? = null

    /** Whether the phone has a screen lock, which [authenticateFor] needs. */
    fun canAuthenticate(): Boolean = lock.isDeviceSecure()

    override fun canCheck(): Boolean = canAuthenticate()

    override fun check(title: String, onSuccess: () -> Unit) = authenticateFor(title, onSuccess)

    /**
     * Asks for fingerprint, face or the screen lock with [title] (e.g. to open locked chats) and
     * runs [onSuccess] if the user passes. The app lock's state isn't touched.
     */
    fun authenticateFor(title: String, onSuccess: () -> Unit) {
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(activity.getString(R.string.app_lock_prompt_subtitle))
            .setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
            .setConfirmationRequired(false)
            .build()
        _error.value = null
        pendingAction = onSuccess
        // A prompt is up: leaving for the phone's screen-lock screen isn't a trip away.
        lock.onPromptShown(false)
        prompt.authenticate(info)
    }

    /** Forgets the last error (e.g. once the screen showing it is left). */
    fun clearError() {
        _error.value = null
    }
}
