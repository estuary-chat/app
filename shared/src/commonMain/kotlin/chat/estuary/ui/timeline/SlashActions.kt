package chat.estuary.ui.timeline

import chat.estuary.app.LocalApp
import chat.estuary.platform.deleteTree
import chat.estuary.platform.ioDispatcher
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import chat.estuary.ui.common.with
import chat.estuary.resources.*
import chat.estuary.ui.common.SheetDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import chat.estuary.core.ChatChange
import chat.estuary.core.ChatRef
import chat.estuary.core.ChatRole
import chat.estuary.core.ChatSummary
import chat.estuary.core.CoreException
import chat.estuary.core.CoreState
import chat.estuary.core.FormattedText
import chat.estuary.core.MemberAction
import chat.estuary.core.NetworkKind
import chat.estuary.core.NewRoom
import chat.estuary.core.TimelineEvent
import chat.estuary.core.userMessage
import chat.estuary.notifications.ChatTarget
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource

/**
 * Does the slash commands that send no message ([SlashAction]) in [chat]: through the core, or by
 * opening a profile ([onProfile]) or another chat. /clearcache and /logout ask first (the dialogs
 * are shown here). Returns the action to run; it gives `true` once done (the composer then
 * empties) and shows what went wrong under the chat otherwise.
 */
@Composable
fun rememberSlashActions(
    chat: ChatRef,
    viewModel: TimelineViewModel,
    /** The message being replied to (what /react reacts to). */
    replyTo: TimelineEvent?,
    onProfile: (String) -> Unit,
    /** The user left the chat (or signed out): close it. */
    onLeft: () -> Unit,
    /** `/attach`: the file picker. */
    onAttach: () -> Unit = {},
    /** `/search`: this chat's search. */
    onSearch: () -> Unit = {},
    /** `/call`, `/video`: a call (video or not); false where there are none. */
    onCall: (video: Boolean) -> Boolean = { false },
): suspend (SlashAction) -> Boolean {
    val app = LocalApp.current
    val whatsApp = chat.network == NetworkKind.WHATS_APP
    val currentReplyTo by rememberUpdatedState(replyTo)
    val currentOnLeft by rememberUpdatedState(onLeft)
    val currentOnAttach by rememberUpdatedState(onAttach)
    val currentOnSearch by rememberUpdatedState(onSearch)
    val currentOnCall by rememberUpdatedState(onCall)
    var confirming by remember { mutableStateOf<SlashAction?>(null) }
    val scope = rememberCoroutineScope()

    fun done() = viewModel.notice(Res.string.command_done.with())

    /** Opens [summary]'s chat. */
    fun open(summary: ChatSummary) = app.requestOpenChat(ChatTarget(summary.chat, summary.name, summary.isDirect))

    when (confirming) {
        SlashAction.ClearCache -> SheetDialog(
            onDismissRequest = { confirming = null },
            title = { Text(stringResource(Res.string.command_clearcache_title)) },
            text = { Text(stringResource(Res.string.command_clearcache_text)) },
            confirmButton = {
                TextButton(onClick = {
                    confirming = null
                    scope.launch {
                        // What the core downloaded (pictures, files, avatars); not files waiting to be sent.
                        withContext(ioDispatcher) {
                            listOf("core/media", "core/avatars").forEach { deleteTree(app.platform.cacheDir(it)) }
                        }
                        done()
                    }
                }) { Text(stringResource(Res.string.command_clearcache_confirm)) }
            },
            dismissButton = { TextButton(onClick = { confirming = null }) { Text(stringResource(Res.string.action_cancel)) } },
        )
        SlashAction.Logout -> {
            val address = (app.core.state.value as? CoreState.Running)?.accounts
                ?.firstOrNull { it.id == chat.accountId }?.userId ?: chat.accountId
            SheetDialog(
                onDismissRequest = { confirming = null },
                title = { Text(stringResource(Res.string.command_logout_title, address)) },
                text = {
                    Text(stringResource(if (whatsApp) Res.string.settings_unlink_message else Res.string.settings_sign_out_message))
                },
                confirmButton = {
                    TextButton(onClick = {
                        confirming = null
                        scope.launch {
                            try {
                                app.core.get().signOut(chat.accountId)
                                currentOnLeft()
                            } catch (e: CoreException) {
                                viewModel.notice(e.userMessage())
                            }
                        }
                    }) { Text(stringResource(if (whatsApp) Res.string.settings_unlink else Res.string.settings_sign_out)) }
                },
                dismissButton = { TextButton(onClick = { confirming = null }) { Text(stringResource(Res.string.action_cancel)) } },
            )
        }
        else -> Unit
    }

    return remember(chat, viewModel) {
        val runner: suspend (SlashAction) -> Boolean = run@{ action ->
            val core = app.core.get()
            // WhatsApp wants JIDs (a typed number becomes one); Matrix IDs stay as they are.
            fun id(person: Person) = if (whatsApp) person.jid else person.id
            try {
                when (action) {
                    is SlashAction.Invite -> core.invite(chat, listOf(id(action.person)))
                    is SlashAction.Join -> open(core.startChat(chat.accountId, action.target))
                    SlashAction.Leave -> {
                        core.leave(chat)
                        currentOnLeft()
                    }
                    is SlashAction.Topic -> {
                        val topic = action.topic
                        if (topic == null) {
                            val current = core.chatDetails(chat).topic?.takeIf { it.isNotBlank() }
                            viewModel.notice(
                                current?.let { Res.string.command_topic_is.with(it) }
                                    ?: Res.string.command_no_topic.with(),
                            )
                        } else {
                            core.changeChat(chat, ChatChange.Topic(topic))
                        }
                    }
                    is SlashAction.RoomName -> core.changeChat(chat, ChatChange.Name(action.name))
                    is SlashAction.Nick -> {
                        core.setOwnProfile(chat.accountId, action.name, null, null)
                        done()
                    }
                    is SlashAction.RoomNick -> {
                        core.changeChat(chat, ChatChange.OwnName(action.name))
                        done()
                    }
                    is SlashAction.Kick -> core.memberAction(chat, id(action.person), MemberAction.Kick(action.reason))
                    is SlashAction.Ban -> core.memberAction(chat, id(action.person), MemberAction.Ban(action.reason))
                    is SlashAction.Unban -> core.memberAction(chat, id(action.person), MemberAction.Unban)
                    is SlashAction.Op -> core.memberAction(
                        chat,
                        id(action.person),
                        if (whatsApp) MemberAction.SetRole(ChatRole.ADMIN) else MemberAction.SetLevel(action.level),
                    )
                    is SlashAction.Deop -> core.memberAction(chat, id(action.person), MemberAction.SetRole(ChatRole.MEMBER))
                    is SlashAction.Ignore -> {
                        core.block(chat.accountId, id(action.person), action.ignore)
                        done()
                    }
                    is SlashAction.Whois -> onProfile(id(action.person))
                    is SlashAction.Direct -> {
                        val person = action.person
                        val direct = when {
                            whatsApp && person.isNumber -> core.startChat(chat.accountId, person.id)
                            whatsApp -> core.openDirectChat(chat.accountId, person.id)
                            !action.encrypted -> core.createRoom(
                                chat.accountId,
                                NewRoom(name = "", invite = listOf(person.id), encrypted = false, isDirect = true),
                            )
                            else -> core.startChat(chat.accountId, person.id)
                        }
                        action.text?.let { text ->
                            val timeline = core.openTimeline(direct.chat)
                            try {
                                timeline.sendFormatted(FormattedText(text, null, !whatsApp, false), null, emptyList())
                            } finally {
                                timeline.close()
                            }
                        }
                        open(direct)
                    }
                    is SlashAction.Create -> open(
                        core.createRoom(chat.accountId, NewRoom(name = action.name, encrypted = action.encrypted)),
                    )
                    is SlashAction.React -> {
                        // The message highlighted with ↑, else the one replied to.
                        val target = viewModel.targetEvent() ?: currentReplyTo
                        if (target == null) {
                            viewModel.notice(Res.string.command_react_no_target.with())
                            return@run false
                        }
                        var key = action.key
                        // A custom emoji of the image packs: reacted with its picture (mxc:// URL).
                        if (!whatsApp && key.length > 2 && key.startsWith(":") && key.endsWith(":")) {
                            val image = loadPacks { viewModel.imagePacks() }
                                .flatMap { it.images }
                                .firstOrNull { shortcodeText(it) == key }
                            if (image == null) {
                                viewModel.notice(Res.string.command_react_unknown_emoji.with(key))
                                return@run false
                            }
                            key = image.url
                        }
                        viewModel.toggleReaction(target, key)
                        viewModel.cancelReply()
                    }
                    is SlashAction.MarkDirect -> {
                        core.changeChat(chat, ChatChange.MarkDirect(action.person?.id))
                        done()
                    }
                    is SlashAction.Cute -> viewModel.sendCute(action.event)
                    SlashAction.DiscardSession -> {
                        core.changeChat(chat, ChatChange.DiscardRoomKey)
                        done()
                    }
                    is SlashAction.Upgrade -> core.changeChat(chat, ChatChange.Upgrade(action.version))
                    SlashAction.ClearCache, SlashAction.Logout -> confirming = action
                    // Shown by the composer.
                    SlashAction.Help -> Unit
                    SlashAction.Attach -> currentOnAttach()
                    SlashAction.SearchChat -> currentOnSearch()
                    is SlashAction.Mute -> {
                        core.setMuted(chat, action.muted)
                        done()
                    }
                    // Closed too: open, it would count as read again at once.
                    SlashAction.MarkUnread -> {
                        core.setMarkedUnread(chat, true)
                        currentOnLeft()
                    }
                    is SlashAction.Call -> if (!currentOnCall(action.video)) {
                        viewModel.notice(Res.string.command_no_calls.with())
                        return@run false
                    }
                }
                true
            } catch (e: CoreException) {
                viewModel.notice(e.userMessage())
                false
            }
        }
        runner
    }
}
