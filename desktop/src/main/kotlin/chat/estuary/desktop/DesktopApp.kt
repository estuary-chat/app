package chat.estuary.desktop

import chat.estuary.ui.timeline.NoTranslator
import chat.estuary.media.NoTranscriber
import chat.estuary.notifications.NoChatWindows
import chat.estuary.notifications.MessageNotifier
import chat.estuary.media.DesktopMediaTools
import chat.estuary.ui.whatsapp.AlwaysConnected
import chat.estuary.prefs.KeyValueStore
import chat.estuary.app.AppRequests
import chat.estuary.app.AppRequestsState
import chat.estuary.app.AppServices
import chat.estuary.calls.CallRinger
import chat.estuary.calls.CoreCalls
import chat.estuary.resources.Res
import chat.estuary.resources.call_missed
import org.jetbrains.compose.resources.getString
import chat.estuary.core.CoreRuntime
import chat.estuary.media.DesktopAudioPlayer
import chat.estuary.media.DesktopVoiceRecorder
import chat.estuary.platform.DesktopPlatform
import chat.estuary.privacy.ChatLock
import chat.estuary.privacy.PasscodeLock
import chat.estuary.scheduled.ScheduledMessages
import chat.estuary.scheduled.TimerWakeups
import chat.estuary.reports.Crashes
import chat.estuary.updates.UpdateChecks
import chat.estuary.ui.timeline.Drafts
import chat.estuary.ui.timeline.PollDrafts
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import chat.estuary.core.InboxQuery
import chat.estuary.core.inboxFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import chat.estuary.prefs.AppPrefs
import chat.estuary.prefs.AppPrefsStore
import chat.estuary.prefs.PropertiesFileStore
import chat.estuary.ui.theme.AppearanceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** The desktop app's [AppServices]: one per process, like the Android app's EstuaryApplication. */
internal class DesktopApp : AppServices, AppRequests by AppRequestsState() {
    // First: the stores below are read while the app is set up. One store per file: two would
    // overwrite each other's changes.
    private val stores = java.util.concurrent.ConcurrentHashMap<String, PropertiesFileStore>()

    private fun store(name: String) = stores.getOrPut(name) { PropertiesFileStore(DesktopPaths.dataDir.resolve("$name.properties")) }

    /** Puts every settings change made so far in the files (they're written in the background). */
    fun flushStores() = stores.values.forEach { it.flush() }

    override val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    // With a keyboard always there, Enter sends (Shift+Enter: a new line), as desktop chat apps do.
    // The stores have Android's names: a backup's settings carry over either way.
    // Before the core: it starts straight away and reads them.
    override val prefs = AppPrefsStore(store("app_prefs"), AppPrefs(doubleTap = chat.estuary.prefs.DoubleTap.Reply), enterSendsWasOff = chat.estuary.prefs.EnterSends.Never)
    override val core: CoreRuntime = desktopCore(appScope) { prefs.prefs }
    override val appearance = AppearanceStore(store("appearance"))
    override val platform = DesktopPlatform(appScope, DesktopPaths.dataDir, DesktopPaths.cacheDir)

    // Desktop calls come later (see decisions.md): no call buttons until then.
    override val calls = CoreCalls(core, prefs, platform)
    override val phonebook: chat.estuary.contacts.Phonebook? = null
    /** The app lock and the check for locked chats: a passcode of Estuary's own. */
    val appLock by lazy { PasscodeLock(prefs, store("app_lock")) }

    override val platformSettings = DesktopPlatformSettings(this)
    override val backup: chat.estuary.backup.AppBackup? = DesktopBackup(this)
    override val qrScanner: chat.estuary.ui.create.QrScanner? = null
    // MapLibre where the window's drawing can host it (else plain, by itself).
    override val maps = DesktopMapViews(this)
    override val liveLocation = chat.estuary.ui.timeline.NoLiveLocation
    override val appVersion: String = desktopAppVersion()

    // Made by `python tools/gen_licenses.py desktop` before a release.
    override suspend fun openSourceNotices(): String? = withContext(Dispatchers.IO) {
        DesktopApp::class.java.getResourceAsStream("/licenses.json")?.use { it.readBytes().decodeToString() }
    }

    override val chatWindows = NoChatWindows

    override val connectionKeeper = AlwaysConnected

    override val releaseNotes = DesktopReleaseNotes

    override val crashes = Crashes(DesktopPaths.dataDir.resolve("last-crash.txt"))

    // Not in the app from the Microsoft Store, which updates it.
    override val updates = if (WindowsPackage.family == null) UpdateChecks(store(UpdateChecks.STORE), appVersion, core) else null

    override val audioPlayer = DesktopAudioPlayer(appScope, store("voice_player"))

    // In the core's cache, where it sends files from (as on Android).
    override fun voiceRecorder() = DesktopVoiceRecorder(DesktopPaths.cacheDir.resolve("core/outgoing"))

    override val mediaTools = DesktopMediaTools(DesktopPaths.cacheDir.resolve("core/outgoing"))

    override val transcriber = NoTranscriber

    override val translator = NoTranslator

    override val mediaViews = DesktopMediaViews
    override val drafts = Drafts(store("drafts"), store("drafts_html"))
    override val pollDrafts = PollDrafts(store("poll_drafts"))

    // Locked and unlocked with the passcode ([appLock], the window's UserCheck).
    override val chatLock = ChatLock(store("chat_lock"))

    // Sent while the app runs: a timer for the next one due.
    override val scheduled: ScheduledMessages by lazy {
        ScheduledMessages(store("scheduled_messages"), core, TimerWakeups(appScope) { scheduled.sendDue() })
    }

    /** Message notifications: the system's own (SystemNotifications), muted from the tray. */
    val notifications = DesktopNotifications(appScope, prefs, store("desktop"))

    /**
     * The unread chats and messages for the taskbar icon's count (TaskbarBadge.kt): chats with
     * unread messages, marked unread or invitations, muted and archived (low-priority) ones left
     * out. Collected only while the count shows: each change of the inbox reads every unread chat.
     */
    val unreadTotals: Flow<UnreadTotals> = flow {
        emitAll(core.get().inboxFlow(InboxQuery(unreadOnly = true), limit = Int.MAX_VALUE))
    }
        .map { page -> UnreadTotals.of(page.chats) }
        .catch { emit(UnreadTotals()) }
        .distinctUntilChanged()
        .flowOn(Dispatchers.Default)

    private val messageNotifier =
        MessageNotifier(core, notifications, visibleChats, prefs, isLocked = { chatLock.isLocked(it) })

    /** Calls ringing here: the ringing window (Main.kt), and a toast when one is missed. */
    val ringer = CallRinger(core, prefs, calls, appScope) { call ->
        notifications.toast(getString(Res.string.call_missed), call.callerName ?: call.chatName)
    }

    /**
     * Off until the user turns it on (Settings › MCP server). After everything it uses (the app
     * version, the app lock, the core): properties are set in order.
     */
    override val mcp = DesktopMcpHost(this)

    init {
        // However the app ends (the window, the tray, a restart, signing out of the computer): what
        // was changed last, like the draft the composer saves as it closes, is kept.
        Runtime.getRuntime().addShutdownHook(Thread { flushStores() })
        messageNotifier.start(appScope)
        ringer.start()
        scheduled.rearm()
        appScope.launch { scheduled.sendDue() }
        mcp.start()
    }

    override fun preferences(name: String): KeyValueStore = store(name)

    companion object {
        /** Settings files from before the stores took Android's names. Before any store opens. */
        fun migrateStores() {
            val old = DesktopPaths.dataDir.resolve("prefs.properties")
            val new = DesktopPaths.dataDir.resolve("app_prefs.properties")
            if (old.isFile && !new.exists()) old.renameTo(new)
        }
    }
}
