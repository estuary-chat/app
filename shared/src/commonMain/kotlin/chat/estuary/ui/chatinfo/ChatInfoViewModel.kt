package chat.estuary.ui.chatinfo

import chat.estuary.media.MediaTools
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import chat.estuary.core.ChatChange
import chat.estuary.core.ChatDetails
import chat.estuary.core.ChatMember
import chat.estuary.core.ChatRef
import chat.estuary.core.CoreException
import chat.estuary.core.CoreHolder
import chat.estuary.core.MemberAction
import chat.estuary.core.userMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.min

data class ChatInfoState(
    val details: ChatDetails? = null,
    val members: List<ChatMember>? = null,
    val busy: Boolean = false,
    val error: String? = null,
    /** The chat was left: close the screens. */
    val left: Boolean = false,
)

/** One chat's info and settings, for the chat info screens (each has its own copy). */
class ChatInfoViewModel(private val holder: CoreHolder, val chat: ChatRef) : ViewModel() {
    private val _state = MutableStateFlow(ChatInfoState())
    val state: StateFlow<ChatInfoState> = _state.asStateFlow()

    private val _messages = Channel<String>(Channel.BUFFERED)
    val messages: Flow<String> = _messages.receiveAsFlow()

    init {
        reload()
    }

    fun reload() {
        viewModelScope.launch {
            try {
                val core = holder.get()
                val details = core.chatDetails(chat)
                _state.update { it.copy(details = details, error = null) }
                val members = core.chatMembers(chat)
                _state.update { it.copy(members = members) }
            } catch (e: CoreException) {
                _state.update { it.copy(error = e.userMessage()) }
            }
        }
    }

    private fun act(done: String? = null, block: suspend () -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                block()
                done?.let { _messages.send(it) }
                reload()
            } catch (e: CoreException) {
                _messages.send(e.userMessage())
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    fun change(change: ChatChange, done: String? = null) = act(done) { holder.get().changeChat(chat, change) }

    fun member(userId: String, action: MemberAction, done: String? = null) =
        act(done) { holder.get().memberAction(chat, userId, action) }

    fun block(userId: String, blocked: Boolean) = act { holder.get().block(chat.accountId, userId, blocked) }

    /** The user's own tag in the group (WhatsApp member tags); empty removes it. */
    fun setOwnLabel(label: String, done: String) = act(done) { holder.get().setMemberLabel(chat, label) }

    fun report(reason: String, done: String) = act(done) { holder.get().report(chat, null, reason) }

    fun leave() = act {
        holder.get().leave(chat)
        _state.update { it.copy(left = true) }
    }

    /** Deletes the chat's messages here and on the phone (WhatsApp); [delete]: the chat goes too. */
    fun clearChat(delete: Boolean, done: String) = act(if (delete) null else done) {
        holder.get().clearChat(chat, delete)
        if (delete) _state.update { it.copy(left = true) }
    }

    suspend fun inviteLink(reset: Boolean): String? = try {
        holder.get().inviteLink(chat, reset)
    } catch (e: CoreException) {
        _messages.send(e.userMessage())
        null
    }

    /** A new picture for the chat: cropped square and re-encoded. */
    fun changeAvatar(tools: MediaTools, uri: String) = act {
        val path = tools.squarePicture(uri)
        holder.get().changeChat(chat, ChatChange.Avatar(path, "image/jpeg"))
    }
}
