package chat.estuary.app

import chat.estuary.ui.timeline.Translator
import chat.estuary.ui.timeline.MapViews
import chat.estuary.ui.timeline.LiveLocationSharing
import chat.estuary.contacts.Phonebook
import chat.estuary.ui.create.QrScanner
import chat.estuary.backup.AppBackup
import chat.estuary.ui.settings.PlatformSettings
import chat.estuary.ui.media.MediaViews
import chat.estuary.media.VoiceTranscriber
import chat.estuary.notifications.ChatWindows
import chat.estuary.media.MediaTools
import androidx.compose.runtime.staticCompositionLocalOf
import chat.estuary.calls.CallLauncher
import chat.estuary.core.CoreHolder
import chat.estuary.ui.whatsapp.ConnectionKeeper
import chat.estuary.reports.Crashes
import chat.estuary.updates.ReleaseNotes
import chat.estuary.updates.UpdateChecks
import chat.estuary.media.AudioPlayer
import chat.estuary.media.VoiceRecorder
import chat.estuary.platform.Platform
import chat.estuary.prefs.AppPrefsStore
import chat.estuary.prefs.KeyValueStore
import chat.estuary.privacy.ChatLock
import chat.estuary.scheduled.ScheduledMessages
import chat.estuary.ui.timeline.Drafts
import chat.estuary.ui.timeline.PollDrafts
import chat.estuary.ui.theme.AppearanceStore
import kotlinx.coroutines.CoroutineScope

/**
 * What the shared UI gets from the app it runs in (the Android app's EstuaryApplication, the
 * desktop app's own): the core, app-wide state and preferences. Screens read it from [LocalApp].
 * The [AppRequests] part is the same everywhere: apps delegate it to an [AppRequestsState].
 */
interface AppServices : AppRequests {
    val core: CoreHolder

    /** Lives as long as the app: for work that must finish even if the screen goes away. */
    val appScope: CoroutineScope

    val prefs: AppPrefsStore

    /**
     * A small store of settings named [name] (Android: the shared preferences file of that name,
     * as the app has always used; the desktop: a properties file). Same name, same store.
     */
    fun preferences(name: String): KeyValueStore

    /** How the app looks (theme, colours, fonts): per device. */
    val appearance: AppearanceStore

    /** Toasts, the clipboard, the share sheet: what the system does for the app. */
    val platform: Platform

    /** Unsent messages, by chat. */
    val drafts: Drafts

    /** Unsent polls, by chat. */
    val pollDrafts: PollDrafts

    /** Messages to send later, and their sending. */
    val scheduled: ScheduledMessages

    /** Chats locked on this device, and whether they're unlocked now. */
    val chatLock: ChatLock

    /** Voice notes and audio messages, one at a time. */
    val audioPlayer: AudioPlayer

    /** Preparing pictures and files before they're sent. */
    val mediaTools: MediaTools

    /** Videos, Lottie stickers and PDF pages, drawn the app's own way. */
    val mediaViews: MediaViews

    /** Maps of shared places and live locations. */
    val maps: MapViews

    /** Sharing the device's location live with chats. */
    val liveLocation: LiveLocationSharing

    /** Translating messages, where it can. */
    val translator: Translator

    /** Voice notes to text on the device, where it can. */
    val transcriber: VoiceTranscriber

    /** A new voice note recorder (the composer keeps one while it's shown). */
    fun voiceRecorder(): VoiceRecorder

    /** Keeps the app connected off screen while something must not drop (WhatsApp pairing). */
    val connectionKeeper: ConnectionKeeper

    /** This version's "What's new". */
    val releaseNotes: ReleaseNotes

    /** The app's last failure, to offer a bug report for. */
    val crashes: Crashes

    /** Looking for newer versions; `null` where a store updates the app. */
    val updates: UpdateChecks?

    /** Chats on their own (Android's bubbles) and their notifications. */
    val chatWindows: ChatWindows

    /** Starting calls ([chat.estuary.calls.NoCalls] where the app can't place them yet). */
    val calls: CallLauncher

    /** Names from the device's contacts; `null` where there are none (the desktop). */
    val phonebook: Phonebook?

    /** Backing up and restoring everything; `null` where the app can't yet (the desktop). */
    val backup: AppBackup?

    /** This version's name, as About shows it ("0.6.0"). */
    val appVersion: String

    /** The open-source notices (the JSON tools/gen_licenses.py writes); `null` if missing. */
    suspend fun openSourceNotices(): String?

    /** Reading QR codes with the camera; `null` where there's no camera to use (the desktop). */
    val qrScanner: QrScanner?

    /** Settings rows only this platform has. */
    val platformSettings: PlatformSettings

    /** The MCP server for AI assistants (Settings › MCP server); `null` where there's none (Android). */
    val mcp: chat.estuary.mcp.McpHost? get() = null
}

/** The [AppServices] of the running app; provided at the root of every window. */
val LocalApp = staticCompositionLocalOf<AppServices> { error("No AppServices provided at the root of the UI") }
