package chat.estuary.ui.timeline

import chat.estuary.platform.elapsedRealtimeMillis
import chat.estuary.ui.common.UiText
import chat.estuary.ui.common.load
import chat.estuary.core.inboxFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.SharingStarted
import chat.estuary.core.PersonPresence
import chat.estuary.core.WhatsAppHeldMessage
import chat.estuary.resources.Res
import chat.estuary.resources.scheduled_whatsapp_for
import chat.estuary.ui.common.with
import chat.estuary.platform.epochMillis
import chat.estuary.core.TypingActivity
import chat.estuary.core.presenceFlow
import chat.estuary.core.typingActivityFlow
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import chat.estuary.core.ChatRef
import chat.estuary.core.NetworkKind
import chat.estuary.core.ChatTimeline
import chat.estuary.core.CoreException
import chat.estuary.core.CoreHolder
import chat.estuary.core.EventContent
import chat.estuary.core.EventResponse
import chat.estuary.core.NewEvent
import chat.estuary.core.StateChange
import chat.estuary.core.TimelineEvent
import chat.estuary.core.TimelineItem
import chat.estuary.core.TimelineItemContent
import chat.estuary.core.itemsFlow
import chat.estuary.core.pinnedFlow
import chat.estuary.core.userMessage
import chat.estuary.core.ChatDetails
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import chat.estuary.core.MessageInfo
import chat.estuary.core.ChatSummary
import chat.estuary.core.EditVersion
import chat.estuary.core.ImagePack
import chat.estuary.core.InboxQuery
import chat.estuary.core.Member
import chat.estuary.core.CuteEvent
import chat.estuary.core.FormattedText
import chat.estuary.core.MessageBody
import chat.estuary.core.MessageSearchHit
import chat.estuary.core.PackImage
import chat.estuary.core.PinnedMessage
import chat.estuary.core.StarredMessage

/** A display row; [key] is stable across updates of the same item. */
sealed interface TimelineRow {
    val key: String

    data class Bubble(
        override val key: String,
        val event: TimelineEvent,
        /** First of consecutive messages from the same sender (shows name, rounder top). */
        val groupStart: Boolean,
        /** Last of the group (rounder bottom, extra spacing after). */
        val groupEnd: Boolean,
        val showSender: Boolean,
        /** Others' messages in groups leave room for the sender's picture (shown on the last). */
        val avatarSlot: Boolean = false,
    ) : TimelineRow

    /** Photos and videos sent together, shown as one grid (see `Gallery.kt`). */
    data class Gallery(
        override val key: String,
        val events: List<TimelineEvent>,
        val groupStart: Boolean,
        val groupEnd: Boolean,
        val showSender: Boolean,
        val avatarSlot: Boolean,
    ) : TimelineRow

    data class Notice(override val key: String, val change: StateChange) : TimelineRow

    /** A call in the chat ([isOwn]: the user made it), to call back or join from. */
    data class CallLog(
        override val key: String,
        val call: StateChange.CallLog,
        val isOwn: Boolean,
        val timestampMs: Long,
    ) : TimelineRow
    data class DateDivider(override val key: String, val timestampMs: ULong) : TimelineRow
    data class ReadMarker(override val key: String) : TimelineRow
    data class Start(override val key: String) : TimelineRow
}

data class TimelineUiState(
    /** Oldest first; `null` while the timeline opens. */
    val rows: List<TimelineRow>? = null,
    val paginating: Boolean = false,
    /** Loading older messages failed: not tried again by itself until the user scrolls. */
    val olderFailed: Boolean = false,
    val reachedStart: Boolean = false,
    val error: String? = null,
    /** The newest event, e.g. for the notification behind a bubble. */
    val latest: TimelineEvent? = null,
    /** The message the composer replies to. */
    val replyTo: TimelineEvent? = null,
    /**
     * The message the keyboard's ↑ and ↓ are on from the composer (its row's [TimelineRow.key]),
     * shown highlighted; it's also [replyTo] when it can be replied to, and the message commands
     * (`/edit`, `/react`, …) act on it.
     */
    val keyboardTarget: String? = null,
    /** The user's message being edited in the composer. */
    val editing: TimelineEvent? = null,
    /** Messages selected (event ids) for copying, forwarding or deleting several at once. */
    val selected: Set<String> = emptySet(),
    /** Pinned messages, oldest pin first. */
    val pinned: List<PinnedMessage> = emptyList(),
    /** Starred messages (event ids). */
    val starred: Set<String> = emptySet(),
    /** "Reply privately": the group message the composer answers here. */
    val privateReply: PrivateReply? = null,
    /** Search in this chat: matches (`null`: no search yet). */
    val searchHits: List<MessageSearchHit>? = null,
    val searching: Boolean = false,
)

/**
 * Which messages the app can't show leave a note in a chat (Settings › Messages). Those that
 * couldn't be decrypted are another kind, and always show.
 */
data class UnsupportedShown(
    val show: Boolean = true,
    /** Not those whose type starts with one of these (Matrix). */
    val hiddenTypes: List<String> = emptyList(),
    /** Not these types: what the chat's widgets read or send with the user's permission. */
    val widgetTypes: Set<String> = emptySet(),
) {
    fun shows(eventType: String?): Boolean = when {
        // WhatsApp: only the phone can show it; the user would otherwise not know it came.
        eventType != null && (eventType == "unavailable" || eventType.startsWith("view_once")) -> true
        !show -> false
        eventType == null -> true
        else -> eventType !in widgetTypes && hiddenTypes.none { eventType.startsWith(it) }
    }
}

class TimelineViewModel(
    private val holder: CoreHolder,
    /** For what goes on when the chat is closed (marking it read). */
    private val appScope: CoroutineScope,
    private val chat: ChatRef,
    private val isDirect: Boolean,
    /** Shows this thread (its first message's event id) instead of the chat. */
    private val threadRoot: String? = null,
    /** Room events (joins, leaves, name changes, …) show; else only messages do. */
    private val showRoomEvents: Flow<Boolean> = flowOf(true),
    /** Which messages the app can't show appear as a note; the others are left out. */
    private val unsupported: Flow<UnsupportedShown> = flowOf(UnsupportedShown()),
) : ViewModel() {

    private var timeline: ChatTimeline? = null
    private val opened = viewModelScope.async {
        val core = holder.get()
        (if (threadRoot != null) core.openThread(chat, threadRoot) else core.openTimeline(chat)).also { timeline = it }
    }

    private val _state = MutableStateFlow(TimelineUiState())
    val state: StateFlow<TimelineUiState> = _state.asStateFlow()

    private var markReadJob: Job? = null

    /** The chat as the inbox shows it (for its avatar). */
    val summary: StateFlow<ChatSummary?> = flow {
        emitAll(
            holder.get()
                .inboxFlow(InboxQuery(accountId = chat.accountId, chatIds = listOf(chat.id)), 1)
                .map { it.chats.firstOrNull() },
        )
    }
        .catch { emit(null) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** A WhatsApp group's details (`null` elsewhere, and until read): see [refreshDetails]. */
    private val groupDetails = MutableStateFlow<ChatDetails?>(null)
    private var detailsJob: Job? = null

    /**
     * Reads the group's details again: when the chat opens or shows again, and after something
     * happened in the group (someone left, its settings changed).
     */
    fun refreshDetails() {
        if (chat.network != NetworkKind.WHATS_APP || isDirect) return
        detailsJob?.cancel()
        detailsJob = viewModelScope.launch {
            try {
                groupDetails.value = holder.get().chatDetails(chat)
            } catch (_: CoreException) {
                // As before.
            }
        }
    }

    private fun detail(of: (ChatDetails) -> Boolean): StateFlow<Boolean> =
        groupDetails.map { it != null && of(it) }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * A WhatsApp group where only admins may send messages and the user isn't one: the composer
     * says so and only runs commands. Not in a thread there: anyone may answer an announcement.
     */
    val onlyAdminsPost: StateFlow<Boolean> = detail { threadRoot == null && !it.can.send }

    /** A group the user is no longer in: its messages stay, but nothing can be sent. */
    val hasLeft: StateFlow<Boolean> = detail { it.hasLeft }

    /** A community's announcements: answers to a message go in its thread, not in the chat. */
    val answersInThreads: StateFlow<Boolean> = detail { it.answersInThreads }

    /** A WhatsApp group whose members may report messages to its admins. */
    val adminReports: StateFlow<Boolean> = detail { it.adminReports == true }

    /** Who else is typing or recording a voice message; followed only while the chat is on screen. */
    val typing: StateFlow<TypingActivity> = flow { emitAll(opened.await().typingActivityFlow()) }
        .catch { emit(TypingActivity(emptyList(), emptyList())) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(0), TypingActivity(emptyList(), emptyList()))

    /** Direct chats (WhatsApp): the other person online, or when last seen; `null` if unknown. */
    val presence: StateFlow<PersonPresence?> = flow<PersonPresence?> { emitAll(opened.await().presenceFlow()) }
        .catch { emit(null) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(0), null)

    /** WhatsApp: the user's messages WhatsApp keeps to send later in this chat, soonest first. */
    private val _held = MutableStateFlow<List<WhatsAppHeldMessage>>(emptyList())
    val held: StateFlow<List<WhatsAppHeldMessage>> = _held.asStateFlow()
    private var heldJob: Job? = null

    /** Reads [held] again, and again each time the soonest is due (it goes into the chat then). */
    private fun loadHeld() {
        if (chat.network != NetworkKind.WHATS_APP || threadRoot != null) return
        heldJob?.cancel()
        heldJob = viewModelScope.launch {
            while (true) {
                val list = try {
                    holder.get().whatsappHeldMessages(chat)
                } catch (_: CoreException) {
                    return@launch
                }
                _held.value = list
                val next = list.minOfOrNull { it.atMs } ?: return@launch
                delay((next - epochMillis()).coerceAtLeast(0) + HELD_RECHECK_MS)
            }
        }
    }

    /**
     * Has WhatsApp keep [message] and send it at [atMs] (Unix ms), even with Estuary closed.
     * `false` (with why under the chat) if WhatsApp won't, as where it doesn't offer it yet.
     */
    suspend fun scheduleOnWhatsApp(message: ComposedMessage, atMs: Long): Boolean = try {
        holder.get().whatsappScheduleMessage(chat, message.body, message.mentions, atMs)
        _state.update { it.copy(replyTo = null, keyboardTarget = null) }
        loadHeld()
        notice(Res.string.scheduled_whatsapp_for.with(scheduledTime(atMs)))
        true
    } catch (e: CoreException) {
        _state.update { it.copy(error = e.userMessage()) }
        false
    }

    /** Calls off [message]: WhatsApp doesn't send it. */
    fun unschedule(message: WhatsAppHeldMessage) {
        viewModelScope.launch {
            try {
                holder.get().whatsappUnschedule(chat, message.id)
            } catch (e: CoreException) {
                _state.update { it.copy(error = e.userMessage()) }
            }
            loadHeld()
        }
    }

    /** Repeats "recording" to the others while a voice message is recorded. */
    private var recordingJob: Job? = null

    /** When we last told the others we're typing (0: we aren't). */
    private var typingSentAt = 0L
    private var stopTypingJob: Job? = null

    /** Messages deleted for the user here (Matrix has no such thing on the server). */
    private val hidden = kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())

    /** Unread messages when the chat opened, for the "new messages" divider. */
    private val unreadAtOpen = viewModelScope.async {
        if (threadRoot != null) return@async 0
        try {
            val core = holder.get()
            val summary = core.inboxFlow(
                InboxQuery(accountId = chat.accountId, chatIds = listOf(chat.id)),
                1,
            ).first().chats.firstOrNull()
            summary?.unreadCount?.toInt() ?: 0
        } catch (_: CoreException) {
            0
        }
    }

    /** How many messages were unread when the chat opened (0 in a thread). */
    suspend fun unreadWhenOpened(): Int = unreadAtOpen.await()

    /** The message the divider goes above, fixed once found. */
    @Volatile private var dividerBefore: String? = null
    @Volatile private var dividerFound = false

    private fun withDivider(rows: List<TimelineRow>, unread: Int): List<TimelineRow> {
        if (unread <= 0 || rows.any { it is TimelineRow.ReadMarker }) return rows
        if (!dividerFound) {
            val others = rows.filterIsInstance<TimelineRow.Bubble>().filter { !it.event.isOwn }
            if (others.size < unread && rows.firstOrNull() !is TimelineRow.Start) return rows
            dividerBefore = (others.getOrNull(others.size - unread) ?: others.firstOrNull())?.event?.eventId
            dividerFound = true
        }
        val anchor = dividerBefore ?: return rows
        val index = rows.indexOfFirst { it is TimelineRow.Bubble && it.event.eventId == anchor }
        if (index < 0) return rows
        return rows.toMutableList().apply { add(index, TimelineRow.ReadMarker("divider:$anchor")) }
    }

    init {
        loadHeld()
        // Pinned messages: now and (Matrix) whenever anyone pins, unpins or edits one.
        viewModelScope.launch {
            try {
                opened.await().pinnedFlow().collect { pinned -> _state.update { it.copy(pinned = pinned) } }
            } catch (_: CoreException) {
            }
        }
        viewModelScope.launch {
            try {
                val core = holder.get()
                _state.update { it.copy(starred = core.starredMessages(chat).map { s -> s.eventId }.toSet()) }
                hidden.value = core.hiddenMessages(chat).toSet()
            } catch (_: CoreException) {
            }
        }
        viewModelScope.launch {
            try {
                opened.await().itemsFlow()
                    .combine(hidden) { all, hidden -> all to hidden }
                    .combine(showRoomEvents.combine(unsupported) { e, u -> e to u }.distinctUntilChanged()) {
                            (all, hidden), shown ->
                        Triple(all, hidden, shown)
                    }
                    .combine(hasLeft) { (all, hidden, shown), left ->
                        // Nothing can be sent to a group the user left: no replying or editing.
                        Triple(if (left) all.map(::readOnly) else all, hidden, shown)
                    }
                    .map { (all, hidden, shown) ->
                        val (showEvents, unknown) = shown
                        // Thread replies belong in their thread, not in the chat.
                        val items = if (threadRoot != null) {
                            all
                        } else {
                            all.filter { (it.content as? TimelineItemContent.Event)?.event?.threadRoot == null }
                        }.filter { (it.content as? TimelineItemContent.Event)?.event?.eventId !in hidden }
                            .let { if (showEvents) it else withoutRoomEvents(it) }
                            .filter { item -> unsupportedIn(item)?.let { unknown.shows(it.eventType) } ?: true }
                        withGalleries(withDivider(toRows(items, isDirect), unreadAtOpen.await())) to
                            items.lastOrNull { it.message() != null }.message()
                    }
                    .flowOn(Dispatchers.Default)
                    .collect { (rows, latest) ->
                        // Something happened in the group: what the user may do there may differ.
                        val notice = (rows.lastOrNull() as? TimelineRow.Notice)?.key
                        if (notice != null && _state.value.rows.let { it != null && it.lastOrNull()?.key != notice }) refreshDetails()
                        _state.update { state ->
                            state.copy(
                                rows = rows,
                                reachedStart = state.reachedStart || rows.firstOrNull() is TimelineRow.Start,
                                latest = latest,
                            )
                        }
                    }
            } catch (e: CoreException) {
                _state.update { it.copy(rows = emptyList(), error = e.userMessage()) }
            }
        }
    }

    fun loadOlder() {
        val current = _state.value
        if (current.paginating || current.reachedStart || current.rows == null) return
        _state.update { it.copy(paginating = true, olderFailed = false) }
        viewModelScope.launch {
            try {
                val reachedStart = opened.await().paginateBackwards()
                _state.update { it.copy(reachedStart = it.reachedStart || reachedStart) }
            } catch (e: CoreException) {
                _state.update { it.copy(error = e.userMessage(), olderFailed = true) }
            } finally {
                _state.update { it.copy(paginating = false) }
            }
        }
    }

    /** Stars or unstars a message (a copy is kept for the Starred list). */
    fun star(event: TimelineEvent, chatName: String) {
        val id = event.eventId ?: return
        val starred = id in _state.value.starred
        _state.update { it.copy(starred = if (starred) it.starred - id else it.starred + id) }
        viewModelScope.launch {
            try {
                val core = holder.get()
                if (starred) {
                    core.unstarMessage(chat, id)
                } else {
                    val body = (event.content as? EventContent.Message)?.body ?: return@launch
                    core.starMessage(
                        StarredMessage(
                            chat = chat,
                            chatName = chatName,
                            eventId = id,
                            senderName = if (event.isOwn) null else event.senderName ?: event.senderId,
                            isOwn = event.isOwn,
                            timestampMs = event.timestampMs,
                            body = body,
                        ),
                    )
                }
            } catch (e: CoreException) {
                _state.update { it.copy(error = e.userMessage()) }
            }
        }
    }

    /** Deletes a message for the user only. */
    fun deleteForMe(event: TimelineEvent) {
        val id = event.eventId ?: return
        hidden.value = hidden.value + id
        viewModelScope.launch {
            try {
                holder.get().deleteForMe(chat, id)
            } catch (e: CoreException) {
                hidden.value = hidden.value - id
                _state.update { it.copy(error = e.userMessage()) }
            }
        }
    }

    private var searchJob: Job? = null

    /** Searches this chat (two letters at least). */
    fun search(text: String) {
        searchJob?.cancel()
        if (text.trim().length < 2) {
            _state.update { it.copy(searchHits = null, searching = false) }
            return
        }
        _state.update { it.copy(searching = true) }
        searchJob = viewModelScope.launch {
            val hits = try {
                holder.get().searchChat(chat, text.trim(), null, 50u).hits
            } catch (_: CoreException) {
                emptyList()
            }
            _state.update { it.copy(searchHits = hits, searching = false) }
        }
    }

    fun clearSearch() {
        searchJob?.cancel()
        _state.update { it.copy(searchHits = null, searching = false) }
    }

    suspend fun imagePacks(): List<ImagePack> = opened.await().imagePacks()

    fun sendSticker(image: PackImage) {
        viewModelScope.launch {
            try {
                opened.await().sendSticker(image)
            } catch (e: CoreException) {
                _state.update { it.copy(error = e.userMessage()) }
            }
        }
    }

    fun setPrivateReply(reply: PrivateReply?) {
        _state.update { it.copy(privateReply = reply, replyTo = null, editing = null, keyboardTarget = null) }
    }

    fun send(message: ComposedMessage) {
        if (message.body.isBlank() && message.html.isNullOrBlank()) return
        val editingEvent = _state.value.editing
        // An action (/me) stays one when edited.
        val wasEmote = (editingEvent?.content as? EventContent.Message)?.body is MessageBody.Emote
        val text = FormattedText(
            body = message.body,
            html = message.html,
            markdown = message.markdown,
            emote = message.emote || wasEmote,
        )
        val mentions = message.mentions
        val privateReply = _state.value.privateReply
        val privateReplyEventId = privateReply?.event?.eventId
        if (privateReply != null && privateReplyEventId != null) {
            _state.update { it.copy(privateReply = null) }
            stopTyping()
            viewModelScope.launch {
                try {
                    opened.await().sendPrivateReplyFormatted(text, mentions, privateReply.fromChat.id, privateReplyEventId)
                } catch (e: CoreException) {
                    _state.update { it.copy(error = e.userMessage()) }
                }
            }
            return
        }
        val replyTo = _state.value.replyTo?.eventId
        val editing = editingEvent?.eventId
        _state.update { it.copy(replyTo = null, editing = null, keyboardTarget = null) }
        stopTyping()
        viewModelScope.launch {
            try {
                val timeline = opened.await()
                if (editing != null) timeline.editFormatted(editing, text, mentions) else timeline.sendFormatted(text, replyTo, mentions)
            } catch (e: CoreException) {
                _state.update { it.copy(error = e.userMessage()) }
            }
        }
    }

    /** Shows [text] under the chat (a command's result, or how it's used). */
    fun notice(text: String) = _state.update { it.copy(error = text) }

    /** [text] once loaded (shared strings load asynchronously). */
    fun notice(text: UiText) {
        viewModelScope.launch { notice(text.load()) }
    }

    /** Sends one of FluffyChat's cute events (`/hug`, …). */
    suspend fun sendCute(event: CuteEvent) = opened.await().sendCuteEvent(event)

    fun startReply(event: TimelineEvent) {
        if (event.canReply && event.eventId != null) _state.update { it.copy(replyTo = event, editing = null, keyboardTarget = null) }
    }

    fun retry(event: TimelineEvent) = local(event) { id -> retrySend(id) }

    /**
     * Removes the user's message that failed, or that is still being sent: it disappears at once,
     * and should it still go out, the core deletes it for everyone straight away.
     */
    fun discard(event: TimelineEvent) = local(event) { id -> discardSend(id) }

    private fun local(event: TimelineEvent, block: suspend ChatTimeline.(String) -> Unit) {
        val id = event.localId ?: event.eventId ?: return
        viewModelScope.launch {
            try {
                opened.await().block(id)
            } catch (e: CoreException) {
                _state.update { it.copy(error = e.userMessage()) }
            }
        }
    }

    fun pin(event: TimelineEvent, pinned: Boolean) {
        pin(event.eventId ?: return, pinned)
    }

    /** Reports [event] to the WhatsApp group's admins (not to WhatsApp). */
    fun reportToAdmins(event: TimelineEvent, done: String) {
        val eventId = event.eventId ?: return
        viewModelScope.launch {
            try {
                holder.get().report(chat, eventId, "")
                notice(done)
            } catch (e: CoreException) {
                _state.update { it.copy(error = e.userMessage()) }
            }
        }
    }

    /** Pins [event] for [seconds] (WhatsApp: a day, a week or 30 days), or (`null`) until unpinned. */
    fun pinFor(event: TimelineEvent, seconds: ULong?) {
        val eventId = event.eventId ?: return
        viewModelScope.launch {
            try {
                opened.await().pinFor(eventId, seconds)
                loadPinned()
            } catch (e: CoreException) {
                _state.update { it.copy(error = e.userMessage()) }
            }
        }
    }

    fun pin(eventId: String, pinned: Boolean) {
        viewModelScope.launch {
            try {
                opened.await().pin(eventId, pinned)
                loadPinned()
            } catch (e: CoreException) {
                _state.update { it.copy(error = e.userMessage()) }
            }
        }
    }

    fun loadPinned() {
        viewModelScope.launch {
            try {
                val pinned = opened.await().pinned()
                _state.update { it.copy(pinned = pinned) }
            } catch (_: CoreException) {
            }
        }
    }

    suspend fun editHistory(event: TimelineEvent): List<EditVersion> {
        val id = event.eventId ?: return emptyList()
        return try {
            opened.await().editHistory(id)
        } catch (e: CoreException) {
            _state.update { it.copy(error = e.userMessage()) }
            emptyList()
        }
    }

    suspend fun eventSource(event: TimelineEvent): String? {
        val id = event.eventId ?: return null
        return try {
            opened.await().eventSource(id)
        } catch (e: CoreException) {
            _state.update { it.copy(error = e.userMessage()) }
            null
        }
    }

    suspend fun members(query: String): List<Member> =
        try {
            opened.await().members(query, 8u)
        } catch (_: CoreException) {
            emptyList()
        }

    /** "Message info": when [event] was sent, who received and read it. Throws [CoreException]. */
    suspend fun messageInfo(event: TimelineEvent): MessageInfo =
        opened.await().messageInfo(event.eventId.orEmpty())

    fun toggleSelected(event: TimelineEvent) {
        val id = event.eventId ?: return
        _state.update { it.copy(selected = if (id in it.selected) it.selected - id else it.selected + id) }
    }

    /**
     * Selects all of [events] (a gallery's photos, which are selected together), or unselects
     * them if all already are.
     */
    fun toggleSelectedAll(events: List<TimelineEvent>) {
        val ids = events.mapNotNull { it.eventId }.toSet()
        if (ids.isEmpty()) return
        _state.update { it.copy(selected = if (it.selected.containsAll(ids)) it.selected - ids else it.selected + ids) }
    }

    fun clearSelection() = _state.update { it.copy(selected = emptySet()) }

    /** The selected messages, oldest first (a gallery's photos included). */
    fun selectedEvents(): List<TimelineEvent> {
        val ids = _state.value.selected
        return _state.value.rows.orEmpty().flatMap { it.messages }.filter { it.eventId in ids }
    }

    /** Deletes the selected messages for everyone (those that can be), or for the user only. */
    fun deleteSelected(forEveryone: Boolean) {
        val events = selectedEvents()
        clearSelection()
        if (forEveryone) events.filter { it.canDelete }.forEach(::delete) else events.forEach(::deleteForMe)
    }

    /** Stars the selected messages, or unstars them all if they all are. */
    fun starSelected(chatName: String) {
        val events = selectedEvents().filter { it.eventId != null && it.content is EventContent.Message }
        clearSelection()
        val allStarred = events.all { it.eventId in _state.value.starred }
        events.filter { (it.eventId in _state.value.starred) == allStarred }.forEach { star(it, chatName) }
    }

    fun startEdit(event: TimelineEvent) {
        if (event.canEdit && event.eventId != null) _state.update { it.copy(editing = event, replyTo = null, keyboardTarget = null) }
    }

    fun cancelEdit() = _state.update { it.copy(editing = null) }

    /** The user's newest message whose text can still be changed (what `/edit` changes with none chosen). */
    fun lastOwnEditable(): TimelineEvent? = _state.value.rows.orEmpty().asReversed()
        .firstNotNullOfOrNull { row -> (row as? TimelineRow.Bubble)?.event?.takeIf { it.isOwn && it.editable() } }

    /** Edits the user's newest message that can still be edited (`/edit` with none chosen); false if none. */
    fun editLastOwn(): Boolean {
        startEdit(lastOwnEditable() ?: return false)
        return true
    }

    fun toggleReaction(event: TimelineEvent, key: String) = action(event) { id -> toggleReaction(id, key) }

    fun delete(event: TimelineEvent) = action(event) { id -> delete(id) }

    fun vote(event: TimelineEvent, answers: List<String>) = action(event) { id -> vote(id, answers) }

    fun endPoll(event: TimelineEvent) = action(event) { id -> endPoll(id) }

    /** Adds [answer] to the poll [event] (one that lets everyone add answers). */
    fun respondToEvent(event: TimelineEvent, response: EventResponse) =
        action(event) { id -> respondToEvent(id, response) }

    fun sendEvent(event: NewEvent) {
        viewModelScope.launch {
            try {
                opened.await().sendEvent(event)
            } catch (e: CoreException) {
                _state.update { it.copy(error = e.userMessage()) }
            }
        }
    }

    fun addPollAnswer(event: TimelineEvent, answer: String) = action(event) { id -> addPollAnswer(id, answer) }

    fun sendPoll(poll: NewPoll) {
        viewModelScope.launch {
            try {
                opened.await().sendPoll(
                    poll.question,
                    poll.answers,
                    poll.maxSelections.coerceAtLeast(1).toUInt(),
                    poll.disclosed,
                    poll.allowAddAnswers,
                    poll.endsAtMs?.toULong(),
                    poll.anonymous,
                    poll.correctAnswer,
                )
            } catch (e: CoreException) {
                _state.update { it.copy(error = e.userMessage()) }
            }
        }
    }

    /** Shares a place (`name`: what it is, if given). */
    fun sendLocation(latitude: Double, longitude: Double, name: String?) {
        viewModelScope.launch {
            try {
                opened.await().sendLocation(latitude, longitude, name)
            } catch (e: CoreException) {
                _state.update { it.copy(error = e.userMessage()) }
            }
        }
    }

    /** Shares a contact card. */
    fun sendContact(name: String, phone: String) {
        viewModelScope.launch {
            try {
                opened.await().sendContact(name, listOf(phone))
            } catch (e: CoreException) {
                _state.update { it.copy(error = e.userMessage()) }
            }
        }
    }

    private fun action(event: TimelineEvent, block: suspend ChatTimeline.(String) -> Unit) {
        val id = event.eventId ?: return
        viewModelScope.launch {
            try {
                opened.await().block(id)
            } catch (e: CoreException) {
                _state.update { it.copy(error = e.userMessage()) }
            }
        }
    }

    /** The composer's text changed: tell the others we're typing (at most every few seconds). */
    fun onComposerChanged(text: String) {
        if (text.isBlank()) {
            stopTyping()
            return
        }
        val now = elapsedRealtimeMillis()
        if (now - typingSentAt > TYPING_REPEAT_MS) {
            typingSentAt = now
            viewModelScope.launch { sendTyping(true) }
        }
        stopTypingJob?.cancel()
        stopTypingJob = viewModelScope.launch {
            delay(TYPING_IDLE_MS)
            stopTyping()
        }
    }

    private fun stopTyping() {
        stopTypingJob?.cancel()
        if (typingSentAt == 0L) return
        typingSentAt = 0L
        viewModelScope.launch { sendTyping(false) }
    }

    private suspend fun sendTyping(typing: Boolean) {
        try {
            opened.await().setTyping(typing)
        } catch (_: CoreException) {
            // Best effort.
        }
    }

    /** A voice message is being recorded (or no longer): the others see "recording audio…" (WhatsApp). */
    fun onRecording(recording: Boolean) {
        recordingJob?.cancel()
        recordingJob = null
        if (recording) {
            stopTyping()
            recordingJob = viewModelScope.launch {
                while (true) {
                    try {
                        opened.await().setRecording(true)
                    } catch (_: CoreException) {
                        // Best effort.
                    }
                    delay(TYPING_REPEAT_MS)
                }
            }
        } else {
            viewModelScope.launch {
                try {
                    opened.await().setRecording(false)
                } catch (_: CoreException) {
                    // Best effort.
                }
            }
        }
    }

    fun cancelReply() = _state.update { it.copy(replyTo = null, keyboardTarget = null) }

    /**
     * Moves the keyboard's highlight [step] messages (-1: older, 1: newer) from the one it's on,
     * or from below the newest when it's on none; past the newest it goes. A message that can be
     * replied to becomes the reply too. Near the oldest loaded, older ones are loaded. False if
     * nothing changed (no messages, or ↓ with none highlighted).
     */
    fun moveTarget(step: Int): Boolean {
        val current = _state.value
        val stops = targetStops(current.rows ?: return false)
        if (stops.isEmpty()) return false
        val at = stops.indexOfFirst { it.key == current.keyboardTarget }
        val next = targetStep(stops.size, at, step) ?: return false
        if (next > stops.lastIndex) {
            clearTarget()
            return true
        }
        val row = stops[next]
        val event = targetEvent(row) ?: return false
        _state.update {
            it.copy(
                keyboardTarget = row.key,
                replyTo = event.takeIf { e -> e.canReply && e.eventId != null },
                editing = null,
                privateReply = null,
            )
        }
        if (next < TARGET_LOAD_AHEAD) loadOlder()
        return true
    }

    /** No message highlighted (and the reply it made goes too). */
    fun clearTarget() = _state.update { it.copy(keyboardTarget = null, replyTo = if (it.keyboardTarget != null) null else it.replyTo) }

    /** The highlighted message, if it's still there. */
    fun targetEvent(): TimelineEvent? {
        val current = _state.value
        val key = current.keyboardTarget ?: return null
        return current.rows?.firstOrNull { it.key == key }?.let(::targetEvent)
    }

    /**
     * What a file sent now replies to: the reply being written (a message here), else the private
     * reply (a group's message). Both are cleared: the file is that reply.
     */
    fun takeReply(): ReplyTarget? {
        val current = _state.value
        val target = current.replyTo?.eventId?.let { ReplyTarget(it) }
            ?: current.privateReply?.let { reply -> reply.event.eventId?.let { ReplyTarget(it, reply.fromChat.id) } }
        _state.update { it.copy(replyTo = null, privateReply = null, keyboardTarget = null) }
        return target
    }

    /** Whether [markAsRead] has run: the first time, it doesn't wait. */
    private var markedRead = false

    /**
     * Everything here counts as read: at once when the chat opens, so its dot goes even if it's
     * only looked at for a moment, then shortly after each new message. It goes on when the chat
     * is closed meanwhile; the core sends the receipts, now or once it can.
     */
    fun markAsRead() {
        val wait = if (markedRead) MARK_READ_DEBOUNCE_MS else 0
        markedRead = true
        markReadJob?.cancel()
        markReadJob = appScope.launch {
            delay(wait)
            try {
                if (threadRoot != null) {
                    opened.await().markAsRead()
                } else {
                    // Counted first, for the "new messages" divider.
                    unreadAtOpen.join()
                    holder.get().markChatRead(chat)
                }
            } catch (_: CoreException) {
                // Best effort; again with the next message.
            } catch (e: IllegalStateException) {
                // A thread closed while this waited: its timeline is gone, and can't be called.
                if (e is CancellationException) throw e
            }
        }
    }

    fun dismissError() = _state.update { it.copy(error = null) }

    override fun onCleared() {
        timeline?.close()
    }

    private companion object {
        const val MARK_READ_DEBOUNCE_MS = 750L
        const val TYPING_REPEAT_MS = 4_000L
        /** How long after a held message is due its list is read again (it has gone out by then). */
        const val HELD_RECHECK_MS = 30_000L
        const val TYPING_IDLE_MS = 5_000L
    }
}

private const val GROUP_WINDOW_MS = 5 * 60 * 1000L

private fun TimelineItem?.message(): TimelineEvent? {
    val event = (this?.content as? TimelineItemContent.Event)?.event ?: return null
    return event.takeIf { it.content is EventContent.Message }
}

/** [item] with nothing to do to it that would send something. */
private fun readOnly(item: TimelineItem): TimelineItem {
    val event = (item.content as? TimelineItemContent.Event)?.event ?: return item
    return item.copy(content = TimelineItemContent.Event(event.copy(canReply = false, canEdit = false, canDelete = false)))
}

/** The message in [item], if it's of a kind the app can't show. */
private fun unsupportedIn(item: TimelineItem): MessageBody.Unsupported? =
    ((item.content as? TimelineItemContent.Event)?.event?.content as? EventContent.Message)?.body as? MessageBody.Unsupported

/**
 * [items] without room events (joins, leaves, name and topic changes, …), keeping calls and the
 * room's creation, and without the date dividers that are left with nothing under them.
 */
private fun withoutRoomEvents(items: List<TimelineItem>): List<TimelineItem> {
    val kept = items.filter { item ->
        val change = ((item.content as? TimelineItemContent.Event)?.event?.content as? EventContent.State)?.change
        change == null || change is StateChange.Call || change is StateChange.CallLog ||
            change is StateChange.RoomCreated
    }
    return kept.filterIndexed { i, item ->
        if (item.content !is TimelineItemContent.DateDivider) return@filterIndexed true
        val next = kept.getOrNull(i + 1)?.content
        next != null && next !is TimelineItemContent.DateDivider
    }
}

private fun sameGroup(earlier: TimelineEvent?, later: TimelineEvent?): Boolean =
    earlier != null && later != null && earlier.senderId == later.senderId &&
        later.timestampMs.toLong() - earlier.timestampMs.toLong() in 0..GROUP_WINDOW_MS

fun toRows(items: List<TimelineItem>, isDirect: Boolean): List<TimelineRow> {
    val rows = ArrayList<TimelineRow>(items.size)
    // The list needs unique keys: an item that comes twice (a message stored twice) shows once.
    val seen = HashSet<String>(items.size * 2)
    items.forEachIndexed { i, item ->
        if (!seen.add(item.id)) return@forEachIndexed
        when (val content = item.content) {
            is TimelineItemContent.Event -> when (val eventContent = content.event.content) {
                is EventContent.State -> rows += when (val change = eventContent.change) {
                    is StateChange.CallLog ->
                        TimelineRow.CallLog(item.id, change, content.event.isOwn, content.event.timestampMs.toLong())
                    else -> TimelineRow.Notice(item.id, change)
                }
                is EventContent.Message -> {
                    val event = content.event
                    val groupStart = !sameGroup(items.getOrNull(i - 1).message(), event)
                    rows += TimelineRow.Bubble(
                        key = item.id,
                        event = event,
                        groupStart = groupStart,
                        groupEnd = !sameGroup(event, items.getOrNull(i + 1).message()),
                        showSender = groupStart && !event.isOwn && !isDirect,
                        avatarSlot = !event.isOwn && !isDirect,
                    )
                }
            }
            is TimelineItemContent.DateDivider -> rows += TimelineRow.DateDivider(item.id, content.timestampMs)
            is TimelineItemContent.ReadMarker -> rows += TimelineRow.ReadMarker(item.id)
            is TimelineItemContent.TimelineStart -> rows += TimelineRow.Start(item.id)
        }
    }
    return rows
}

/**
 * Where the keyboard's highlight goes among [count] messages (oldest first) from [at] (-1: none)
 * by [step]: an index; [count] (past the newest), meaning none; `null` when it doesn't move (no
 * messages, or ↓ with none highlighted). It stays on the oldest loaded rather than going past it.
 */
internal fun targetStep(count: Int, at: Int, step: Int): Int? = when {
    count == 0 -> null
    at >= 0 -> (at + step).coerceIn(0, count)
    step < 0 -> count - 1
    else -> null
}

/** The rows the keyboard's highlight stops at: messages (a gallery is one), oldest first. */
internal fun targetStops(rows: List<TimelineRow>): List<TimelineRow> =
    rows.filter { it is TimelineRow.Bubble || it is TimelineRow.Gallery }

/** The message a highlighted row stands for: a gallery's newest photo. */
internal fun targetEvent(row: TimelineRow): TimelineEvent? = when (row) {
    is TimelineRow.Bubble -> row.event
    is TimelineRow.Gallery -> row.events.lastOrNull()
    else -> null
}

/** Older messages are loaded once the highlight is this close to the oldest loaded. */
private const val TARGET_LOAD_AHEAD = 5
