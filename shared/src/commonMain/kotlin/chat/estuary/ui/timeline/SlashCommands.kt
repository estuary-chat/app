package chat.estuary.ui.timeline

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.lazy.rememberLazyListState
import chat.estuary.ui.common.plus
import chat.estuary.ui.common.UiText
import chat.estuary.ui.common.asUiText
import chat.estuary.ui.common.text
import chat.estuary.ui.common.with
import org.jetbrains.compose.resources.StringResource
import chat.estuary.resources.*
import chat.estuary.ui.common.SheetDialog
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import chat.estuary.core.CuteEvent
import chat.estuary.core.Mention
import org.jetbrains.compose.resources.stringResource

// Slash commands typed in the composer, like Element's and FluffyChat's: "/me waves", "/shrug",
// "/invite @a:b.c". Text commands change the message sent; the others do something instead of
// sending (SlashActions.kt). WhatsApp has those it can do (groups, people, reactions); anything
// else starting with "/" is sent as typed.

/** Which networks have a command. */
enum class CommandNetworks { Both, Matrix, WhatsApp }

/**
 * A command: its name, what it takes and what it does (shown in the suggestions and /help).
 * [message]: it acts on the chosen message (highlighted with ↑ from the composer, or replied to),
 * doing what that row of the message's menu does; [wants]: for one that turns something on or
 * off (`/pin`, `/unpin`), which.
 */
enum class CommandSpec(
    val command: String,
    val arguments: StringResource?,
    val description: StringResource,
    val networks: CommandNetworks = CommandNetworks.Both,
    val message: MessageCommand? = null,
    val wants: Boolean? = null,
) {
    Me("me", Res.string.command_args_message, Res.string.command_me, CommandNetworks.Matrix),
    Shrug("shrug", Res.string.command_args_message_optional, Res.string.command_shrug),
    TableFlip("tableflip", Res.string.command_args_message_optional, Res.string.command_tableflip),
    Unflip("unflip", Res.string.command_args_message_optional, Res.string.command_unflip),
    Lenny("lenny", Res.string.command_args_message_optional, Res.string.command_lenny),
    Plain("plain", Res.string.command_args_message, Res.string.command_plain, CommandNetworks.Matrix),
    Html("html", Res.string.command_args_html, Res.string.command_html, CommandNetworks.Matrix),
    Spoiler("spoiler", Res.string.command_args_message, Res.string.command_spoiler, CommandNetworks.Matrix),
    Send("send", Res.string.command_args_message, Res.string.command_send),
    React("react", Res.string.command_args_emoji_optional, Res.string.command_react, message = MessageCommand.React),
    Hug("hug", null, Res.string.command_hug, CommandNetworks.Matrix),
    Googly("googly", null, Res.string.command_googly, CommandNetworks.Matrix),
    Cuddle("cuddle", null, Res.string.command_cuddle, CommandNetworks.Matrix),
    Msg("msg", Res.string.command_args_person_message, Res.string.command_msg),
    Dm("dm", Res.string.command_args_dm, Res.string.command_dm),
    Create("create", Res.string.command_args_create, Res.string.command_create),
    Join("join", Res.string.command_args_room, Res.string.command_join),
    Invite("invite", Res.string.command_args_person, Res.string.command_invite),
    Kick("kick", Res.string.command_args_person_reason, Res.string.command_kick),
    Remove("remove", Res.string.command_args_person_reason, Res.string.command_kick),
    Ban("ban", Res.string.command_args_person_reason, Res.string.command_ban, CommandNetworks.Matrix),
    Unban("unban", Res.string.command_args_person, Res.string.command_unban, CommandNetworks.Matrix),
    Op("op", Res.string.command_args_person_level, Res.string.command_op),
    Promote("promote", Res.string.command_args_person, Res.string.command_promote, CommandNetworks.WhatsApp),
    Deop("deop", Res.string.command_args_person, Res.string.command_deop),
    Demote("demote", Res.string.command_args_person, Res.string.command_demote, CommandNetworks.WhatsApp),
    Topic("topic", Res.string.command_args_topic, Res.string.command_topic),
    RoomName("roomname", Res.string.command_args_name, Res.string.command_roomname),
    Nick("nick", Res.string.command_args_name, Res.string.command_nick),
    MyRoomNick("myroomnick", Res.string.command_args_name, Res.string.command_myroomnick, CommandNetworks.Matrix),
    Part("part", null, Res.string.command_part),
    Leave("leave", null, Res.string.command_part),
    Ignore("ignore", Res.string.command_args_person, Res.string.command_ignore),
    Unignore("unignore", Res.string.command_args_person, Res.string.command_unignore),
    Whois("whois", Res.string.command_args_person, Res.string.command_whois),
    MarkAsDm("markasdm", Res.string.command_args_person, Res.string.command_markasdm, CommandNetworks.Matrix),
    MarkAsGroup("markasgroup", null, Res.string.command_markasgroup, CommandNetworks.Matrix),
    DiscardSession("discardsession", null, Res.string.command_discardsession, CommandNetworks.Matrix),
    RoomUpgrade("roomupgrade", Res.string.command_args_version, Res.string.command_roomupgrade, CommandNetworks.Matrix),
    // The chosen message's.
    Edit("edit", Res.string.command_args_message_optional, Res.string.command_edit, message = MessageCommand.Edit),
    Delete("delete", null, Res.string.command_delete, message = MessageCommand.Delete),
    Forward("forward", null, Res.string.command_forward, message = MessageCommand.Forward),
    Copy("copy", null, Res.string.command_copy, message = MessageCommand.Copy),
    Pin("pin", null, Res.string.command_pin, message = MessageCommand.Pin, wants = true),
    Unpin("unpin", null, Res.string.command_unpin, message = MessageCommand.Pin, wants = false),
    Star("star", null, Res.string.command_star, message = MessageCommand.Star, wants = true),
    Unstar("unstar", null, Res.string.command_unstar, message = MessageCommand.Star, wants = false),
    Link("link", null, Res.string.command_link, CommandNetworks.Matrix, message = MessageCommand.Link),
    Thread("thread", null, Res.string.command_thread, CommandNetworks.Matrix, message = MessageCommand.Thread),
    Info("info", null, Res.string.command_info, message = MessageCommand.Info),
    Select("select", null, Res.string.command_select, message = MessageCommand.Select),
    Translate("translate", null, Res.string.command_translate, message = MessageCommand.Translate),
    Save("save", null, Res.string.command_save, message = MessageCommand.Save),
    Retry("retry", null, Res.string.command_retry, message = MessageCommand.Retry),
    History("history", null, Res.string.command_history, message = MessageCommand.History),
    Source("source", null, Res.string.command_source, CommandNetworks.Matrix, message = MessageCommand.Source),
    // The chat's.
    Attach("attach", null, Res.string.command_attach),
    Search("search", null, Res.string.command_search),
    Mute("mute", null, Res.string.command_mute),
    Unmute("unmute", null, Res.string.command_unmute),
    Unread("unread", null, Res.string.command_unread),
    Call("call", null, Res.string.command_call),
    Video("video", null, Res.string.command_video),
    ClearCache("clearcache", null, Res.string.command_clearcache),
    Logout("logout", null, Res.string.command_logout),
    Help("help", null, Res.string.command_help),
    ;

    companion object {
        /** The commands of a chat's network, in the order they're listed. */
        fun available(whatsApp: Boolean): List<CommandSpec> = entries.filter {
            it.networks == CommandNetworks.Both ||
                it.networks == (if (whatsApp) CommandNetworks.WhatsApp else CommandNetworks.Matrix)
        }
    }
}

/** Text put before the message by /shrug and the like. */
private val PREFIXES = mapOf(
    CommandSpec.Shrug to "¯\\_(ツ)_/¯",
    CommandSpec.TableFlip to "(╯°□°）╯︵ ┻━┻",
    CommandSpec.Unflip to "┬──┬ ノ( ゜-゜ノ)",
    CommandSpec.Lenny to "( ͡° ͜ʖ ͡°)",
)

/** What a message that starts with "/" means. */
sealed interface Slash {
    /** Not a command (or one this network doesn't have): sent as typed. */
    data object None : Slash

    /** A command used wrongly: say how it's used. */
    data class Usage(val spec: CommandSpec) : Slash

    /**
     * A command that sends the rest of the message (after the first [length] characters, the
     * command and the space after it), changed as [spec] says: [prefix] put before it, sent as an
     * action (`/me`), as plain text, as HTML or as a spoiler, or just as it is (`/send`).
     */
    data class Send(val spec: CommandSpec, val length: Int, val prefix: String?) : Slash

    /** A command done instead of sending anything. */
    data class Run(val action: SlashAction) : Slash

    /**
     * A command for the chosen message ([CommandSpec.message]): [args] is what follows it (the
     * new text of `/edit`), [wants] whether it should turn on or off, [length] the command's.
     */
    data class Message(val command: MessageCommand, val args: String, val wants: Boolean?, val length: Int) : Slash
}

/**
 * Someone a command is about: a Matrix ID, a WhatsApp JID (picked from the "@" suggestions), or
 * a phone number typed out ("+<digits>").
 */
@JvmInline
value class Person(val id: String) {
    /** A phone number typed out, not someone picked. */
    val isNumber: Boolean get() = id.startsWith("+")

    /** The WhatsApp JID (a typed number's phone-number JID). */
    val jid: String get() = if (isNumber) id.drop(1) + "@s.whatsapp.net" else id
}

/** What the commands that send no message do. */
sealed interface SlashAction {
    data class Invite(val person: Person) : SlashAction
    data class Join(val target: String) : SlashAction
    data object Leave : SlashAction
    /** `null`: show the current topic. */
    data class Topic(val topic: String?) : SlashAction
    data class RoomName(val name: String) : SlashAction
    data class Nick(val name: String) : SlashAction
    data class RoomNick(val name: String) : SlashAction
    data class Kick(val person: Person, val reason: String?) : SlashAction
    data class Ban(val person: Person, val reason: String?) : SlashAction
    data class Unban(val person: Person) : SlashAction
    /** Matrix: power [level]; WhatsApp: admin. */
    data class Op(val person: Person, val level: Long) : SlashAction
    data class Deop(val person: Person) : SlashAction
    data class Ignore(val person: Person, val ignore: Boolean) : SlashAction
    data class Whois(val person: Person) : SlashAction
    /** The direct chat with [person], opened, with [text] sent there if given. */
    data class Direct(val person: Person, val text: String?, val encrypted: Boolean) : SlashAction
    data class Create(val name: String, val encrypted: Boolean) : SlashAction
    /** Reacts with [key] (an emoji, or a Matrix ":shortcode:") to the message being replied to. */
    data class React(val key: String) : SlashAction
    /** Matrix: a direct chat with [person], or (`null`) a group again. */
    data class MarkDirect(val person: Person?) : SlashAction
    data class Cute(val event: CuteEvent) : SlashAction
    data object DiscardSession : SlashAction
    data class Upgrade(val version: String) : SlashAction
    data object ClearCache : SlashAction
    data object Logout : SlashAction
    data object Help : SlashAction
    /** The chat's: attach files, search it, mute or unmute it, mark it unread, call. */
    data object Attach : SlashAction
    data object SearchChat : SlashAction
    data class Mute(val muted: Boolean) : SlashAction
    data object MarkUnread : SlashAction
    data class Call(val video: Boolean) : SlashAction
}

private val USER_ID = Regex("""@[^\s:]+:\S+""")
private val PHONE = Regex("""^\+?\d[\d ()\-]{4,}\d""")
private const val NO_ENCRYPTION = "--no-encryption"

/** FluffyChat's power level for "/op" without one: a moderator. */
private const val DEFAULT_OP_LEVEL = 50L

/**
 * What [text] (the composer's, as typed) means as a command. People may be picked from the "@"
 * suggestions ([mentions], the people picked), or given as Matrix IDs or phone numbers.
 */
fun parseSlash(text: String, whatsApp: Boolean, mentions: List<Mention>): Slash {
    if (!text.startsWith("/")) return Slash.None
    val name = text.substring(1).takeWhile { !it.isWhitespace() }
    val spec = CommandSpec.available(whatsApp).firstOrNull { it.command == name.lowercase() } ?: return Slash.None
    val rest = text.substring(1 + name.length)
    val args = rest.trim()
    // The command, and the one space (or line break) after it.
    val length = 1 + name.length + if (rest.firstOrNull()?.isWhitespace() == true) 1 else 0
    fun person(from: String = args) = takePerson(from, whatsApp, mentions)
    fun run(action: SlashAction) = Slash.Run(action)
    val usage = Slash.Usage(spec)
    // The chosen message's commands, but /react with an emoji (reacting with it).
    spec.message?.takeIf { spec != CommandSpec.React || args.isEmpty() }?.let { return Slash.Message(it, args, spec.wants, length) }
    return when (spec) {
        CommandSpec.Shrug, CommandSpec.TableFlip, CommandSpec.Unflip, CommandSpec.Lenny ->
            Slash.Send(spec, length, PREFIXES.getValue(spec))
        CommandSpec.Me, CommandSpec.Plain, CommandSpec.Html, CommandSpec.Spoiler, CommandSpec.Send ->
            if (args.isEmpty()) usage else Slash.Send(spec, length, null)
        CommandSpec.Help -> run(SlashAction.Help)
        CommandSpec.Hug -> run(SlashAction.Cute(CuteEvent.HUG))
        CommandSpec.Googly -> run(SlashAction.Cute(CuteEvent.GOOGLY_EYES))
        CommandSpec.Cuddle -> run(SlashAction.Cute(CuteEvent.CUDDLE))
        CommandSpec.MarkAsGroup -> run(SlashAction.MarkDirect(null))
        CommandSpec.DiscardSession -> run(SlashAction.DiscardSession)
        CommandSpec.ClearCache -> run(SlashAction.ClearCache)
        CommandSpec.Logout -> run(SlashAction.Logout)
        CommandSpec.Part, CommandSpec.Leave -> if (args.isEmpty()) run(SlashAction.Leave) else usage
        CommandSpec.React -> run(SlashAction.React(args.takeWhile { !it.isWhitespace() }))
        // Taken above (Slash.Message).
        CommandSpec.Edit, CommandSpec.Delete, CommandSpec.Forward, CommandSpec.Copy, CommandSpec.Pin, CommandSpec.Unpin,
        CommandSpec.Star, CommandSpec.Unstar, CommandSpec.Link, CommandSpec.Thread, CommandSpec.Info, CommandSpec.Select,
        CommandSpec.Translate, CommandSpec.Save, CommandSpec.Retry, CommandSpec.History, CommandSpec.Source -> usage
        CommandSpec.Attach -> if (args.isEmpty()) run(SlashAction.Attach) else usage
        CommandSpec.Search -> if (args.isEmpty()) run(SlashAction.SearchChat) else usage
        CommandSpec.Mute, CommandSpec.Unmute -> if (args.isEmpty()) run(SlashAction.Mute(spec == CommandSpec.Mute)) else usage
        CommandSpec.Unread -> if (args.isEmpty()) run(SlashAction.MarkUnread) else usage
        CommandSpec.Call, CommandSpec.Video -> if (args.isEmpty()) run(SlashAction.Call(spec == CommandSpec.Video)) else usage
        CommandSpec.Join -> if (args.isEmpty() || args.contains(' ')) usage else run(SlashAction.Join(args))
        CommandSpec.RoomUpgrade -> if (args.isEmpty() || args.contains(' ')) usage else run(SlashAction.Upgrade(args))
        CommandSpec.Topic -> run(SlashAction.Topic(args.ifEmpty { null }))
        CommandSpec.RoomName -> if (args.isEmpty()) usage else run(SlashAction.RoomName(args))
        CommandSpec.Nick -> if (args.isEmpty()) usage else run(SlashAction.Nick(args))
        CommandSpec.MyRoomNick -> if (args.isEmpty()) usage else run(SlashAction.RoomNick(args))
        CommandSpec.Create -> {
            val words = args.split(Regex("\\s+")).filter { it.isNotEmpty() }
            val title = words.filter { it != NO_ENCRYPTION }.joinToString(" ")
            if (title.isEmpty()) usage else run(SlashAction.Create(title, encrypted = NO_ENCRYPTION !in words))
        }
        CommandSpec.Invite, CommandSpec.Unban, CommandSpec.Deop, CommandSpec.Demote, CommandSpec.Ignore,
        CommandSpec.Unignore, CommandSpec.Whois, CommandSpec.MarkAsDm, CommandSpec.Promote -> {
            val (who, more) = person() ?: return usage
            if (more.isNotEmpty()) return usage
            run(
                when (spec) {
                    CommandSpec.Invite -> SlashAction.Invite(who)
                    CommandSpec.Unban -> SlashAction.Unban(who)
                    CommandSpec.Deop, CommandSpec.Demote -> SlashAction.Deop(who)
                    CommandSpec.Ignore -> SlashAction.Ignore(who, ignore = true)
                    CommandSpec.Unignore -> SlashAction.Ignore(who, ignore = false)
                    CommandSpec.MarkAsDm -> SlashAction.MarkDirect(who)
                    CommandSpec.Promote -> SlashAction.Op(who, DEFAULT_OP_LEVEL)
                    else -> SlashAction.Whois(who)
                },
            )
        }
        CommandSpec.Kick, CommandSpec.Remove, CommandSpec.Ban -> {
            val (who, reason) = person() ?: return usage
            val why = reason.ifEmpty { null }
            run(if (spec == CommandSpec.Ban) SlashAction.Ban(who, why) else SlashAction.Kick(who, why))
        }
        CommandSpec.Op -> {
            val (who, level) = person() ?: return usage
            // WhatsApp has admins, not levels.
            val value = if (level.isEmpty() || whatsApp) DEFAULT_OP_LEVEL else level.toLongOrNull() ?: return usage
            run(SlashAction.Op(who, value))
        }
        CommandSpec.Msg, CommandSpec.Dm -> {
            val words = args.split(' ')
            val encrypted = whatsApp || NO_ENCRYPTION !in words
            val cleaned = if (encrypted) args else words.filter { it != NO_ENCRYPTION }.joinToString(" ").trim()
            val (who, message) = person(cleaned) ?: return usage
            if (spec == CommandSpec.Msg && message.isEmpty()) return usage
            run(SlashAction.Direct(who, message.ifEmpty { null }, encrypted))
        }
    }
}

/**
 * The person [args] starts with, and the rest: someone picked from the suggestions (their
 * "@Name", longest first), else a Matrix ID or (WhatsApp) a phone number.
 */
private fun takePerson(args: String, whatsApp: Boolean, mentions: List<Mention>): Pair<Person, String>? {
    mentions.filter { if (whatsApp) it.userId.contains('@') && !it.userId.startsWith("@") else USER_ID.matches(it.userId) }
        .sortedByDescending { it.text.length }
        .firstOrNull { args.startsWith(it.text) }
        ?.let { return Person(it.userId) to args.substring(it.text.length).trim() }
    if (whatsApp) {
        val number = PHONE.find(args)?.value ?: return null
        return Person("+" + number.filter(Char::isDigit)) to args.substring(number.length).trim()
    }
    val first = args.takeWhile { !it.isWhitespace() }
    if (!USER_ID.matches(first)) return null
    return Person(first) to args.substring(first.length).trim()
}

/** How [spec] is typed, e.g. "/kick <person> [reason]". */
fun commandUsageText(spec: CommandSpec): UiText =
    ("/" + spec.command).asUiText() + (spec.arguments?.let { " ".asUiText() + it.with() } ?: "".asUiText())

@Composable
private fun commandUsage(spec: CommandSpec): String = commandUsageText(spec).text()

/**
 * The commands matching the "/word" being typed (the whole text so far), above the composer.
 * [onMessage]: a message is chosen, so its commands come first (else they're left out).
 */
@Composable
fun CommandSuggestions(query: String, whatsApp: Boolean, highlighted: Int? = null, onMessage: Boolean = false, onPick: (CommandSpec) -> Unit) {
    val matching = matchingCommands(query, whatsApp, onMessage)
    if (matching.isEmpty()) return
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
    ) {
        val list = rememberLazyListState()
        LaunchedEffect(highlighted) { highlighted?.let { list.animateScrollToItem(it) } }
        LazyColumn(Modifier.heightIn(max = 220.dp), state = list) {
            items(matching.size, key = { matching[it].command }) { i ->
                val spec = matching[i]
                CommandRow(spec, Modifier.highlighted(i == highlighted).clickable { onPick(spec) })
            }
        }
    }
}

/**
 * The commands "/[query]" may be, in the order they're suggested: with a message chosen
 * ([onMessage]) its commands first; without, none of them (but /info, which is then the chat's).
 */
fun matchingCommands(query: String, whatsApp: Boolean, onMessage: Boolean = false): List<CommandSpec> {
    val matching = CommandSpec.available(whatsApp).filter { it.command.startsWith(query.lowercase()) }
    return if (onMessage) {
        matching.sortedBy { it.message == null }
    } else {
        matching.filter { it.message == null || it == CommandSpec.Info }
    }
}

@Composable
private fun CommandRow(spec: CommandSpec, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
        Text(commandUsage(spec), style = MaterialTheme.typography.bodyLarge, fontFamily = FontFamily.Monospace, maxLines = 1)
        Text(
            stringResource(spec.description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** /help: every command of the chat's network. */
@Composable
fun CommandHelpDialog(whatsApp: Boolean, onDismiss: () -> Unit) {
    SheetDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.command_help_title)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(CommandSpec.available(whatsApp), key = { it.command }) { CommandRow(it) }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.action_close)) } },
    )
}
