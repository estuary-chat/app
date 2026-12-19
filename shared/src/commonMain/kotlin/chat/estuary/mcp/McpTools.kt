package chat.estuary.mcp

import chat.estuary.app.AppServices
import chat.estuary.core.Account
import chat.estuary.core.ChatKind
import chat.estuary.core.ChatRef
import chat.estuary.core.ChatSummary
import chat.estuary.core.ConnectionState
import chat.estuary.core.CoreException
import chat.estuary.core.EstuaryCore
import chat.estuary.core.InboxQuery
import chat.estuary.core.NetworkKind
import chat.estuary.core.TimelineEvent
import chat.estuary.core.TimelineItem
import chat.estuary.core.TimelineItemContent
import chat.estuary.core.accountsFlow
import chat.estuary.core.inboxFlow
import chat.estuary.core.itemsFlow
import chat.estuary.ui.common.eventContentUiText
import chat.estuary.ui.common.load
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * What assistants can do over MCP, each tool behind one [McpPermission]: the same core calls the
 * app's screens make. Chats come as `account_id` + `chat_id`. Locked chats and accounts the user
 * left out are as if they weren't there. [confirm] asks the user before anything is sent in their
 * name ([McpSettings.confirmSends]); [record] notes each call for the activity list. While the app
 * is locked ([isLocked]: its passcode lock), nothing is done.
 */
class McpTools(
    private val app: AppServices,
    private val settings: McpSettingsStore,
    private val isLocked: () -> Boolean,
    private val confirm: suspend (client: String?, action: McpAction, chat: String, text: String?) -> Boolean,
    private val record: (McpActivity) -> Unit,
) : McpToolSet {
    /** A tool: its definition for `tools/list`, and what it does. */
    private class Tool(
        val name: String,
        val title: String,
        val description: String,
        val permission: McpPermission,
        val readOnly: Boolean,
        val destructive: Boolean = false,
        val properties: JsonObject = JsonObject(emptyMap()),
        val required: List<String> = emptyList(),
        val run: suspend Call.() -> JsonElement,
    )

    /** One call: its arguments, and who made it. */
    private inner class Call(val args: JsonObject, val client: String?) {
        /** The chat's name, once known: for the activity list. */
        var chatName: String? = null

        fun string(name: String): String? = (args[name] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

        fun requireString(name: String): String = string(name) ?: throw ToolError("`$name` is required")

        fun int(name: String, default: Int, range: IntRange): Int =
            ((args[name] as? JsonPrimitive)?.intOrNull ?: default).coerceIn(range)

        fun bool(name: String): Boolean? = (args[name] as? JsonPrimitive)?.booleanOrNull
    }

    /** A call that can't be done as asked: the assistant is told why (`isError`). */
    class ToolError(message: String) : Exception(message)

    private val tools: List<Tool> = listOf(
        Tool(
            name = "list_accounts",
            title = "List accounts",
            description = "The user's Matrix and WhatsApp accounts in Estuary: their ids (for the other tools), " +
                "networks, names and whether they're connected.",
            permission = McpPermission.ReadChats,
            readOnly = true,
        ) {
            val accounts = accounts()
            buildJsonObject {
                putJsonArray("accounts") {
                    for (account in accounts) {
                        add(buildJsonObject {
                            put("account_id", account.id)
                            put("network", networkName(account.network))
                            put("address", account.userId)
                            account.displayName?.let { put("name", it) }
                            put("connection", connectionName(account.connection))
                        })
                    }
                }
            }
        },
        Tool(
            name = "list_chats",
            title = "List chats",
            description = "Chats, most recently active first: name, whether it's a group, unread count and the " +
                "latest message. Filter by account, unread, groups or people, or by a name.",
            permission = McpPermission.ReadChats,
            readOnly = true,
            properties = props(
                "account_id" to stringProp("Only this account's chats (from list_accounts)."),
                "unread_only" to boolProp("Only chats with unread messages."),
                "kind" to enumProp("Only groups, or only chats with one person.", "groups", "people"),
                "name" to stringProp("Only chats whose name contains this (any case)."),
                "limit" to intProp("How many chats, at most (default 30, up to 200)."),
            ),
        ) {
            val accountId = string("account_id")?.also { requireAccount(it) }
            val name = string("name")?.lowercase()
            val limit = int("limit", 30, 1..200)
            val query = InboxQuery(
                accountId = accountId,
                unreadOnly = bool("unread_only") == true,
                kind = when (string("kind")) {
                    "groups" -> ChatKind.GROUPS
                    "people" -> ChatKind.PEOPLE
                    else -> null
                },
            )
            // A name filter is applied here: read more to find enough.
            val page = core().inboxFlow(query, if (name != null) 1000 else limit * 2).first()
            val shown = page.chats.asSequence()
                .filter { visible(it.chat) }
                .filter { name == null || it.name.lowercase().contains(name) }
                .take(limit)
                .toList()
                .map { chatJson(it) }
            buildJsonObject {
                putJsonArray("chats") { shown.forEach { add(it) } }
            }
        },
        Tool(
            name = "get_chat",
            title = "Get chat details",
            description = "A chat's details: name, topic, whether it's a group or encrypted, its number of members.",
            permission = McpPermission.ReadChats,
            readOnly = true,
            properties = chatProps(),
            required = CHAT_REQUIRED,
        ) {
            val chat = chat()
            val details = core().chatDetails(chat)
            chatName = details.name
            buildJsonObject {
                putChat(chat)
                put("name", details.name)
                details.topic?.let { put("topic", it) }
                put("is_group", !details.isDirect)
                put("is_encrypted", details.isEncrypted)
                put("member_count", details.memberCount.toLong())
                details.disappearingSeconds?.takeIf { it > 0u }?.let { put("disappearing_after_seconds", it.toLong()) }
            }
        },
        Tool(
            name = "list_members",
            title = "List chat members",
            description = "People in a chat: their ids and names. Optionally only those whose name matches.",
            permission = McpPermission.ReadChats,
            readOnly = true,
            properties = chatProps(
                "name" to stringProp("Only members whose name contains this."),
                "limit" to intProp("How many, at most (default 50, up to 500)."),
            ),
            required = CHAT_REQUIRED,
        ) {
            val chat = chat()
            withTimeline(chat) { timeline ->
                val members = timeline.members(string("name").orEmpty(), int("limit", 50, 1..500).toUInt())
                buildJsonObject {
                    putJsonArray("members") {
                        members.forEach { add(buildJsonObject { put("user_id", it.userId); put("name", it.name) }) }
                    }
                }
            }
        },
        Tool(
            name = "read_messages",
            title = "Read messages",
            description = "A chat's latest messages, oldest first: who sent each, when, its text (pictures and other " +
                "files described), what it replies to and its reactions. Pass before_message_id to read further back.",
            permission = McpPermission.ReadMessages,
            readOnly = true,
            properties = chatProps(
                "limit" to intProp("How many messages (default 30, up to 200)."),
                "before_message_id" to stringProp("Only messages older than this one (a message_id from an earlier call)."),
            ),
            required = CHAT_REQUIRED,
        ) {
            val chat = chat()
            val limit = int("limit", 30, 1..200)
            val before = string("before_message_id")
            withTimeline(chat) { timeline ->
                coroutineScope {
                    // One mirror of the timeline for the whole call; older pages arrive as diffs.
                    val latest = MutableStateFlow<List<TimelineItem>?>(null)
                    val mirror = launch { timeline.itemsFlow().collect { latest.value = it } }
                    try {
                        var items = withTimeout(LOAD_TIMEOUT_MS) { latest.filterNotNull().first() }
                        fun events() = items.mapNotNull { (it.content as? TimelineItemContent.Event)?.event }
                        fun end(): Int = events().let { e -> if (before == null) e.size else e.indexOfFirst { it.eventId == before } }
                        var atStart = false
                        var pages = 0
                        // Older pages until there are enough, or the chat's start.
                        while (!atStart && pages < MAX_PAGES && end() < limit) {
                            pages++
                            val had = items.size
                            atStart = withTimeout(LOAD_TIMEOUT_MS) { timeline.paginateBackwards() }
                            items = withTimeoutOrNull(PAGE_SETTLE_MS) { latest.filterNotNull().first { it.size != had } }
                                ?: latest.value.orEmpty()
                        }
                        val events = events()
                        val end = end().takeIf { it >= 0 } ?: throw ToolError("No message $before in this chat's recent messages")
                        val shown = events.subList((end - limit).coerceAtLeast(0), end)
                        val messages = shown.map { messageJson(it) }
                        buildJsonObject {
                            putChat(chat)
                            putJsonArray("messages") { messages.forEach { add(it) } }
                            put("more_before", end > shown.size || !atStart)
                        }
                    } finally {
                        mirror.cancel()
                    }
                }
            }
        },
        Tool(
            name = "search_messages",
            title = "Search messages",
            description = "Finds messages containing words, in every chat or in one: each with its chat, sender, time " +
                "and the text around the words.",
            permission = McpPermission.ReadMessages,
            readOnly = true,
            properties = props(
                "query" to stringProp("The words to find."),
                "account_id" to stringProp("With chat_id: search only that chat."),
                "chat_id" to stringProp("With account_id: search only that chat."),
                "limit" to intProp("How many results (default 20, up to 100)."),
            ),
            required = listOf("query"),
        ) {
            val query = requireString("query")
            val limit = int("limit", 20, 1..100).toUInt()
            val inChat = if (string("chat_id") != null) chat() else null
            val page = if (inChat != null) core().searchChat(inChat, query, null, limit) else core().searchMessages(query, null, limit)
            buildJsonObject {
                putJsonArray("results") {
                    for (hit in page.hits) {
                        if (!visible(hit.chat.chat)) continue
                        add(buildJsonObject {
                            putChat(hit.chat.chat)
                            put("chat_name", hit.chat.name)
                            put("message_id", hit.eventId)
                            put("from", if (hit.isOwn) "me" else hit.senderName ?: hit.senderId)
                            put("time", time(hit.timestampMs.toLong()))
                            put("text", hit.snippet.joinToString("") { it.text })
                        })
                    }
                }
            }
        },
        Tool(
            name = "search_people",
            title = "Find people",
            description = "Finds people in the accounts' contacts by name or number, with the account and address " +
                "to reach them at.",
            permission = McpPermission.ReadPeople,
            readOnly = true,
            properties = props("query" to stringProp("A name, or part of a number or address.")),
            required = listOf("query"),
        ) {
            val query = requireString("query")
            val people = core().searchPeople(query).filter { settings.current.shows(it.accountId) }
            buildJsonObject {
                putJsonArray("people") {
                    for (person in people.take(50)) {
                        add(buildJsonObject {
                            put("account_id", person.accountId)
                            put("network", networkName(person.network))
                            put("address", person.address)
                            person.displayName?.let { put("name", it) }
                        })
                    }
                }
            }
        },
        Tool(
            name = "send_message",
            title = "Send a message",
            description = "Sends a text message in a chat, in the user's name, optionally as a reply to one of its " +
                "messages. The user may be asked to approve it first.",
            permission = McpPermission.SendMessages,
            readOnly = false,
            properties = chatProps(
                "text" to stringProp("The message."),
                "reply_to_message_id" to stringProp("The message it answers (a message_id from read_messages)."),
            ),
            required = CHAT_REQUIRED + "text",
        ) {
            val chat = chat()
            val text = requireString("text").take(MAX_SEND_CHARS)
            val name = nameOf(chat)
            if (settings.current.confirmSends && !confirm(client, McpAction.Send, name, text)) throw Denied()
            withTimeline(chat) { timeline ->
                val reply = string("reply_to_message_id")
                if (reply != null) timeline.sendReply(text, reply, emptyList()) else timeline.sendText(text, emptyList())
            }
            buildJsonObject { put("sent", true) }
        },
        Tool(
            name = "react",
            title = "React to a message",
            description = "Adds an emoji reaction to a message, or takes it away if the user already reacted with it.",
            permission = McpPermission.React,
            readOnly = false,
            properties = chatProps(
                "message_id" to stringProp("The message (from read_messages)."),
                "emoji" to stringProp("The reaction, e.g. 👍."),
            ),
            required = CHAT_REQUIRED + listOf("message_id", "emoji"),
        ) {
            val chat = chat()
            nameOf(chat)
            withTimeline(chat) { it.toggleReaction(requireString("message_id"), requireString("emoji")) }
            buildJsonObject { put("done", true) }
        },
        Tool(
            name = "mark_read",
            title = "Mark a chat read",
            description = "Marks everything in a chat as read (sending read receipts, unless the user turned them off).",
            permission = McpPermission.MarkRead,
            readOnly = false,
            properties = chatProps(),
            required = CHAT_REQUIRED,
        ) {
            val chat = chat()
            nameOf(chat)
            withTimeline(chat) { it.markAsRead() }
            buildJsonObject { put("done", true) }
        },
        Tool(
            name = "update_chat",
            title = "Change a chat's settings",
            description = "Mutes or unmutes a chat, makes it a favourite or not, archives it (low priority) or not, " +
                "or marks it unread. Only the fields given change.",
            permission = McpPermission.ManageChats,
            readOnly = false,
            properties = chatProps(
                "muted" to boolProp("Muted (no notifications)."),
                "favourite" to boolProp("A favourite."),
                "archived" to boolProp("Archived (low priority)."),
                "marked_unread" to boolProp("Marked unread."),
            ),
            required = CHAT_REQUIRED,
        ) {
            val chat = chat()
            nameOf(chat)
            val core = core()
            bool("muted")?.let { core.setMuted(chat, it) }
            bool("favourite")?.let { core.setFavourite(chat, it) }
            bool("archived")?.let { core.setLowPriority(chat, it) }
            bool("marked_unread")?.let { core.setMarkedUnread(chat, it) }
            buildJsonObject { put("done", true) }
        },
        Tool(
            name = "edit_message",
            title = "Edit a message",
            description = "Changes the text of one of the user's own messages. The user may be asked to approve it first.",
            permission = McpPermission.EditMessages,
            readOnly = false,
            properties = chatProps(
                "message_id" to stringProp("The user's message (from read_messages)."),
                "text" to stringProp("Its new text."),
            ),
            required = CHAT_REQUIRED + listOf("message_id", "text"),
        ) {
            val chat = chat()
            val text = requireString("text").take(MAX_SEND_CHARS)
            val name = nameOf(chat)
            if (settings.current.confirmSends && !confirm(client, McpAction.Edit, name, text)) throw Denied()
            withTimeline(chat) { it.edit(requireString("message_id"), text, emptyList()) }
            buildJsonObject { put("done", true) }
        },
        Tool(
            name = "delete_message",
            title = "Delete a message",
            description = "Deletes one of the user's own messages for everyone. The user may be asked to approve it first.",
            permission = McpPermission.EditMessages,
            readOnly = false,
            destructive = true,
            properties = chatProps("message_id" to stringProp("The user's message (from read_messages).")),
            required = CHAT_REQUIRED + "message_id",
        ) {
            val chat = chat()
            val name = nameOf(chat)
            if (settings.current.confirmSends && !confirm(client, McpAction.Delete, name, null)) throw Denied()
            withTimeline(chat) { it.delete(requireString("message_id")) }
            buildJsonObject { put("done", true) }
        },
    )

    /** The user said no (or didn't answer). */
    private class Denied : Exception("The user didn't allow this.")

    /** `tools/list`: the tools the user allows now, in a fixed order. */
    override fun list(): JsonArray {
        val allowed = settings.current.permissions
        return buildJsonArray {
            for (tool in tools) {
                if (tool.permission !in allowed) continue
                add(buildJsonObject {
                    put("name", tool.name)
                    put("title", tool.title)
                    put("description", tool.description)
                    putJsonObject("inputSchema") {
                        put("type", "object")
                        put("properties", tool.properties)
                        if (tool.required.isNotEmpty()) putJsonArray("required") { tool.required.forEach { add(JsonPrimitive(it)) } }
                        put("additionalProperties", false)
                    }
                    putJsonObject("annotations") {
                        put("title", tool.title)
                        put("readOnlyHint", tool.readOnly)
                        put("destructiveHint", tool.destructive)
                        put("openWorldHint", !tool.readOnly)
                    }
                })
            }
        }
    }

    /** Whether there's a tool of this name (allowed or not). */
    override fun exists(name: String): Boolean = tools.any { it.name == name }

    /** Every tool's name and description, allowed or not (Claude Desktop's extension lists them). */
    fun catalog(): List<Pair<String, String>> = tools.map { it.name to it.description }

    /**
     * `tools/call`: the tool's result (`content`, `structuredContent`, `isError`). A tool the user
     * doesn't allow is an error the assistant can read, as is anything that goes wrong.
     */
    override suspend fun call(name: String, args: JsonObject, client: String?): JsonObject {
        val tool = tools.first { it.name == name }
        if (!settings.current.allows(tool.permission)) {
            record(McpActivity(nowMs(), client, name, null, McpActivity.Outcome.Denied))
            return errorResult("The user hasn't allowed this in Estuary (Settings › MCP server).")
        }
        if (isLocked()) {
            record(McpActivity(nowMs(), client, name, null, McpActivity.Outcome.Denied))
            return errorResult("Estuary is locked: the user has to unlock it first.")
        }
        if (!rateAllows(tool)) return errorResult("Too many requests; wait a little.")
        val call = Call(args, client)
        return try {
            val result = tool.run(call)
            record(McpActivity(nowMs(), client, name, call.chatName, McpActivity.Outcome.Done))
            buildJsonObject {
                putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", result.toString()) }) }
                if (result is JsonObject) put("structuredContent", result)
                put("isError", false)
            }
        } catch (e: Denied) {
            record(McpActivity(nowMs(), client, name, call.chatName, McpActivity.Outcome.Denied))
            errorResult(e.message.orEmpty())
        } catch (e: ToolError) {
            record(McpActivity(nowMs(), client, name, call.chatName, McpActivity.Outcome.Failed))
            errorResult(e.message.orEmpty())
        } catch (e: CoreException) {
            record(McpActivity(nowMs(), client, name, call.chatName, McpActivity.Outcome.Failed))
            errorResult(e.message ?: "Estuary couldn't do it.")
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            record(McpActivity(nowMs(), client, name, call.chatName, McpActivity.Outcome.Failed))
            errorResult("It took too long; try again.")
        }
    }

    // --- Helpers ------------------------------------------------------------------------------

    private suspend fun core(): EstuaryCore = app.core.get()

    /** The accounts assistants may see. */
    private suspend fun accounts(): List<Account> =
        core().accountsFlow().first().filter { settings.current.shows(it.id) }

    private suspend fun requireAccount(id: String): Account =
        accounts().firstOrNull { it.id == id } ?: throw ToolError("No account $id (see list_accounts)")

    /** The chat named by `account_id` and `chat_id`, if it's one assistants may see. */
    private suspend fun Call.chat(): ChatRef {
        val account = requireAccount(requireString("account_id"))
        val chat = ChatRef(account.id, account.network, requireString("chat_id"))
        if (!visible(chat)) throw ToolError("No such chat")
        return chat
    }

    /** Neither locked on this device nor in an account the user left out. */
    private fun visible(chat: ChatRef): Boolean = settings.current.shows(chat.accountId) && !app.chatLock.isLocked(chat)

    /** The chat's name, for approvals and the activity list. */
    private suspend fun Call.nameOf(chat: ChatRef): String =
        runCatching { core().chatDetails(chat).name }.getOrDefault(chat.id).also { chatName = it }

    private suspend fun <T> withTimeline(chat: ChatRef, use: suspend (chat.estuary.core.ChatTimeline) -> T): T {
        val timeline = core().openTimeline(chat)
        return try {
            use(timeline)
        } finally {
            timeline.close()
        }
    }

    private fun JsonObjectBuilderScope.putChat(chat: ChatRef) {
        put("account_id", chat.accountId)
        put("chat_id", chat.id)
    }

    private suspend fun chatJson(summary: ChatSummary): JsonObject {
        val latest = summary.preview?.let { eventContentUiText(it.content, it.isOwn).load().take(MAX_TEXT_CHARS) }
        return buildJsonObject {
            putChat(summary.chat)
            put("name", summary.name)
            put("network", networkName(summary.chat.network))
            put("is_group", !summary.isDirect)
            put("unread", summary.unreadCount.toLong())
            if (summary.mentionCount > 0u) put("mentions", summary.mentionCount.toLong())
            if (summary.isMuted) put("muted", true)
            if (summary.isFavourite) put("favourite", true)
            if (summary.isLowPriority) put("archived", true)
            summary.lastActivityMs?.let { put("last_activity", time(it.toLong())) }
            summary.preview?.let { preview ->
                putJsonObject("latest_message") {
                    put("from", if (preview.isOwn) "me" else preview.senderName ?: "")
                    put("text", latest.orEmpty())
                }
            }
        }
    }

    private suspend fun messageJson(event: TimelineEvent): JsonObject {
        val text = eventContentUiText(event.content, event.isOwn).load().take(MAX_TEXT_CHARS)
        val quote = event.inReplyTo?.let { reply -> reply.content?.let { eventContentUiText(it, reply.isOwn).load().take(MAX_QUOTE_CHARS) } }
        return buildJsonObject {
            event.eventId?.let { put("message_id", it) }
            put("from", if (event.isOwn) "me" else event.senderName ?: event.senderId)
            if (!event.isOwn) put("from_id", event.senderId)
            put("time", time(event.timestampMs.toLong()))
            put("text", text)
            if (event.isEdited) put("edited", true)
            event.inReplyTo?.let { reply ->
                putJsonObject("reply_to") {
                    put("message_id", reply.eventId)
                    put("from", if (reply.isOwn) "me" else reply.senderName ?: reply.senderId.orEmpty())
                    quote?.let { put("text", it) }
                }
            }
            if (event.reactions.isNotEmpty()) {
                putJsonArray("reactions") {
                    event.reactions.forEach { add(buildJsonObject { put("emoji", it.key); put("count", it.count.toLong()) }) }
                }
            }
        }
    }

    // --- Limits -------------------------------------------------------------------------------

    private val recent = ArrayDeque<Long>()
    private val recentSends = ArrayDeque<Long>()

    /** At most [MAX_CALLS_PER_MINUTE] calls a minute, of which [MAX_SENDS_PER_MINUTE] change things. */
    private fun rateAllows(tool: Tool): Boolean = synchronized(recent) {
        val now = nowMs()
        recent.removeAll { now - it > 60_000 }
        recentSends.removeAll { now - it > 60_000 }
        if (recent.size >= MAX_CALLS_PER_MINUTE) return false
        if (!tool.readOnly && recentSends.size >= MAX_SENDS_PER_MINUTE) return false
        recent.addLast(now)
        if (!tool.readOnly) recentSends.addLast(now)
        true
    }

    private companion object {
        val CHAT_REQUIRED = listOf("account_id", "chat_id")
        const val MAX_TEXT_CHARS = 4000
        const val MAX_QUOTE_CHARS = 300
        const val MAX_SEND_CHARS = 10_000
        const val MAX_PAGES = 10
        const val PAGE_SETTLE_MS = 3_000L
        const val LOAD_TIMEOUT_MS = 15_000L
        const val MAX_CALLS_PER_MINUTE = 120
        const val MAX_SENDS_PER_MINUTE = 20

        fun nowMs(): Long = System.currentTimeMillis()

        fun time(ms: Long): String =
            Instant.ofEpochMilli(ms).truncatedTo(ChronoUnit.SECONDS).atZone(ZoneId.systemDefault()).toOffsetDateTime().toString()

        fun connectionName(state: ConnectionState): String = when (state) {
            ConnectionState.Connecting -> "connecting"
            ConnectionState.Connected -> "connected"
            ConnectionState.Offline -> "offline"
            is ConnectionState.SignedOut -> "signed out"
            is ConnectionState.Error -> "error"
        }

        fun networkName(network: NetworkKind): String = when (network) {
            NetworkKind.MATRIX -> "matrix"
            NetworkKind.WHATS_APP -> "whatsapp"
        }

        fun errorResult(message: String): JsonObject = buildJsonObject {
            putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", message) }) }
            put("isError", true)
        }

        fun props(vararg entries: Pair<String, JsonObject>): JsonObject = JsonObject(mapOf(*entries))

        fun chatProps(vararg more: Pair<String, JsonObject>): JsonObject = props(
            "account_id" to stringProp("The chat's account (from list_accounts or list_chats)."),
            "chat_id" to stringProp("The chat (from list_chats)."),
            *more,
        )

        fun stringProp(description: String) = buildJsonObject { put("type", "string"); put("description", description) }

        fun intProp(description: String) = buildJsonObject { put("type", "integer"); put("description", description) }

        fun boolProp(description: String) = buildJsonObject { put("type", "boolean"); put("description", description) }

        fun enumProp(description: String, vararg values: String) = buildJsonObject {
            put("type", "string")
            put("description", description)
            putJsonArray("enum") { values.forEach { add(JsonPrimitive(it)) } }
        }
    }
}

private typealias JsonObjectBuilderScope = kotlinx.serialization.json.JsonObjectBuilder
