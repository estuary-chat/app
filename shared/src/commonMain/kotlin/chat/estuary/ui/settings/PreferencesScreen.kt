package chat.estuary.ui.settings

import chat.estuary.app.LocalApp
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import org.jetbrains.compose.resources.StringResource
import chat.estuary.resources.*
import chat.estuary.ui.common.SheetDialog
import chat.estuary.prefs.SwipeAction
import chat.estuary.prefs.EnterSends
import chat.estuary.prefs.WhatsAppCallOption
import chat.estuary.prefs.whatsAppCallsInEstuary
import chat.estuary.ui.inbox.swipeActionLabel
import chat.estuary.ui.timeline.EmojiPickerDialog
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import chat.estuary.platform.systemEmojiStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.estuary.prefs.AppPrefs
import chat.estuary.prefs.AppPrefsStore
import chat.estuary.prefs.AutoDownload
import chat.estuary.prefs.StartTab
import chat.estuary.prefs.ReactionNotifications
import chat.estuary.ui.emoji.EmojiPrefs
import chat.estuary.ui.emoji.SKIN_TONES
import org.jetbrains.compose.resources.stringResource

/**
 * Preferences that aren't about one account or the app's looks: chats, media downloads,
 * notifications, privacy (screenshots, keyboard, app lock), links, the start-up tab, the chat
 * wallpaper, the emoji skin tone and names from phone contacts. Every change applies at once.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PreferencesScreen(onBack: () -> Unit) {
    val store = (LocalApp.current).prefs
    val prefs by store.prefs.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.action_back)) }
                },
                title = { Text(stringResource(Res.string.preferences_title)) },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            SectionTitle(stringResource(Res.string.prefs_section_chats))
            SettingsCard { ChatRows(prefs, store) }

            SectionTitle(stringResource(Res.string.prefs_section_media))
            SettingsCard { MediaRows(prefs, store) }

            SectionTitle(stringResource(Res.string.prefs_section_notifications))
            SettingsCard {
                SwitchRow(
                    title = stringResource(Res.string.prefs_hide_text),
                    summary = stringResource(Res.string.prefs_hide_text_summary),
                    checked = prefs.hideNotificationText,
                    onChange = { on -> store.update { it.copy(hideNotificationText = on) } },
                )
                SwitchRow(
                    title = stringResource(Res.string.prefs_mentions_only),
                    summary = stringResource(Res.string.prefs_mentions_only_summary),
                    checked = prefs.groupsMentionsOnly,
                    onChange = { on -> store.update { it.copy(groupsMentionsOnly = on) } },
                )
                ChoiceRow(
                    title = stringResource(Res.string.prefs_reaction_notifications),
                    summary = stringResource(reactionNotificationsLabel(prefs.reactionNotifications)),
                    options = ReactionNotifications.entries,
                    selected = prefs.reactionNotifications,
                    label = { stringResource(reactionNotificationsLabel(it)) },
                    onSelect = { choice -> store.update { it.copy(reactionNotifications = choice) } },
                )
                LocalApp.current.platformSettings.PushRow(prefs, store)
                LocalApp.current.platformSettings.BadgeRow(prefs, store)
            }

            SectionTitle(stringResource(Res.string.prefs_section_privacy))
            SettingsCard { PrivacyRows(prefs, store) }

            SectionTitle(stringResource(Res.string.prefs_section_links))
            SettingsCard {
                SwitchRow(
                    title = stringResource(Res.string.prefs_links_in_app),
                    summary = stringResource(Res.string.prefs_links_in_app_summary),
                    checked = prefs.linksInApp,
                    onChange = { on -> store.update { it.copy(linksInApp = on) } },
                )
                SwitchRow(
                    title = stringResource(Res.string.prefs_link_previews),
                    summary = stringResource(Res.string.prefs_link_previews_summary),
                    checked = prefs.sendLinkPreviews,
                    onChange = { on -> store.update { it.copy(sendLinkPreviews = on) } },
                )
                SwitchRow(
                    title = stringResource(Res.string.prefs_whatsapp_links_browser),
                    summary = stringResource(Res.string.prefs_whatsapp_links_browser_summary),
                    checked = prefs.whatsAppLinksInBrowser,
                    onChange = { on -> store.update { it.copy(whatsAppLinksInBrowser = on) } },
                )
            }

            SectionTitle(stringResource(Res.string.prefs_section_calls))
            SettingsCard { CallRows(prefs, store) }

            SectionTitle(stringResource(Res.string.prefs_section_start))
            SettingsCard {
                ChoiceRow(
                    title = stringResource(Res.string.prefs_start_tab),
                    summary = stringResource(Res.string.prefs_start_tab_summary),
                    options = StartTab.entries,
                    selected = prefs.startTab,
                    label = {
                        when (it) {
                            StartTab.Chats -> stringResource(Res.string.tab_chats)
                            StartTab.Spaces -> stringResource(Res.string.tab_spaces)
                        }
                    },
                    onSelect = { tab -> store.update { it.copy(startTab = tab) } },
                )
            }

            SectionTitle(stringResource(Res.string.prefs_section_wallpaper))
            SettingsCard { WallpaperSettings(prefs, store, snackbar) }

            SectionTitle(stringResource(Res.string.preferences_emoji))
            SettingsCard {
                SkinTonePicker()
                QuickReactionsSettings()
            }
            LocalApp.current.phonebook?.let { phonebook ->
                SectionTitle(stringResource(Res.string.preferences_contacts))
                SettingsCard { PhoneContactsRow(phonebook) }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

private fun reactionNotificationsLabel(choice: ReactionNotifications) = when (choice) {
    ReactionNotifications.All -> Res.string.prefs_reactions_all
    ReactionNotifications.DirectOnly -> Res.string.prefs_reactions_direct
    ReactionNotifications.Off -> Res.string.prefs_reactions_off
}

@Composable
private fun ChatRows(prefs: AppPrefs, store: AppPrefsStore) {
    val enterLabel: @Composable (EnterSends) -> String = {
        stringResource(
            when (it) {
                EnterSends.Automatic -> Res.string.prefs_enter_sends_automatic
                EnterSends.Always -> Res.string.prefs_enter_sends_always
                EnterSends.Never -> Res.string.prefs_enter_sends_never
            },
        )
    }
    ChoiceRow(
        title = stringResource(Res.string.prefs_enter_sends),
        summary = enterLabel(prefs.enterSends),
        options = EnterSends.entries,
        selected = prefs.enterSends,
        label = enterLabel,
        onSelect = { choice -> store.update { it.copy(enterSends = choice) } },
    )
    SwitchRow(
        title = stringResource(Res.string.prefs_swipe_reply),
        summary = stringResource(Res.string.prefs_swipe_reply_summary),
        checked = prefs.swipeToReply,
        onChange = { on -> store.update { it.copy(swipeToReply = on) } },
    )
    SwitchRow(
        title = stringResource(Res.string.prefs_room_events),
        summary = stringResource(Res.string.prefs_room_events_summary),
        checked = prefs.showRoomEvents,
        onChange = { on -> store.update { it.copy(showRoomEvents = on) } },
    )
    SwitchRow(
        title = stringResource(Res.string.prefs_unsupported),
        summary = stringResource(Res.string.prefs_unsupported_summary),
        checked = prefs.showUnsupported,
        onChange = { on -> store.update { it.copy(showUnsupported = on) } },
    )
    SwitchRow(
        title = stringResource(Res.string.prefs_large_emoji),
        summary = stringResource(Res.string.prefs_large_emoji_summary),
        checked = prefs.largeEmoji,
        onChange = { on -> store.update { it.copy(largeEmoji = on) } },
    )
    SwitchRow(
        title = stringResource(Res.string.prefs_mark_forwarded),
        summary = stringResource(Res.string.prefs_mark_forwarded_summary),
        checked = prefs.markForwarded,
        onChange = { on -> store.update { it.copy(markForwarded = on) } },
    )
    SwitchRow(
        title = stringResource(Res.string.prefs_jump_to_unread),
        summary = stringResource(Res.string.prefs_jump_to_unread_summary),
        checked = prefs.jumpToUnread,
        onChange = { on -> store.update { it.copy(jumpToUnread = on) } },
    )
    SwitchRow(
        title = stringResource(Res.string.prefs_map_previews),
        summary = stringResource(Res.string.prefs_map_previews_summary),
        checked = prefs.mapPreviews,
        onChange = { on -> store.update { it.copy(mapPreviews = on) } },
    )
    SwitchRow(
        title = stringResource(Res.string.prefs_pin_favourites),
        summary = stringResource(Res.string.prefs_pin_favourites_summary),
        checked = prefs.pinFavourites,
        onChange = { on -> store.update { it.copy(pinFavourites = on) } },
    )
    SwitchRow(
        title = stringResource(Res.string.prefs_show_chat_space),
        summary = stringResource(Res.string.prefs_show_chat_space_summary),
        checked = prefs.showChatSpace,
        onChange = { on -> store.update { it.copy(showChatSpace = on) } },
    )
    // WhatsApp's Status and Channels, in the Chats list: off until turned on.
    SwitchRow(
        title = stringResource(Res.string.prefs_whatsapp_status),
        summary = stringResource(Res.string.prefs_whatsapp_status_summary),
        checked = prefs.whatsAppStatus,
        onChange = { on -> store.update { it.copy(whatsAppStatus = on) } },
    )
    SwitchRow(
        title = stringResource(Res.string.prefs_whatsapp_channels),
        summary = stringResource(Res.string.prefs_whatsapp_channels_summary),
        checked = prefs.whatsAppChannels,
        onChange = { on -> store.update { it.copy(whatsAppChannels = on) } },
    )
    // Off while Estuary is in testing: a mistake there would delete messages.
    SwitchRow(
        title = stringResource(Res.string.prefs_whatsapp_sync_deletes),
        summary = stringResource(Res.string.prefs_whatsapp_sync_deletes_summary),
        checked = prefs.whatsAppSyncDeletes,
        onChange = { on -> store.update { it.copy(whatsAppSyncDeletes = on) } },
    )
    // The default for every space; each can differ (its menu, or a chat's long press).
    SwitchRow(
        title = stringResource(Res.string.prefs_group_space_chats),
        summary = stringResource(Res.string.prefs_group_space_chats_summary),
        checked = prefs.groupSpaceChats,
        onChange = { on -> store.update { it.copy(groupSpaceChats = on) } },
    )
    // Swiping chats in the list, like mail.
    ChoiceRow(
        title = stringResource(Res.string.swipe_right_title),
        summary = stringResource(swipeActionLabel(prefs.swipeRight)),
        options = SwipeAction.entries,
        selected = prefs.swipeRight,
        label = { stringResource(swipeActionLabel(it)) },
        onSelect = { action -> store.update { it.copy(swipeRight = action) } },
    )
    ChoiceRow(
        title = stringResource(Res.string.swipe_left_title),
        summary = stringResource(swipeActionLabel(prefs.swipeLeft)),
        options = SwipeAction.entries,
        selected = prefs.swipeLeft,
        label = { stringResource(swipeActionLabel(it)) },
        onSelect = { action -> store.update { it.copy(swipeLeft = action) } },
    )
}

@Composable
private fun CallRows(prefs: AppPrefs, store: AppPrefsStore) {
    SwitchRow(
        title = stringResource(Res.string.prefs_matrix_calls),
        summary = stringResource(Res.string.prefs_matrix_calls_summary),
        checked = prefs.matrixCalls,
        onChange = { on -> store.update { it.copy(matrixCalls = on) } },
    )
    val inEstuary = prefs.whatsAppCallsInEstuary
    if (prefs.matrixCalls || inEstuary) LocalApp.current.platformSettings.FullScreenCallsRow()
    // Calls in Estuary are a risk WhatsApp may act on: said once, before they're turned on.
    var confirmEstuary by remember { mutableStateOf<WhatsAppCallOption?>(null) }
    ListItem(
        supportingContent = { Text(stringResource(Res.string.prefs_whatsapp_call_button_summary)) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    ) { Text(stringResource(Res.string.prefs_whatsapp_call_button)) }
    val options = prefs.whatsAppCallOptions
    WhatsAppCallOption.entries.forEach { option ->
        val on = option in options
        // One at least: the button has to do something.
        val canChange = !on || options.size > 1
        ListItem(
            supportingContent = whatsAppCallOptionSummary(option)?.let { { Text(stringResource(it)) } },
            leadingContent = { Checkbox(checked = on, onCheckedChange = null, enabled = canChange) },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.toggleable(value = on, enabled = canChange, role = Role.Checkbox) { checked ->
                val estuary = option == WhatsAppCallOption.Voice || option == WhatsAppCallOption.Video
                if (checked && estuary && !inEstuary) {
                    confirmEstuary = option
                } else {
                    store.update { it.copy(whatsAppCallOptions = if (checked) it.whatsAppCallOptions + option else it.whatsAppCallOptions - option) }
                }
            },
        ) { Text(stringResource(whatsAppCallOptionLabel(option))) }
    }
    if (inEstuary) {
        SwitchRow(
            title = stringResource(Res.string.prefs_whatsapp_ring_with_app),
            summary = stringResource(Res.string.prefs_whatsapp_ring_with_app_summary),
            checked = prefs.whatsAppRingWithApp,
            onChange = { on -> store.update { it.copy(whatsAppRingWithApp = on) } },
        )
    }
    confirmEstuary?.let { option ->
        SheetDialog(
            onDismissRequest = { confirmEstuary = null },
            title = { Text(stringResource(Res.string.prefs_whatsapp_calls_estuary_title)) },
            text = { Text(stringResource(Res.string.prefs_whatsapp_calls_estuary_warning)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmEstuary = null
                    store.update { it.copy(whatsAppCallOptions = it.whatsAppCallOptions + option) }
                }) { Text(stringResource(Res.string.prefs_whatsapp_calls_estuary_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmEstuary = null }) { Text(stringResource(Res.string.action_cancel)) }
            },
        )
    }
}

/** The name of a WhatsApp call button option, in Preferences and the button's menu. */
fun whatsAppCallOptionLabel(option: WhatsAppCallOption): StringResource = when (option) {
    WhatsAppCallOption.Voice -> Res.string.call_voice
    WhatsAppCallOption.Video -> Res.string.call_video
    WhatsAppCallOption.WhatsApp -> Res.string.prefs_whatsapp_calls_whatsapp
    WhatsAppCallOption.Phone -> Res.string.prefs_whatsapp_calls_phone
}

private fun whatsAppCallOptionSummary(option: WhatsAppCallOption): StringResource? = when (option) {
    WhatsAppCallOption.Voice, WhatsAppCallOption.Video -> Res.string.prefs_whatsapp_calls_summary_in_estuary
    WhatsAppCallOption.WhatsApp -> Res.string.prefs_whatsapp_calls_summary_whatsapp
    WhatsAppCallOption.Phone -> Res.string.prefs_whatsapp_calls_summary_phone
}

@Composable
private fun MediaRows(prefs: AppPrefs, store: AppPrefsStore) {
    val label: @Composable (AutoDownload) -> String = {
        when (it) {
            AutoDownload.Never -> stringResource(Res.string.prefs_auto_never)
            AutoDownload.WifiOnly -> stringResource(Res.string.prefs_auto_wifi)
            AutoDownload.Always -> stringResource(Res.string.prefs_auto_always)
        }
    }
    ChoiceRow(
        title = stringResource(Res.string.prefs_auto_photos),
        summary = stringResource(Res.string.prefs_auto_photos_summary),
        options = AutoDownload.entries,
        selected = prefs.autoDownloadPhotos,
        label = label,
        onSelect = { rule -> store.update { it.copy(autoDownloadPhotos = rule) } },
    )
    ChoiceRow(
        title = stringResource(Res.string.prefs_auto_videos),
        summary = stringResource(Res.string.prefs_auto_videos_summary),
        options = AutoDownload.entries,
        selected = prefs.autoDownloadVideos,
        label = label,
        onSelect = { rule -> store.update { it.copy(autoDownloadVideos = rule) } },
    )
    ChoiceRow(
        title = stringResource(Res.string.prefs_auto_files),
        summary = stringResource(Res.string.prefs_auto_files_summary),
        options = AutoDownload.entries,
        selected = prefs.autoDownloadFiles,
        label = label,
        onSelect = { rule -> store.update { it.copy(autoDownloadFiles = rule) } },
    )
    SwitchRow(
        title = stringResource(Res.string.prefs_send_hd),
        summary = stringResource(Res.string.prefs_send_hd_summary),
        checked = prefs.sendHd,
        onChange = { on -> store.update { it.copy(sendHd = on) } },
    )
    SwitchRow(
        title = stringResource(Res.string.prefs_save_gallery),
        summary = stringResource(Res.string.prefs_save_gallery_summary),
        checked = prefs.saveToGallery,
        onChange = { on -> store.update { it.copy(saveToGallery = on) } },
    )
}

/** Screenshots, the incognito keyboard, and the app lock where the platform has one. */
@Composable
private fun PrivacyRows(prefs: AppPrefs, store: AppPrefsStore) {
    SwitchRow(
        title = stringResource(Res.string.prefs_block_screenshots),
        summary = stringResource(Res.string.prefs_block_screenshots_summary),
        checked = prefs.blockScreenshots,
        onChange = { on -> store.update { it.copy(blockScreenshots = on) } },
    )
    SwitchRow(
        title = stringResource(Res.string.prefs_incognito_keyboard),
        summary = stringResource(Res.string.prefs_incognito_keyboard_summary),
        checked = prefs.incognitoKeyboard,
        onChange = { on -> store.update { it.copy(incognitoKeyboard = on) } },
    )
    LocalApp.current.platformSettings.AppLockRows(prefs, store)
}

/** A setting that is on or off; the whole row toggles it. */
@Composable
fun SwitchRow(
    title: String,
    summary: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    ListItem(
        supportingContent = { Text(summary) },
        trailingContent = { Switch(checked = checked, onCheckedChange = null, enabled = enabled) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
    ) { Text(title) }
}

/** A setting with a few choices: the current one at the end of the row; tap for the others. */
@Composable
fun <T> ChoiceRow(
    title: String,
    summary: String,
    options: List<T>,
    selected: T,
    label: @Composable (T) -> String,
    onSelect: (T) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    ListItem(
        supportingContent = { Text(summary) },
        trailingContent = {
            Box {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(label(selected), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    Icon(Icons.Default.ArrowDropDown, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    options.forEach { option ->
                        DropdownMenuItem(
                            text = { Text(label(option)) },
                            onClick = {
                                open = false
                                onSelect(option)
                            },
                            trailingIcon = if (option == selected) {
                                { Icon(Icons.Default.Check, contentDescription = null) }
                            } else {
                                null
                            },
                        )
                    }
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(role = Role.DropdownList) { open = true },
    ) { Text(title) }
}

/** A waving hand in each skin tone; the chosen one is used wherever an emoji has tones. */
@Composable
private fun SkinTonePicker() {
    val prefsStore = LocalApp.current.preferences("emoji")
    val prefs = remember { EmojiPrefs(prefsStore) }
    var tone by remember { mutableIntStateOf(prefs.skinTone()) }
    val colors = MaterialTheme.colorScheme
    val none = stringResource(Res.string.preferences_skin_tone_none)
    Column(Modifier.padding(16.dp)) {
        Text(stringResource(Res.string.preferences_skin_tone), style = MaterialTheme.typography.titleMedium)
        Text(
            stringResource(Res.string.preferences_skin_tone_summary),
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp, bottom = 12.dp),
        )
        Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            (0..SKIN_TONES.size).forEach { index ->
                val selected = index == tone
                Surface(
                    shape = CircleShape,
                    color = if (selected) colors.secondaryContainer else colors.surfaceContainerHigh,
                    border = if (selected) BorderStroke(2.dp, colors.primary) else null,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .selectable(selected = selected, role = Role.RadioButton) {
                            tone = index
                            prefs.setSkinTone(index)
                        }
                        .semantics { if (index == 0) contentDescription = none },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            WAVE + (if (index == 0) "" else SKIN_TONES[index - 1]),
                            style = TextStyle(fontSize = 26.sp, platformStyle = systemEmojiStyle),
                        )
                    }
                }
            }
        }
    }
}

private const val WAVE = "👋"

/**
 * The six quick reactions offered first when reacting: tap one to pick another emoji for it, or
 * let the most used ones show instead (topped up with these).
 */
@Composable
private fun QuickReactionsSettings() {
    val emojiPrefsStore = LocalApp.current.preferences("emoji")
    val emojiPrefs = remember { EmojiPrefs(emojiPrefsStore) }
    var custom by remember { mutableStateOf(emojiPrefs.customReactions()) }
    var byUse by remember { mutableStateOf(emojiPrefs.reactionsByUse()) }
    var editing by remember { mutableStateOf<Int?>(null) }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(stringResource(Res.string.quick_reactions_title), style = MaterialTheme.typography.titleMedium)
        Text(
            stringResource(Res.string.quick_reactions_summary),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            custom.forEachIndexed { index, emoji ->
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    onClick = { editing = index },
                    modifier = Modifier.size(48.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) { Text(emoji, fontSize = 24.sp) }
                }
            }
        }
    }
    SwitchRow(
        title = stringResource(Res.string.quick_reactions_by_use),
        summary = stringResource(Res.string.quick_reactions_by_use_summary),
        checked = byUse,
        onChange = { on ->
            emojiPrefs.setReactionsByUse(on)
            byUse = on
        },
    )
    editing?.let { index ->
        EmojiPickerDialog(onDismiss = { editing = null }) { emoji ->
            emojiPrefs.setCustomReaction(index, emoji)
            custom = emojiPrefs.customReactions()
            editing = null
        }
    }
}

