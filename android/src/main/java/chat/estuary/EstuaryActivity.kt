package chat.estuary

import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.KeyboardShortcutInfo
import android.view.Menu
import android.view.WindowManager
import chat.estuary.resources.Res
import chat.estuary.resources.app_name
import chat.estuary.resources.shortcuts_list
import chat.estuary.resources.shortcuts_new_chat
import chat.estuary.resources.shortcuts_next_chat
import chat.estuary.resources.shortcuts_next_unread
import chat.estuary.resources.shortcuts_regions
import chat.estuary.resources.shortcuts_search
import chat.estuary.resources.shortcuts_search_chat
import chat.estuary.resources.shortcuts_settings
import chat.estuary.ui.common.shortcutFor
import org.jetbrains.compose.resources.StringResource
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import chat.estuary.app.LocalApp
import chat.estuary.prefs.AppPrefs
import chat.estuary.privacy.AppLockHost
import chat.estuary.privacy.LockPrompt
import chat.estuary.ui.common.AppLinks
import chat.estuary.ui.theme.EstuaryTheme
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * What the app's screens ([MainActivity], [BubbleActivity]) share: the theme, links opened per
 * [AppPrefs.linksInApp] ([AppLinks]), the app lock ([AppLockHost]), and no screenshots while
 * [AppPrefs.blockScreenshots] is on. A [FragmentActivity] because androidx.biometric's prompt
 * needs one; Compose doesn't mind.
 */
abstract class EstuaryActivity : FragmentActivity() {

    protected val app: EstuaryApplication get() = application as EstuaryApplication

    private lateinit var lockPrompt: LockPrompt

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lockPrompt = LockPrompt(this, app.appLock)
        followWindowPrefs()
    }

    /** Shows [content] in the app's theme, behind the app lock, with the app's link handling. */
    protected fun setAppContent(content: @Composable () -> Unit) {
        setContent {
            CompositionLocalProvider(LocalApp provides app) {
                EstuaryTheme {
                    AppLinks {
                        AppLockHost(app.appLock, lockPrompt, content)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        app.appLock.onScreenResumed()
    }

    /** The window handles its own changes (the manifest): moved to another display, DeX turned on or off. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        app.platform.screenChanged(this)
    }

    /**
     * A hardware keyboard's keys (DeX, Smart Connect, a keyboard on the phone): the app's
     * shortcuts first, as the desktop window takes them before the focused field does; then the
     * screen; then Esc nobody took means back.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        shortcutFor(androidx.compose.ui.input.key.KeyEvent(event))?.let { shortcut ->
            app.onShortcut(shortcut)
            return true
        }
        if (super.dispatchKeyEvent(event)) return true
        if (event.keyCode == KeyEvent.KEYCODE_ESCAPE && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            onBackPressedDispatcher.onBackPressed()
            return true
        }
        return false
    }

    /** The app's shortcuts in the system's list of them (Meta+/ with a keyboard). */
    override fun onProvideKeyboardShortcuts(data: MutableList<KeyboardShortcutGroup>, menu: Menu?, deviceId: Int) {
        super.onProvideKeyboardShortcuts(data, menu, deviceId)
        fun key(label: StringResource, code: Int, modifiers: Int) = KeyboardShortcutInfo(sharedString(label), code, modifiers)
        val ctrl = KeyEvent.META_CTRL_ON
        data += KeyboardShortcutGroup(
            sharedString(Res.string.app_name),
            listOf(
                key(Res.string.shortcuts_search, KeyEvent.KEYCODE_K, ctrl),
                key(Res.string.shortcuts_search_chat, KeyEvent.KEYCODE_F, ctrl),
                key(Res.string.shortcuts_new_chat, KeyEvent.KEYCODE_N, ctrl),
                key(Res.string.shortcuts_settings, KeyEvent.KEYCODE_COMMA, ctrl),
                key(Res.string.shortcuts_next_chat, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.META_ALT_ON),
                key(Res.string.shortcuts_next_unread, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.META_ALT_ON or KeyEvent.META_SHIFT_ON),
                key(Res.string.shortcuts_regions, KeyEvent.KEYCODE_F6, 0),
                key(Res.string.shortcuts_list, KeyEvent.KEYCODE_SLASH, ctrl),
            ),
        )
    }

    /**
     * Every activity start from here (pickers, the camera, links, the share sheet; `startActivity`
     * ends up here too) tells the app lock that a trip away is the app's own doing.
     */
    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        app.appLock.onLaunchedOther()
        super.startActivityForResult(intent, requestCode, options)
    }

    /**
     * Applies the preferences that belong to the window, now (before the first frame) and on
     * every change: FLAG_SECURE (no screenshots, screen recording or recent-apps preview) for
     * [AppPrefs.blockScreenshots]; with the app lock on, no recent-apps preview either
     * (Android 13+), so the last chat doesn't show there while the app is locked.
     */
    private fun followWindowPrefs() {
        lifecycleScope.launch {
            app.prefs.prefs
                .map { it.blockScreenshots to it.appLock }
                .distinctUntilChanged()
                .collect { (secure, locking) ->
                    if (secure) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setRecentsScreenshotEnabled(!locking)
                }
        }
    }
}
