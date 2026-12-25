package chat.estuary

import chat.estuary.ui.settings.AndroidSettings
import chat.estuary.ui.timeline.AndroidMapViews
import chat.estuary.ui.timeline.MapViews
import chat.estuary.ui.timeline.LiveLocationSharing
import chat.estuary.service.LiveLocationService
import chat.estuary.backup.AndroidBackup
import chat.estuary.ui.create.AndroidQrScanner
import chat.estuary.ui.create.QrScanner
import chat.estuary.backup.AppBackup
import chat.estuary.ui.settings.PlatformSettings
import chat.estuary.ui.timeline.AndroidTranslator
import chat.estuary.ui.timeline.Translator
import chat.estuary.ui.media.AndroidMediaViews
import chat.estuary.ui.media.MediaViews
import chat.estuary.media.AndroidTranscriber
import chat.estuary.media.VoiceTranscriber
import androidx.core.graphics.drawable.IconCompat
import chat.estuary.notifications.AndroidChatWindows
import chat.estuary.notifications.ChatWindows
import chat.estuary.media.AndroidMediaTools
import chat.estuary.media.MediaTools
import chat.estuary.ui.whatsapp.ConnectionKeeper
import chat.estuary.diagnostics.LastExits
import chat.estuary.reports.Crashes
import chat.estuary.updates.ReleaseNotes
import chat.estuary.updates.UpdateChecks
import java.io.File
import chat.estuary.prefs.KeyValueStore
import chat.estuary.calls.CallNotifier
import chat.estuary.updates.WhatsNew
import chat.estuary.privacy.ChatLock
import android.app.Application
import chat.estuary.scheduled.AlarmWakeups
import chat.estuary.scheduled.ScheduledMessages
import chat.estuary.ui.timeline.Drafts
import chat.estuary.ui.timeline.PollDrafts
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.gif.AnimatedImageDecoder
import chat.estuary.contacts.PhonebookSync
import chat.estuary.prefs.AppPrefsStore
import chat.estuary.prefs.SharedPreferencesStore
import chat.estuary.privacy.AppLock
import chat.estuary.core.ChatRef
import chat.estuary.app.AppRequests
import chat.estuary.app.AppRequestsState
import chat.estuary.app.AppServices
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import chat.estuary.platform.AndroidPlatform
import chat.estuary.calls.AndroidCalls
import chat.estuary.calls.CallLauncher
import chat.estuary.core.AndroidCoreHolder
import chat.estuary.notifications.ChatNotifier
import chat.estuary.notifications.MessageNotifier
import chat.estuary.service.SyncService
import chat.estuary.core.CoreState
import chat.estuary.core.LockedChatsListener
import chat.estuary.core.NetworkKind
import kotlinx.coroutines.flow.combine
import android.util.Log
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import chat.estuary.ui.theme.AppearanceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import chat.estuary.media.AndroidVoiceRecorder
import chat.estuary.media.AudioPlayer
import chat.estuary.media.VoiceRecorder
import chat.estuary.media.VoicePlayer

class EstuaryApplication : Application(), SingletonImageLoader.Factory, AppServices, AppRequests by AppRequestsState() {

    /** Images for the whole app: animated GIF and WebP play (stickers, GIFs, emoji). */
    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            .components { add(AnimatedImageDecoder.Factory()) }
            .build()


    /** Lives as long as the process. */
    override val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Set up with the app (not lazily): it follows which activity is in front from the start. */
    override val platform: AndroidPlatform = AndroidPlatform(this, appScope)

    override val calls: CallLauncher by lazy { AndroidCalls(this, platform) }

    override val chatWindows: ChatWindows by lazy { AndroidChatWindows(this) }

    /** The Rust core. Its data lives in noBackupFilesDir: E2EE state must never be restored. */
    override val core: AndroidCoreHolder by lazy { AndroidCoreHolder(this, appScope) { prefs.prefs } }

    val notifier: ChatNotifier by lazy { ChatNotifier(this) }

    /** Voice notes and audio files, through the playback service. */
    val voicePlayer: VoicePlayer by lazy { VoicePlayer(this) }

    override val audioPlayer: AudioPlayer get() = voicePlayer

    override fun voiceRecorder(): VoiceRecorder = AndroidVoiceRecorder(this)

    override val mediaTools: MediaTools by lazy { AndroidMediaTools(this) }

    override val transcriber: VoiceTranscriber by lazy { AndroidTranscriber(this) }

    override val mediaViews: MediaViews = AndroidMediaViews

    override val translator: Translator by lazy { AndroidTranslator(this) }

    override val maps: MapViews by lazy { AndroidMapViews(this) }

    override val liveLocation: LiveLocationSharing = object : LiveLocationSharing {
        override val available: Boolean get() = true
        override val active get() = LiveLocationService.active
        override fun start(chat: ChatRef, durationMs: Long) = LiveLocationService.start(this@EstuaryApplication, chat, durationMs)
        override fun stop(chat: ChatRef) = LiveLocationService.stop(this@EstuaryApplication, chat)
    }

    /** Message notifications; run by [SyncService] while it is up. */
    val messageNotifier: MessageNotifier<IconCompat> by lazy { MessageNotifier(core, notifier, visibleChats, prefs, isLocked = { chatLock.isLocked(it) }) }

    /** Chat, media, notification, privacy and link preferences (Settings). */
    override val prefs: AppPrefsStore by lazy { AppPrefsStore(SharedPreferencesStore(getSharedPreferences("app_prefs", MODE_PRIVATE))) }

    /** This version's "what's new", once after updating. */
    val whatsNew: WhatsNew by lazy { WhatsNew(this) }

    override val releaseNotes: ReleaseNotes get() = whatsNew

    /** In the app's own files: read as the app starts, written as it fails. */
    override val crashes: Crashes by lazy { Crashes(File(filesDir, "last_crash.txt")) }

    /** Not in the app from Google Play, which updates it (and allows no other way). */
    override val updates: UpdateChecks? by lazy {
        val installer = runCatching { packageManager.getInstallSourceInfo(packageName).installingPackageName }.getOrNull()
        if (installer == PLAY_STORE) null else UpdateChecks(store(UpdateChecks.STORE), appVersion, core)
    }

    override val connectionKeeper: ConnectionKeeper = object : ConnectionKeeper {
        override fun hold() = SyncService.keepAlive(this@EstuaryApplication)
        override fun release(after: kotlin.time.Duration) = SyncService.release(this@EstuaryApplication, after)
    }

    /** The app lock (Settings › Privacy); created in [onCreate], on the main thread. */
    lateinit var appLock: AppLock
        private set

    /**
     * Chats that open only after unlocking (and leave the chat list and search). It locks again
     * when the app goes to the background: the observer that says so is added in [onCreate], on
     * the main thread (adding it from a notification's background thread once crashed the app).
     */
    override val chatLock: ChatLock by lazy { ChatLock(store("chat_lock")) }

    /** Names from the phone's contacts for WhatsApp people. */
    override val phonebook: PhonebookSync by lazy { PhonebookSync(this) }

    override val platformSettings: PlatformSettings by lazy { AndroidSettings(this) }

    override val backup: AppBackup by lazy { AndroidBackup(this) }

    override val qrScanner: QrScanner = AndroidQrScanner

    override val appVersion: String by lazy { runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull().orEmpty() }

    override suspend fun openSourceNotices(): String? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching { assets.open("licenses.json").bufferedReader().use { it.readText() } }.getOrNull()
    }

    /** Theme choices (color source); read by [chat.estuary.ui.theme.EstuaryTheme]. */
    override val drafts: Drafts by lazy { Drafts(store("drafts"), store("drafts_html")) }

    override val pollDrafts: PollDrafts by lazy { PollDrafts(store("poll_drafts")) }

    override val scheduled: ScheduledMessages by lazy { ScheduledMessages(store("scheduled_messages"), core, AlarmWakeups(this)) }

    override fun preferences(name: String): KeyValueStore = store(name)

    /** The shared preferences file [name] (the files the app has always used). */
    private fun store(name: String) = SharedPreferencesStore(getSharedPreferences(name, MODE_PRIVATE))

    override val appearance: AppearanceStore by lazy { AppearanceStore(SharedPreferencesStore(getSharedPreferences("appearance", MODE_PRIVATE))) }

    /**
     * WhatsApp's chat lock and Estuary's locked chats in step: chats locked there lock here, and
     * locking a WhatsApp chat here locks it there.
     */
    private fun followNetworkChatLocks() {
        chatLock.onChange = { chat, locked ->
            if (chat.network == NetworkKind.WHATS_APP) {
                appScope.launch {
                    runCatching { core.get().setChatLocked(chat, locked) }
                        .onFailure { Log.w("ChatLock", "cannot change the chat's lock on WhatsApp", it) }
                }
            }
        }
        appScope.launch {
            core.state
                .map { it is CoreState.Running }
                .distinctUntilChanged()
                .collectLatest { running ->
                    if (!running) return@collectLatest
                    val handle = core.get().subscribeLockedChats(object : LockedChatsListener {
                        override fun onLocked(accountId: String, chatIds: List<String>) {
                            chatLock.followNetwork(accountId, chatIds)
                        }
                    })
                    try {
                        awaitCancellation()
                    } finally {
                        handle.cancel()
                        handle.close()
                    }
                }
        }
    }

    override fun onCreate() {
        super.onCreate()
        platform.start()
        chat.estuary.diagnostics.MemoryReport.install(this, crashes)
        appScope.launch(Dispatchers.IO) { LastExits.look(this@EstuaryApplication, crashes, store("last_exits")) }
        // A backup being restored goes in place before anything opens the data it replaces.
        chat.estuary.backup.Backup.applyPendingRestore(this)
        notifier.createChannels()
        // Watches the process from the start: the app opens locked when the lock is on.
        appLock = AppLock(this, prefs)
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStop(owner: LifecycleOwner) = chatLock.relock()
        })
        followNetworkChatLocks()
        phonebook.start(appScope)
        // Matrix calls others start (rings only while Matrix calls are on).
        CallNotifier.start(this)
        // Alarms don't survive a reboot (or an app update): set the next scheduled message's.
        scheduled.rearm()
        appScope.launch { scheduled.sendDue() }
        // Notifications run with the app, not only with the background connection: push (Matrix)
        // can wake the app without it.
        messageNotifier.start(appScope)
        chat.estuary.push.Push.follow(this)
        // Push for Matrix, as the preference says, set up again when the accounts change.
        appScope.launch {
            combine(
                core.state.map { state -> (state as? CoreState.Running)?.accounts.orEmpty().filter { it.network == NetworkKind.MATRIX }.map { it.id }.toSet() },
                prefs.prefs.map { it.pushDelivery },
            ) { matrix, delivery -> matrix to delivery }
                .distinctUntilChanged()
                .collectLatest { (matrix, _) ->
                    if (matrix.isNotEmpty()) { val _ = runCatching { chat.estuary.push.Push.sync(this@EstuaryApplication) } }
                }
        }
        // Keep the connections open while needed: any WhatsApp account (it has no push), or
        // Matrix without working push (e.g. right after the first sign-in). Starting it only works
        // while the app is in the foreground; boot and the system's restarts of the sticky service
        // cover the rest.
        appScope.launch {
            combine(core.state, chat.estuary.push.Push.ready) { state, _ ->
                (state as? CoreState.Running)?.accounts?.let { chat.estuary.push.Push.connectionNeeded(it) }
            }
                .distinctUntilChanged()
                .collect { needed ->
                    when (needed) {
                        true -> SyncService.start(this@EstuaryApplication)
                        false -> SyncService.stop(this@EstuaryApplication)
                        null -> {}
                    }
                }
        }
    }

    private companion object {
        const val PLAY_STORE = "com.android.vending"
    }
}
