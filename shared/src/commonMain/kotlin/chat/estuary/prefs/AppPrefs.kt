package chat.estuary.prefs

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** When media downloads by itself. */
enum class AutoDownload {
    /** Never: tap to download. */
    Never,

    /** On Wi-Fi (and other unmetered networks) only. */
    WifiOnly,

    /** On any network. */
    Always,
}

/** Which reactions to the user's messages notify. */
enum class ReactionNotifications {
    /** In every chat. */
    All,

    /** In direct (one-to-one) chats only. */
    DirectOnly,

    /** Never. */
    Off,
}

/** The tab the app opens on. */
enum class StartTab { Chats, Spaces }

/**
 * What the desktop app's taskbar (or Dock) icon shows while there are unread chats, muted and
 * archived ones left out. Where the system shows only numbers (Linux), [Dot] shows the chats.
 */
enum class TaskbarBadge { UnreadChats, UnreadMessages, Dot, Off }

/** The order of the Spaces tab. */
enum class SpaceSort {
    /** The space with the latest message in any of its chats first. */
    Recent,

    /** By name. */
    Alphabetical,
}

/**
 * The user's own [label] and [color] (an index into the app's account colours) for an account,
 * to tell it from their other accounts on the same network. `null`: the default.
 */
data class AccountLook(val label: String? = null, val color: Int? = null)

/**
 * How Matrix messages reach the phone while Estuary isn't open. WhatsApp always needs the
 * background connection (it has no push for linked devices).
 */
enum class PushDelivery {
    /** Google's Firebase Cloud Messaging (needs Google Play services). */
    Firebase,

    /** A UnifiedPush distributor the user installed (ntfy and others). */
    UnifiedPush,

    /** No push: the background connection, always on. */
    Connection,
}

/** What swiping a chat in the list does (like swiping mail in an email app). */
enum class SwipeAction {
    None,

    /** Marks it read, or unread. */
    ReadUnread,

    /** Low priority (Matrix) / archive (WhatsApp), or back. */
    Archive,

    /** Favourite (Matrix) / pin (WhatsApp), or back. */
    Pin,

    /** Mutes it, or unmutes. */
    Mute,

    /** Calls (a Matrix call, or a WhatsApp call the first way its call button offers). */
    Call,
}

/** Which way a message is swiped to reply to it. */
enum class ReplySwipe { Left, Right, Off }

/** What a double tap (or double click) on a message does. */
enum class DoubleTap {
    Nothing,

    /** Replies to it. */
    Reply,

    /** Reacts with the first quick reaction. */
    React,
}

/**
 * What the call button of a direct WhatsApp chat offers: a call in Estuary ([Voice], [Video]),
 * handing the call to the WhatsApp app, or a phone call to the number. With one, the button
 * does it at once; with several, it asks.
 */
enum class WhatsAppCallOption {
    /** A voice call made in Estuary. */
    Voice,

    /** A video call made in Estuary. */
    Video,

    /** The WhatsApp app (its call itself when possible, else the chat). */
    WhatsApp,

    /** The phone app, with the person's number. */
    Phone,
}

/** How the call screen lays out who's in the call (chosen in the call screen). */
enum class CallLayoutMode {
    /**
     * One other person large, our own tile small over them; with more people a grid, unless
     * someone shares their screen (then it's large and the others are in a strip).
     */
    Auto,

    /** One person large (pinned, sharing their screen or speaking), the others in a strip. */
    Spotlight,

    /** Everyone the same size, ourselves too. */
    Grid,
}

/** Where our own small tile rests in a call (the user drags it to one); physical, not mirrored. */
enum class CallCorner { TopLeft, TopRight, BottomLeft, BottomRight }

/** Whether WhatsApp calls are made (and ring) in Estuary: its voice or video call is offered. */
val AppPrefs.whatsAppCallsInEstuary: Boolean
    get() = WhatsAppCallOption.Voice in whatsAppCallOptions || WhatsAppCallOption.Video in whatsAppCallOptions

/**
 * The app's preferences that aren't about looks ([chat.estuary.ui.theme.Appearance]) or one
 * account. Per device. Read them through [AppPrefsStore.prefs]; change them with
 * [AppPrefsStore.update].
 */
data class AppPrefs(
    // --- Chats ---
    /** When the keyboard's Enter key sends (else it starts a new line). */
    val enterSends: EnterSends = EnterSends.Automatic,
    /** Swiping a message this way replies to it. */
    val replySwipe: ReplySwipe = ReplySwipe.Left,
    /** How far a message is swiped to reply, in dp ([REPLY_SWIPE_RANGE]). */
    val replySwipeDistance: Int = 44,
    /** How far a chat in the list is swiped for its action, in dp ([CHAT_SWIPE_RANGE]). */
    val chatSwipeDistance: Int = 72,
    /** A tick when a swipe has gone far enough. */
    val swipeVibration: Boolean = true,
    val doubleTap: DoubleTap = DoubleTap.Nothing,
    /** Joins, leaves, name changes and other room and group events in the timeline. */
    val showRoomEvents: Boolean = true,
    /**
     * Matrix messages the app can't show (unknown kinds) appear as a note; else they're left out.
     * Those that couldn't be decrypted always show.
     */
    val showUnsupportedMatrix: Boolean = false,
    /** The same for WhatsApp's; those only the phone can show always show. */
    val showUnsupportedWhatsApp: Boolean = true,
    /** With [showUnsupportedMatrix]: not the data of widgets the user let read or send it. */
    val hideWidgetData: Boolean = true,
    /**
     * Matrix: kinds of messages never shown as unsupported (what their types start with): other
     * apps' and widgets' own data. The core goes by them too.
     */
    val hiddenEventTypes: List<String> = DEFAULT_HIDDEN_TYPES,
    /** A message of only a few emoji shows them large. */
    val largeEmoji: Boolean = true,
    /** A switch in the forward dialog: mark forwarded messages as forwarded (default on). */
    val markForwarded: Boolean = true,
    /** Opening a chat with unread messages starts at the first unread one (else at the newest). */
    val jumpToUnread: Boolean = true,
    /** Shared places show a small map (OpenStreetMap's tiles, fetched from its servers). */
    val mapPreviews: Boolean = true,
    /** How Matrix messages arrive while Estuary isn't open ([PushDelivery]). */
    val pushDelivery: PushDelivery = PushDelivery.Firebase,

    // --- Media ---
    val autoDownloadPhotos: AutoDownload = AutoDownload.Always,
    val autoDownloadVideos: AutoDownload = AutoDownload.WifiOnly,
    val autoDownloadFiles: AutoDownload = AutoDownload.WifiOnly,
    /** Photos are sent in full quality unless the user switches it off when sending. */
    val sendHd: Boolean = false,
    /** Received photos and videos are copied to the gallery once downloaded. */
    val saveToGallery: Boolean = false,

    // --- Notifications ---
    /** Notifications say who wrote, not what. */
    val hideNotificationText: Boolean = false,
    /** Group chats notify only for messages that mention the user (or reply to them). */
    val groupsMentionsOnly: Boolean = false,
    /** Someone reacting to the user's message notifies ("Alice reacted 👍 to …"). */
    val reactionNotifications: ReactionNotifications = ReactionNotifications.DirectOnly,

    // --- Privacy ---
    /** No screenshots or screen recording, and a blank preview in recent apps. */
    val blockScreenshots: Boolean = false,
    /** Asks keyboards not to learn from what's typed. */
    val incognitoKeyboard: Boolean = false,
    /** Unlock with fingerprint, face or the screen lock to open the app. */
    val appLock: Boolean = false,
    /** How long the app may be in the background before it locks again, in seconds (0: at once). */
    val appLockDelaySeconds: Int = 60,

    // --- Links ---
    /** Web links open in a tab inside the app (Custom Tabs) instead of the browser app. */
    val linksInApp: Boolean = true,
    /** WhatsApp: messages with a link are sent with a preview of it. */
    val sendLinkPreviews: Boolean = true,
    /** WhatsApp links (wa.me, group invites) open in the browser instead of in Estuary. */
    val whatsAppLinksInBrowser: Boolean = false,

    // --- Calls ---
    /**
     * What a direct WhatsApp chat's call button offers (calls in Estuary by default, since
     * 0.3.2). Never empty.
     */
    val whatsAppCallOptions: Set<WhatsAppCallOption> = setOf(WhatsAppCallOption.Voice, WhatsAppCallOption.Video),
    /**
     * With WhatsApp calls in Estuary: calls ring here even when the WhatsApp app is on the
     * phone (it rings too). Off: they ring here only without the WhatsApp app.
     */
    val whatsAppRingWithApp: Boolean = false,
    /** Matrix calls (MatrixRTC): the call button in Matrix rooms, and ringing. */
    val matrixCalls: Boolean = true,
    /** The call screen's layout. */
    val callLayout: CallLayoutMode = CallLayoutMode.Auto,
    /** The corner our own small tile rests in during calls. */
    val callSelfCorner: CallCorner = CallCorner.BottomRight,

    // --- Start-up and looks ---
    val startTab: StartTab = StartTab.Chats,
    /** Swiping a chat to the right (towards the end). */
    val swipeRight: SwipeAction = SwipeAction.ReadUnread,
    /** Swiping a chat to the left (towards the start). */
    val swipeLeft: SwipeAction = SwipeAction.Archive,
    /** Favourites (Matrix tag / WhatsApp pin) stay at the top of the Chats list. */
    val pinFavourites: Boolean = true,
    /** Chats in a space (Matrix) or community (WhatsApp) show it in the chat list, like WhatsApp. */
    val showChatSpace: Boolean = true,
    /**
     * WhatsApp Status: contacts' status updates in a strip at the top of the Chats list, and
     * posting your own. Off until turned on: until then status updates aren't kept at all.
     */
    val whatsAppStatus: Boolean = false,
    /**
     * WhatsApp Channels: the channels the user follows show in the Chats list (with a filter of
     * their own). Off until turned on: until then nothing about channels is fetched.
     */
    val whatsAppChannels: Boolean = false,
    /**
     * WhatsApp: clearing and deleting chats (and messages deleted for yourself) go both ways
     * between Estuary and the phone; Clear chat and Delete chat show in chat info. Off until
     * turned on while Estuary is in testing: a mistake there deletes messages.
     */
    val whatsAppSyncDeletes: Boolean = false,
    /** The desktop: the unread count on the taskbar icon. */
    val taskbarBadge: TaskbarBadge = TaskbarBadge.UnreadChats,
    /**
     * A space's (Matrix) or community's (WhatsApp) chats show under one row for it in the Chats
     * list, unless [spaceGrouping] says otherwise for that space.
     */
    val groupSpaceChats: Boolean = false,
    /**
     * Spaces grouped (`true`) or not (`false`) against [groupSpaceChats], by [spaceGroupingKey].
     * Read it with [groupsSpace].
     */
    val spaceGrouping: Map<String, Boolean> = emptyMap(),
    /**
     * The chat background: `null` for none, `#RRGGBB` for a solid color, else the absolute path of
     * a picture in the app's storage (`filesDir/wallpaper/…`). Read it with [wallpaperColor] and
     * [wallpaperFile].
     */
    val wallpaper: String? = null,
    /** Darkens the wallpaper (a black layer of this opacity over it), 0 to 0.8. */
    val wallpaperDim: Float = 0.3f,
    /** The Spaces tab's order. */
    val spacesSort: SpaceSort = SpaceSort.Recent,
    /** Labels and colours the user gave accounts, by account id. */
    val accountLooks: Map<String, AccountLook> = emptyMap(),
) {
    companion object {
        /** [hiddenEventTypes] to begin with: the same as the core's own (`UNSHOWN_TYPES`). */
        val DEFAULT_HIDDEN_TYPES = listOf(
            "io.element.call.",
            "org.matrix.msc4143.",
            "org.matrix.msc3401.call",
            "m.rtc.",
            "m.call.",
            "com.beeper.message_send_status",
            "fi.mau.dummy.",
            "net.nordeck.",
            "chat.estuary.widget.",
        )
        val REPLY_SWIPE_RANGE = 24..96
        val CHAT_SWIPE_RANGE = 40..160
    }
}

/** The key of a space in [AppPrefs.spaceGrouping]. */
fun spaceGroupingKey(accountId: String, spaceId: String) = "$accountId/$spaceId"

/** Whether the space's chats are grouped under it in the Chats list. */
fun AppPrefs.groupsSpace(accountId: String, spaceId: String): Boolean =
    spaceGrouping[spaceGroupingKey(accountId, spaceId)] ?: groupSpaceChats

/** Whether any space's chats may be grouped (so the spaces are needed). */
val AppPrefs.groupsAnySpace: Boolean
    get() = groupSpaceChats || spaceGrouping.containsValue(true)

/** These preferences with the space grouped or not; a choice that matches the default isn't kept. */
fun AppPrefs.withSpaceGrouped(accountId: String, spaceId: String, grouped: Boolean): AppPrefs {
    val key = spaceGroupingKey(accountId, spaceId)
    return copy(spaceGrouping = if (grouped == groupSpaceChats) spaceGrouping - key else spaceGrouping + (key to grouped))
}

/** The chat wallpaper as a solid color (ARGB), or `null` if it isn't one. */
val AppPrefs.wallpaperColor: Int?
    get() = wallpaper
        ?.takeIf { it.startsWith("#") }
        ?.let { hex -> runCatching { parseArgbColor(hex) }.getOrNull() }

/** Where the chat wallpaper's picture is kept, or `null` if it isn't a picture. */
val AppPrefs.wallpaperPath: String?
    get() = wallpaper?.takeIf { !it.startsWith("#") }

/** When the keyboard's Enter key sends the message (else it starts a new line). */
enum class EnterSends {
    /** With a hardware keyboard: the desktop's, or one connected to the phone (DeX and the like). */
    Automatic,
    Always,
    Never,
    ;

    /** Whether Enter sends now, [hardwareKeyboard] connected or not. */
    fun sends(hardwareKeyboard: Boolean): Boolean = this == Always || (this == Automatic && hardwareKeyboard)
}

/**
 * Keeps [AppPrefs] in [stored] (on Android the SharedPreferences file `app_prefs`) and publishes
 * changes. [defaults]: what's unset means on this platform. [enterSendsWasOff]: what "Enter
 * sends" switched off (before it had three choices) becomes: on the desktop, where it was on
 * unless turned off, Never; on Android, where off was how it came, Automatic.
 */
class AppPrefsStore(
    private val stored: KeyValueStore,
    private val defaults: AppPrefs = AppPrefs(),
    private val enterSendsWasOff: EnterSends = EnterSends.Automatic,
) {
    private val state = MutableStateFlow(read())

    val prefs: StateFlow<AppPrefs> = state.asStateFlow()

    /** The current preferences (for code outside Compose). */
    val current: AppPrefs get() = state.value

    fun update(change: (AppPrefs) -> AppPrefs) {
        state.update(change)
        write(state.value)
    }

    private fun read(): AppPrefs {
        fun bool(key: String, default: Boolean) = stored.getBoolean(key, default)
        fun auto(key: String, default: AutoDownload) =
            stored.getString(key)?.let { name -> AutoDownload.entries.firstOrNull { it.name == name } } ?: default
        return AppPrefs(
            enterSends = stored.getString("enter_sends_mode")?.let { name -> EnterSends.entries.firstOrNull { it.name == name } }
                ?: when {
                    !stored.contains("enter_sends") -> defaults.enterSends
                    bool("enter_sends", false) -> EnterSends.Always
                    else -> enterSendsWasOff
                },
            replySwipe = stored.getString("reply_swipe")?.let { name -> ReplySwipe.entries.firstOrNull { it.name == name } }
                // Before it had a direction: on or off.
                ?: if (bool("swipe_to_reply", true)) defaults.replySwipe else ReplySwipe.Off,
            replySwipeDistance = stored.getInt("reply_swipe_distance", defaults.replySwipeDistance)
                .coerceIn(AppPrefs.REPLY_SWIPE_RANGE),
            chatSwipeDistance = stored.getInt("chat_swipe_distance", defaults.chatSwipeDistance)
                .coerceIn(AppPrefs.CHAT_SWIPE_RANGE),
            swipeVibration = bool("swipe_vibration", defaults.swipeVibration),
            doubleTap = stored.getString("double_tap")
                ?.let { name -> DoubleTap.entries.firstOrNull { it.name == name } } ?: defaults.doubleTap,
            showRoomEvents = bool("show_room_events", defaults.showRoomEvents),
            showUnsupportedMatrix = bool("show_unsupported_matrix", defaults.showUnsupportedMatrix),
            // Before it was set per network, one switch.
            showUnsupportedWhatsApp = bool("show_unsupported_whatsapp", bool("show_unsupported", defaults.showUnsupportedWhatsApp)),
            hideWidgetData = bool("hide_widget_data", defaults.hideWidgetData),
            hiddenEventTypes = stored.getStringSet("hidden_event_types")?.sorted() ?: defaults.hiddenEventTypes,
            largeEmoji = bool("large_emoji", defaults.largeEmoji),
            markForwarded = bool("mark_forwarded", defaults.markForwarded),
            jumpToUnread = bool("jump_to_unread", defaults.jumpToUnread),
            mapPreviews = bool("map_previews", defaults.mapPreviews),
            pushDelivery = stored.getString("push_delivery")
                ?.let { name -> PushDelivery.entries.firstOrNull { it.name == name } } ?: defaults.pushDelivery,
            autoDownloadPhotos = auto("auto_photos", defaults.autoDownloadPhotos),
            autoDownloadVideos = auto("auto_videos", defaults.autoDownloadVideos),
            autoDownloadFiles = auto("auto_files", defaults.autoDownloadFiles),
            sendHd = bool("send_hd", defaults.sendHd),
            saveToGallery = bool("save_to_gallery", defaults.saveToGallery),
            hideNotificationText = bool("hide_notification_text", defaults.hideNotificationText),
            groupsMentionsOnly = bool("groups_mentions_only", defaults.groupsMentionsOnly),
            reactionNotifications = stored.getString("reaction_notifications")
                ?.let { name -> ReactionNotifications.entries.firstOrNull { it.name == name } }
                ?: defaults.reactionNotifications,
            blockScreenshots = bool("block_screenshots", defaults.blockScreenshots),
            incognitoKeyboard = bool("incognito_keyboard", defaults.incognitoKeyboard),
            appLock = bool("app_lock", defaults.appLock),
            appLockDelaySeconds = stored.getInt("app_lock_delay", defaults.appLockDelaySeconds),
            linksInApp = bool("links_in_app", defaults.linksInApp),
            sendLinkPreviews = bool("send_link_previews", defaults.sendLinkPreviews),
            whatsAppLinksInBrowser = bool("whatsapp_links_in_browser", defaults.whatsAppLinksInBrowser),
            matrixCalls = bool("matrix_calls", defaults.matrixCalls),
            whatsAppCallOptions = readCallOptions() ?: defaults.whatsAppCallOptions,
            whatsAppRingWithApp = bool("whatsapp_ring_with_app", defaults.whatsAppRingWithApp),
            callLayout = stored.getString("call_layout")
                ?.let { name -> CallLayoutMode.entries.firstOrNull { it.name == name } } ?: defaults.callLayout,
            callSelfCorner = stored.getString("call_self_corner")
                ?.let { name -> CallCorner.entries.firstOrNull { it.name == name } } ?: defaults.callSelfCorner,
            startTab = stored.getString("start_tab")
                ?.let { name -> StartTab.entries.firstOrNull { it.name == name } } ?: defaults.startTab,
            swipeRight = stored.getString("swipe_right")
                ?.let { name -> SwipeAction.entries.firstOrNull { it.name == name } } ?: defaults.swipeRight,
            swipeLeft = stored.getString("swipe_left")
                ?.let { name -> SwipeAction.entries.firstOrNull { it.name == name } } ?: defaults.swipeLeft,
            pinFavourites = bool("pin_favourites", defaults.pinFavourites),
            showChatSpace = bool("show_chat_space", defaults.showChatSpace),
            whatsAppStatus = bool("whatsapp_status", defaults.whatsAppStatus),
            whatsAppChannels = bool("whatsapp_channels", defaults.whatsAppChannels),
            whatsAppSyncDeletes = bool("whatsapp_sync_deletes", defaults.whatsAppSyncDeletes),
            taskbarBadge = stored.getString("taskbar_badge")
                ?.let { name -> TaskbarBadge.entries.firstOrNull { it.name == name } } ?: defaults.taskbarBadge,
            groupSpaceChats = bool("group_space_chats", defaults.groupSpaceChats),
            spaceGrouping = stored.getStringSet("grouped_spaces").orEmpty().associateWith { true } +
                stored.getStringSet("ungrouped_spaces").orEmpty().associateWith { false },
            wallpaper = stored.getString("wallpaper"),
            wallpaperDim = stored.getFloat("wallpaper_dim", defaults.wallpaperDim),
            spacesSort = stored.getString("spaces_sort")
                ?.let { name -> SpaceSort.entries.firstOrNull { it.name == name } } ?: defaults.spacesSort,
            accountLooks = stored.getStringSet("account_looks").orEmpty().mapNotNull(::readAccountLook).toMap(),
        )
    }

    /**
     * The call button's options; before 0.5.0 one way to call, by name: "Estuary" (voice and
     * video), "WhatsApp" or "Phone" (under `whatsapp_call_mode`, or `whatsapp_calls` before
     * calls in Estuary became the default; of that one only "Phone" was ever chosen).
     */
    private fun readCallOptions(): Set<WhatsAppCallOption>? {
        stored.getStringSet("whatsapp_call_options")?.let { names ->
            return names.mapNotNull { name -> WhatsAppCallOption.entries.firstOrNull { it.name == name } }
                .toSet()
                .ifEmpty { null }
        }
        val old = stored.getString("whatsapp_call_mode")
            ?: stored.getString("whatsapp_calls")?.takeIf { it == "Phone" }
        return when (old) {
            "Estuary" -> setOf(WhatsAppCallOption.Voice, WhatsAppCallOption.Video)
            "WhatsApp" -> setOf(WhatsAppCallOption.WhatsApp)
            "Phone" -> setOf(WhatsAppCallOption.Phone)
            else -> null
        }
    }

    /** An entry of the `account_looks` set: `<account id>\t<colour index or empty>\t<label>`. */
    private fun readAccountLook(entry: String): Pair<String, AccountLook>? {
        val parts = entry.split('\t', limit = 3)
        if (parts.size < 3 || parts[0].isEmpty()) return null
        return parts[0] to AccountLook(label = parts[2].ifEmpty { null }, color = parts[1].toIntOrNull())
    }

    private fun write(p: AppPrefs) = stored.edit {
        putString("enter_sends_mode", p.enterSends.name)
        // For versions before the three choices.
        putBoolean("enter_sends", p.enterSends == EnterSends.Always)
        putString("reply_swipe", p.replySwipe.name)
        // For versions before it had a direction.
        putBoolean("swipe_to_reply", p.replySwipe != ReplySwipe.Off)
        putInt("reply_swipe_distance", p.replySwipeDistance)
        putInt("chat_swipe_distance", p.chatSwipeDistance)
        putBoolean("swipe_vibration", p.swipeVibration)
        putString("double_tap", p.doubleTap.name)
        putBoolean("show_room_events", p.showRoomEvents)
        putBoolean("show_unsupported_matrix", p.showUnsupportedMatrix)
        putBoolean("show_unsupported_whatsapp", p.showUnsupportedWhatsApp)
        putBoolean("hide_widget_data", p.hideWidgetData)
        // Only a list the user changed: who hasn't gets what a later version adds.
        if (p.hiddenEventTypes.toSet() == defaults.hiddenEventTypes.toSet()) {
            remove("hidden_event_types")
        } else {
            putStringSet("hidden_event_types", p.hiddenEventTypes.toSet())
        }
        putBoolean("large_emoji", p.largeEmoji)
        putBoolean("mark_forwarded", p.markForwarded)
        putBoolean("jump_to_unread", p.jumpToUnread)
        putBoolean("map_previews", p.mapPreviews)
        putString("push_delivery", p.pushDelivery.name)
        putString("auto_photos", p.autoDownloadPhotos.name)
        putString("auto_videos", p.autoDownloadVideos.name)
        putString("auto_files", p.autoDownloadFiles.name)
        putBoolean("send_hd", p.sendHd)
        putBoolean("save_to_gallery", p.saveToGallery)
        putBoolean("hide_notification_text", p.hideNotificationText)
        putBoolean("groups_mentions_only", p.groupsMentionsOnly)
        putString("reaction_notifications", p.reactionNotifications.name)
        putBoolean("block_screenshots", p.blockScreenshots)
        putBoolean("incognito_keyboard", p.incognitoKeyboard)
        putBoolean("app_lock", p.appLock)
        putInt("app_lock_delay", p.appLockDelaySeconds)
        putBoolean("links_in_app", p.linksInApp)
        putBoolean("send_link_previews", p.sendLinkPreviews)
        putBoolean("whatsapp_links_in_browser", p.whatsAppLinksInBrowser)
        putStringSet("whatsapp_call_options", p.whatsAppCallOptions.map { it.name }.toSet())
        putBoolean("whatsapp_ring_with_app", p.whatsAppRingWithApp)
        putBoolean("matrix_calls", p.matrixCalls)
        putString("call_layout", p.callLayout.name)
        putString("call_self_corner", p.callSelfCorner.name)
        putString("start_tab", p.startTab.name)
        putString("swipe_right", p.swipeRight.name)
        putString("swipe_left", p.swipeLeft.name)
        putBoolean("pin_favourites", p.pinFavourites)
        putBoolean("show_chat_space", p.showChatSpace)
        putBoolean("whatsapp_status", p.whatsAppStatus)
        putBoolean("whatsapp_channels", p.whatsAppChannels)
        putBoolean("whatsapp_sync_deletes", p.whatsAppSyncDeletes)
        putString("taskbar_badge", p.taskbarBadge.name)
        putBoolean("group_space_chats", p.groupSpaceChats)
        putStringSet("grouped_spaces", p.spaceGrouping.filterValues { it }.keys.toSet())
        putStringSet("ungrouped_spaces", p.spaceGrouping.filterValues { !it }.keys.toSet())
        if (p.wallpaper == null) remove("wallpaper") else putString("wallpaper", p.wallpaper)
        putFloat("wallpaper_dim", p.wallpaperDim)
        putString("spaces_sort", p.spacesSort.name)
        putStringSet(
            "account_looks",
            p.accountLooks
                .filterValues { it.label != null || it.color != null }
                .map { (id, look) -> "$id\t${look.color ?: ""}\t${look.label.orEmpty().replace('\t', ' ')}" }
                .toSet(),
        )
    }
}

/** `#RRGGBB` or `#AARRGGBB` as an ARGB colour, like Android's Color.parseColor for those forms. */
fun parseArgbColor(hex: String): Int {
    val digits = hex.removePrefix("#")
    val value = digits.toLong(16)
    return when (digits.length) {
        6 -> (0xFF000000L or value).toInt()
        8 -> value.toInt()
        else -> throw IllegalArgumentException("Unknown colour: $hex")
    }
}

/** The chat wallpaper as a picture file's path, or `null` if it isn't one (or the file is gone). */
val AppPrefs.wallpaperFile: String?
    get() = wallpaperPath?.takeIf { chat.estuary.platform.isFile(it) }
