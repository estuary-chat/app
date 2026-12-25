package chat.estuary.ui.inbox

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import chat.estuary.core.Account
import chat.estuary.core.ChatKind
import chat.estuary.core.ChatList
import chat.estuary.core.ChatRef
import chat.estuary.core.ChatSummary
import chat.estuary.core.ConnectionState
import chat.estuary.core.CoreException
import chat.estuary.core.CoreHolder
import chat.estuary.core.CoreState
import chat.estuary.core.InboxPage
import chat.estuary.core.InboxQuery
import chat.estuary.core.NetworkKind
import chat.estuary.core.inboxFlow
import chat.estuary.core.userMessage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Quick filters of the chat list, like Element X's: any combination that makes sense (selecting
 * one hides those it [excludes]).
 */
enum class ChatFilter {
    Unread,
    People,
    Rooms,
    Favourites,
    LowPriority,
    Invites,
    Matrix,
    WhatsApp,
    /** WhatsApp channels the user follows (only offered with Preferences â€º WhatsApp Channels on). */
    Channels,
    ;

    fun excludes(other: ChatFilter): Boolean = other != this && when (this) {
        Invites -> other != Matrix && other != WhatsApp
        Unread, Favourites, LowPriority, People, Rooms, Channels -> other == Invites || pair(other)
        Matrix, WhatsApp -> pair(other)
    }

    private fun pair(other: ChatFilter) = setOf(this, other) in exclusivePairs

    private companion object {
        val exclusivePairs = setOf(
            setOf(People, Rooms),
            setOf(Favourites, LowPriority),
            setOf(Matrix, WhatsApp),
            // A channel is neither a person nor a room, and only WhatsApp has them.
            setOf(People, Channels),
            setOf(Rooms, Channels),
            setOf(Matrix, Channels),
        )
    }
}

/** The core query for a set of [ChatFilter]s. */
fun Set<ChatFilter>.toQuery(): InboxQuery = InboxQuery(
    network = when {
        ChatFilter.Matrix in this -> NetworkKind.MATRIX
        ChatFilter.WhatsApp in this -> NetworkKind.WHATS_APP
        else -> null
    },
    unreadOnly = ChatFilter.Unread in this,
    kind = when {
        ChatFilter.People in this -> ChatKind.PEOPLE
        ChatFilter.Rooms in this -> ChatKind.GROUPS
        ChatFilter.Channels in this -> ChatKind.CHANNELS
        else -> null
    },
    favouritesOnly = ChatFilter.Favourites in this,
    lowPriorityOnly = ChatFilter.LowPriority in this,
    invitesOnly = ChatFilter.Invites in this,
)

data class InboxUiState(
    /** The chats loaded so far (see [hasMore]); `null` until the first page arrives. */
    val chats: List<ChatSummary>? = null,
    /** More chats match than are loaded; scrolling down loads them. */
    val hasMore: Boolean = false,
    /** Active quick filters, in the order they were picked. */
    val filters: List<ChatFilter> = emptyList(),
    /** Only this account's chats (picked with a long press on the Chats tab). */
    val account: String? = null,
    /** All accounts, for starting chats. */
    val accounts: List<Account> = emptyList(),
    /** The account whose connection is in the worst state, unless all are connected. */
    val connectionIssue: Account? = null,
    /** Invitations with an accept/decline request in flight. */
    val respondingInvites: Set<ChatRef> = emptySet(),
    /** The user's chat lists (WhatsApp lists, Matrix list spaces), for the filter row. */
    val lists: List<ChatList> = emptyList(),
    /** Only this list's chats. */
    val list: ChatList? = null,
)

/** [favouritesFirst]: Settings › Chat list › Favourites at the top. */
@OptIn(ExperimentalCoroutinesApi::class)
class InboxViewModel(private val holder: CoreHolder, favouritesFirst: Flow<Boolean>) : ViewModel() {

    private val filters = MutableStateFlow<List<ChatFilter>>(emptyList())
    private val account = MutableStateFlow<String?>(null)

    /** All chat lists, as last read (see [refreshLists]). */
    private val lists = MutableStateFlow<List<ChatList>>(emptyList())

    /** The list filtered by: its account and id. */
    private val listKey = MutableStateFlow<Pair<String, String>?>(null)

    /** The list filtered by, as it is now (its chats change). */
    private val list: Flow<ChatList?> = combine(listKey, lists) { key, lists ->
        key?.let { (accountId, id) -> lists.firstOrNull { it.accountId == accountId && it.id == id } }
    }.distinctUntilChanged()

    /** How many chats to load; grows by [PAGE_SIZE] as the list is scrolled down. */
    private val limit = MutableStateFlow(PAGE_SIZE)

    /** The core filters and pages the inbox; a new query or limit is a new subscription. */
    private val page: Flow<InboxPage?> =
        combine(filters, limit, account, favouritesFirst.distinctUntilChanged(), list) { filters, limit, account, pinned, list ->
            val query = filters.toSet().toQuery().copy(accountId = account, favouritesFirst = pinned)
            (if (list != null) query.copy(accountId = list.accountId, chatIds = list.chatIds) else query) to limit
        }
            .flatMapLatest { (query, limit) -> flow<InboxPage?> { emitAll(holder.get().inboxFlow(query, limit)) } }
            .onStart { emit(null) }

    private val responding = MutableStateFlow<Set<ChatRef>>(emptySet())

    val state: StateFlow<InboxUiState> =
        combine(
            combine(page, filters, account, holder.state, responding) { page, filters, account, core, responding ->
                InboxUiState(
                    chats = page?.chats,
                    hasMore = page != null && page.chats.size.toUInt() < page.total,
                    filters = filters,
                    account = account,
                    accounts = (core as? CoreState.Running)?.accounts.orEmpty(),
                    connectionIssue = (core as? CoreState.Running)?.accounts?.let(::worstConnection),
                    respondingInvites = responding,
                )
            },
            lists,
            list,
        ) { state, lists, list ->
            // With one account picked, only its lists.
            state.copy(lists = lists.filter { state.account == null || it.accountId == state.account }, list = list)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), InboxUiState())

    private val _messages = Channel<String>(Channel.BUFFERED)

    /** One-off messages for a snackbar. */
    val messages: Flow<String> = _messages.receiveAsFlow()

    private val _openChat = Channel<ChatSummary>(Channel.BUFFERED)

    /** Chats to navigate to once started. */
    val openChat: Flow<ChatSummary> = _openChat.receiveAsFlow()

    fun toggleFilter(filter: ChatFilter) {
        filters.update { current ->
            if (filter in current) current - filter else current.filterNot(filter::excludes) + filter
        }
        limit.value = PAGE_SIZE
    }

    /** Only [id]'s chats, or all accounts' for `null`; network filters make no sense with it. */
    fun setAccount(id: String?) {
        if (id == account.value) return
        account.value = id
        if (id != null) filters.update { it - ChatFilter.Matrix - ChatFilter.WhatsApp }
        if (id != null && listKey.value?.first != id) listKey.value = null
        limit.value = PAGE_SIZE
    }

    /** Only [list]'s chats, or no list for `null`. */
    fun selectList(list: ChatList?) {
        listKey.value = list?.let { it.accountId to it.id }
        limit.value = PAGE_SIZE
    }

    /** Reads the chat lists again (they change here, on the phone, and with the chats in them). */
    fun refreshLists() {
        viewModelScope.launch {
            try {
                val read = holder.get().chatLists()
                lists.value = read
                // A list deleted (here or elsewhere) stops filtering.
                listKey.value?.let { (accountId, id) ->
                    if (read.none { it.accountId == accountId && it.id == id }) listKey.value = null
                }
            } catch (_: CoreException) {
                // Not running yet: the next refresh catches up.
            }
        }
    }

    fun clearFilters() {
        filters.value = emptyList()
        listKey.value = null
        limit.value = PAGE_SIZE
    }

    /** Favourite (Matrix tag / WhatsApp pin) on or off. */
    fun setFavourite(chat: ChatSummary, favourite: Boolean) = launchAction {
        holder.get().setFavourite(chat.chat, favourite)
    }

    /** Low priority (Matrix tag / WhatsApp archive) on or off. */
    fun setLowPriority(chat: ChatSummary, low: Boolean) = launchAction {
        holder.get().setLowPriority(chat.chat, low)
    }

    private fun launchAction(action: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                action()
            } catch (e: CoreException) {
                _messages.send(e.userMessage())
            }
        }
    }

    /** Loads the next page, once the current one has arrived. */
    fun loadMore() {
        val loaded = state.value.chats?.size ?: return
        if (state.value.hasMore && loaded >= limit.value) limit.update { it + PAGE_SIZE }
    }

    /** Accepting opens the chat; declining just removes it from the list (the core updates it). */
    fun respondToInvite(chat: ChatSummary, accept: Boolean) {
        if (chat.chat in responding.value) return
        responding.update { it + chat.chat }
        viewModelScope.launch {
            try {
                holder.get().respondToInvite(chat.chat, accept)
                if (accept) _openChat.send(chat.copy(invite = null))
            } catch (e: CoreException) {
                _messages.send(e.userMessage())
            } finally {
                responding.update { it - chat.chat }
            }
        }
    }
}

/** Chats per page of the inbox. */
const val PAGE_SIZE = 60

/** Picks the account to show in the connection banner: errors first, then offline, then connecting. */
fun worstConnection(accounts: List<Account>): Account? =
    accounts
        .filter { it.connection != ConnectionState.Connected }
        .maxByOrNull {
            when (it.connection) {
                is ConnectionState.SignedOut -> 4
                is ConnectionState.Error -> 3
                ConnectionState.Offline -> 2
                ConnectionState.Connecting -> 1
                ConnectionState.Connected -> 0
            }
        }
