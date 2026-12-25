package chat.estuary.desktop

import chat.estuary.widgets.LocalWidgetWindow
import androidx.compose.runtime.CompositionLocalProvider
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.memory.MemoryCache
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import dev.nucleusframework.tray.Tray
import chat.estuary.ui.common.UiText
import chat.estuary.platform.localDayTimeText
import chat.estuary.resources.tray_mute
import chat.estuary.resources.tray_mute_8_hours
import chat.estuary.resources.tray_mute_hour
import chat.estuary.resources.tray_mute_tomorrow
import chat.estuary.resources.tray_muted_until
import chat.estuary.resources.tray_unmute
import androidx.compose.ui.window.LocalWindowExceptionHandlerFactory
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.isTraySupported
import androidx.compose.ui.window.rememberWindowState
import chat.estuary.app.LocalApp
import chat.estuary.platform.SystemAccent
import chat.estuary.platform.ToastHost
import chat.estuary.resources.Res
import chat.estuary.resources.app_name
import chat.estuary.resources.tray_hint_text
import chat.estuary.resources.tray_hint_title
import chat.estuary.resources.tray_open
import chat.estuary.resources.tray_quit
import chat.estuary.ui.EstuaryApp
import org.maplibre.compose.map.ProvideDesktopMapPresentationHost
import org.maplibre.compose.map.rememberDesktopAwtMapPresentationHost
import chat.estuary.privacy.PasscodeLockHost
import chat.estuary.resources.tray_lock
import androidx.compose.runtime.collectAsState
import chat.estuary.ui.common.shortcutFor
import chat.estuary.ui.theme.EstuaryTheme
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.decodeToSvgPainter
import org.jetbrains.compose.resources.stringResource
import java.awt.Toolkit

/** How much of decoded pictures stays in memory (Coil's cache). */
private const val IMAGE_MEMORY_BYTES = 96L * 1024 * 1024

@OptIn(ExperimentalComposeUiApi::class) // LocalWindowExceptionHandlerFactory
fun main(args: Array<String>) {
    // Started by an MCP client (Claude Desktop): only passes messages to the running app.
    if (McpBridge.FLAG in args) {
        System.setProperty("apple.awt.UIElement", "true")
        McpBridge.run()
        return
    }
    // Linux: AWT names every window after the thread that starts it, and docks find the app's menu
    // entry (its icon) by that name. So from here: the main class, as the entry says (LinuxMenuTask).
    if (!DesktopPaths.isWindows && !DesktopPaths.isMac) { val _ = Toolkit.getDefaultToolkit() }
    useBundledCore()
    // Windows: Explorer's own file dialogs, not AWT's old one.
    if (DesktopPaths.isWindows) chat.estuary.platform.FileDialogs.native = WindowsFileDialogs
    // The accent colour, for the first theme: no program is started for it on this thread.
    if (DesktopPaths.isWindows) SystemAccent.native = ::windowsAccentColor else SystemAccent.prepare()
    // Started again after a restore: the old process holds the single-instance lock until it ends.
    args.indexOf(DesktopBackup.AFTER_PID).takeIf { it >= 0 }?.let { args.getOrNull(it + 1)?.toLongOrNull() }?.let { pid ->
        ProcessHandle.of(pid).ifPresent { old -> val _ = runCatching { old.onExit().get(15, java.util.concurrent.TimeUnit.SECONDS) } }
    }
    // A second launch shows the running Estuary's window instead.
    val activations = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    if (!SingleInstance.acquire(DesktopPaths.dataDir) { activations.tryEmit(Unit) }) return
    // Decoded pictures kept in memory. Coil's default is 15% of the largest heap the JVM may take
    // (about 600 MB on a 16 GB computer), in native memory that the heap limit doesn't hold back,
    // for an app that stays in the tray all day.
    SingletonImageLoader.setSafe { context ->
        ImageLoader.Builder(context)
            .memoryCache { MemoryCache.Builder().maxSizeBytes(IMAGE_MEMORY_BYTES).build() }
            .build()
    }
    // Before anything opens the data.
    DesktopBackup.applyPendingRestore()
    DesktopApp.migrateStores()
    // Starting at login, if it's on, with this launcher when the one it named is gone (moved).
    StartAtLogin.refresh()
    // The system's notifications, and on Windows the app's identity: before any window opens.
    SystemNotifications.prepare()
    val app = DesktopApp()
    val errors = WindowErrors(DesktopPaths.dataDir.resolve("core/logs/window-errors.log"), app.crashes) { it === app.platform.window }
    application {
        val icon = remember { estuaryIcon() }
        val name = stringResource(Res.string.app_name)
        // With a tray icon, closing the window keeps Estuary running there (messages still
        // arrive and notify); without one (some Linux desktops), closing quits.
        val inTray = isTraySupported
        // Started with the computer: only in the tray until opened.
        var shown by remember { mutableStateOf(!inTray || StartAtLogin.BACKGROUND !in args) }
        val hintTitle = stringResource(Res.string.tray_hint_title)
        val hintText = stringResource(Res.string.tray_hint_text)
        val showWindow: () -> Unit = {
            shown = true
            app.platform.window?.run { if (isMinimized()) restore(); toFront() }
        }
        LaunchedEffect(Unit) { activations.collect { showWindow() } }
        val quit: () -> Unit = {
            // A call is left first, so the others see this device go (briefly: quitting waits).
            app.calls.leaveForQuit()?.let { leaving -> runBlocking { withTimeoutOrNull(3_000) { leaving.join() } } }
            exitApplication()
        }

        val prefs by app.prefs.prefs.collectAsState()
        val passcodeSet by app.appLock.passcodeSet.collectAsState()
        val lockable = prefs.appLock && passcodeSet
        LaunchedEffect(Unit) {
            // A click on a notification: the window, at its chat (or the latest chat notified).
            app.notifications.onOpen = { target ->
                showWindow()
                (target ?: app.notifications.takeLatest())?.let(app::requestOpenChat)
            }
            // One the system couldn't show: in the window.
            app.notifications.fallback = { toast ->
                app.platform.toast(UiText.Plain(if (toast.text.isEmpty()) toast.title else "${toast.title}: ${toast.text}"))
            }
        }
        if (inTray) {
            val mutedUntil by app.notifications.mutedUntil.collectAsState()
            val labels = TrayLabels(
                open = stringResource(Res.string.tray_open),
                mute = stringResource(Res.string.tray_mute),
                hour = stringResource(Res.string.tray_mute_hour),
                eightHours = stringResource(Res.string.tray_mute_8_hours),
                tomorrow = stringResource(Res.string.tray_mute_tomorrow),
                mutedUntil = if (mutedUntil > 0) stringResource(Res.string.tray_muted_until, localDayTimeText(mutedUntil)) else "",
                unmute = stringResource(Res.string.tray_unmute),
                lock = stringResource(Res.string.tray_lock),
                quit = stringResource(Res.string.tray_quit),
            )
            // The system's own tray menu (Nucleus): Windows', the Linux desktop's (StatusNotifierItem),
            // the macOS menu bar's.
            Tray(
                icon = icon,
                tooltip = name,
                // A click on the icon: the window, at the latest chat notified.
                primaryAction = { app.notifications.onOpen(null) },
                menuContent = {
                    Item(labels.open, onClick = showWindow)
                    if (mutedUntil > 0) {
                        Item(labels.mutedUntil, isEnabled = false)
                        Item(labels.unmute, onClick = app.notifications::unmute)
                    } else {
                        SubMenu(labels.mute) {
                            Item(labels.hour) { app.notifications.mute(System.currentTimeMillis() + HOUR_MS) }
                            Item(labels.eightHours) { app.notifications.mute(System.currentTimeMillis() + 8 * HOUR_MS) }
                            Item(labels.tomorrow) { app.notifications.mute(tomorrowMorning()) }
                        }
                    }
                    if (lockable) Item(labels.lock, onClick = app.appLock::lockNow)
                    Divider()
                    Item(labels.quit, onClick = quit)
                },
            )
        }

        // Wide enough for the chat list beside a chat (list–detail), like a tablet.
        val state = rememberWindowState(size = DpSize(1100.dp, 760.dp))
        // Out of sight (in the tray, minimised) long enough, the app lock locks again.
        LaunchedEffect(shown, state.isMinimized) { app.appLock.onShown(shown && !state.isMinimized) }
        // In the tray: the pictures decoded for the window go (they're decoded again when it's back).
        LaunchedEffect(shown) {
            if (!shown) SingletonImageLoader.get(PlatformContext.INSTANCE).memoryCache?.clear()
        }
        CompositionLocalProvider(LocalWindowExceptionHandlerFactory provides errors) {
            // Opened anew after a failure in it (WindowErrors), at the same place.
            key(errors.generation) {
                Window(
                    onCloseRequest = {
                        if (!inTray) {
                            quit()
                        } else {
                            shown = false
                            // Once: where Estuary went.
                            val desktop = app.preferences("desktop")
                            if (!desktop.getBoolean(TRAY_HINT_SHOWN, false)) {
                                desktop.edit { putBoolean(TRAY_HINT_SHOWN, true) }
                                app.notifications.hint(hintTitle, hintText)
                            }
                        }
                    },
                    visible = shown,
                    state = state,
                    title = name,
                    icon = icon,
                    // Keyboard shortcuts, before the focused field sees the keys (ui/common/Shortcuts.kt).
                    onPreviewKeyEvent = { event -> shortcutFor(event)?.let { app.onShortcut(it) } != null },
                ) {
                    window.minimumSize = java.awt.Dimension(420, 560)
                    app.platform.window = window
                    chat.estuary.platform.FileDialogs.owner = window
                    TaskbarBadgeEffect(app, window, shown)
                    // MapLibre's maps draw into this window's GPU surface.
                    ProvideDesktopMapPresentationHost(rememberDesktopAwtMapPresentationHost(window)) {
                    // LocalWidgetWindow: widget pages are laid over this window (EmbeddedWidgetPage).
                    CompositionLocalProvider(LocalApp provides app, LocalWidgetWindow provides window) {
                        EstuaryTheme {
                            WindowFrameColors()
                            ToastHost(app.platform.toasts) {
                                PasscodeLockHost(app.appLock) { EstuaryApp() }
                            }
                        }
                    }
                    }
                }
            }
            CallWindow(app, icon)
            RingingWindow(app, icon)
            McpApprovalWindow(app, icon)
            // Chats popped out of the main window.
            val chatWindows by app.platform.openChatWindows.collectAsState()
            chatWindows.forEach { target ->
                key(target.chat) { ChatWindow(app, target, icon, onClose = { app.platform.closeChatWindow(target.chat) }) }
            }
        }
    }
}

private const val TRAY_HINT_SHOWN = "tray_hint_shown"

private const val HOUR_MS = 3_600_000L

/** The tray menu's texts (its builder isn't composable, so they're read before it). */
private class TrayLabels(
    val open: String,
    val mute: String,
    val hour: String,
    val eightHours: String,
    val tomorrow: String,
    val mutedUntil: String,
    val unmute: String,
    val lock: String,
    val quit: String,
)

/** 8 in the morning tomorrow, the computer's time. */
private fun tomorrowMorning(): Long =
    java.time.LocalDate.now().plusDays(1).atTime(8, 0)
        .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()

/**
 * The packaged app carries the Rust core among its resources (see desktop/build.gradle.kts): JNA
 * looks there, unless told otherwise (runs from Gradle point it at the core :bindings built).
 * Before anything touches JNA, which reads the path once.
 */
private fun useBundledCore() {
    if (System.getProperty("jna.library.path") != null) return
    val resources = System.getProperty("compose.application.resources.dir") ?: return
    if (java.io.File(resources, System.mapLibraryName("estuary_core")).isFile) {
        System.setProperty("jna.library.path", resources)
    }
}

/** Windows' accent colour, as its registry has it (0xAABBGGRR). */
private fun windowsAccentColor(): Int? = runCatching {
    Advapi32Util.registryGetIntValue(WinReg.HKEY_CURRENT_USER, "Software\\Microsoft\\Windows\\DWM", "AccentColor")
}.getOrNull()

internal fun java.awt.Window.isMinimized() = this is java.awt.Frame && extendedState and java.awt.Frame.ICONIFIED != 0

internal fun java.awt.Window.restore() {
    if (this is java.awt.Frame) extendedState = extendedState and java.awt.Frame.ICONIFIED.inv()
}

/** Estuary's mark (the website's icon), for the window, the taskbar, the tray and notifications. */
internal fun estuaryIcon(): Painter =
    checkNotNull(DesktopApp::class.java.getResourceAsStream("/estuary.svg")) { "estuary.svg missing" }
        .use { it.readBytes().decodeToSvgPainter(Density(1f)) }
