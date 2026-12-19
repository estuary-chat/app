package chat.estuary.mcp

import chat.estuary.prefs.KeyValueStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What an assistant connected over MCP (Model Context Protocol: Claude and other AI apps) may do
 * with Estuary. The user picks them (Settings › MCP server › Advanced); [DEFAULT] when first
 * turned on: reading, nothing that changes anything. Locked chats are never shown, whatever these.
 */
enum class McpPermission(val key: String) {
    /** The accounts, the chat list (names, unread counts, latest message), a chat's details and members. */
    ReadChats("read_chats"),

    /** The messages in chats, and searching them. */
    ReadMessages("read_messages"),

    /** Finding people in the accounts' contacts. */
    ReadPeople("read_people"),

    /** Sending messages and replies. */
    SendMessages("send_messages"),

    /** Reacting to messages. */
    React("react"),

    /** Marking chats read. */
    MarkRead("mark_read"),

    /** Muting, favouriting, archiving and marking chats unread. */
    ManageChats("manage_chats"),

    /** Editing and deleting the user's own messages. */
    EditMessages("edit_messages"),
    ;

    companion object {
        val DEFAULT = setOf(ReadChats, ReadMessages)

        fun of(key: String): McpPermission? = entries.firstOrNull { it.key == key }
    }
}

/**
 * The MCP server's settings. [accounts]: the accounts assistants see (empty: all of them).
 * [confirmSends]: each message an assistant sends (or edits, or deletes) waits for the user's yes.
 */
data class McpSettings(
    val enabled: Boolean = false,
    val port: Int = DEFAULT_PORT,
    val permissions: Set<McpPermission> = McpPermission.DEFAULT,
    val accounts: Set<String> = emptySet(),
    val confirmSends: Boolean = true,
) {
    fun allows(permission: McpPermission): Boolean = permission in permissions

    fun shows(accountId: String): Boolean = accounts.isEmpty() || accountId in accounts

    companion object {
        /** Where the server listens on this computer unless the user picks another port. */
        const val DEFAULT_PORT = 47823
    }
}

/** [McpSettings], kept in a store of their own (the app's "mcp" preferences). */
class McpSettingsStore(private val store: KeyValueStore) {
    private val _settings = MutableStateFlow(read())
    val settings: StateFlow<McpSettings> = _settings.asStateFlow()

    val current: McpSettings get() = _settings.value

    fun update(change: (McpSettings) -> McpSettings) {
        val next = change(_settings.value)
        if (next == _settings.value) return
        store.edit {
            putBoolean(ENABLED, next.enabled)
            putInt(PORT, next.port)
            putStringSet(PERMISSIONS, next.permissions.mapTo(HashSet()) { it.key })
            putStringSet(ACCOUNTS, next.accounts)
            putBoolean(CONFIRM_SENDS, next.confirmSends)
        }
        _settings.value = next
    }

    private fun read(): McpSettings {
        val defaults = McpSettings()
        return McpSettings(
            enabled = store.getBoolean(ENABLED, defaults.enabled),
            port = store.getInt(PORT, defaults.port).takeIf { it in 1024..65535 } ?: defaults.port,
            permissions = store.getStringSet(PERMISSIONS)?.mapNotNullTo(HashSet()) { McpPermission.of(it) }
                ?: defaults.permissions,
            accounts = store.getStringSet(ACCOUNTS) ?: defaults.accounts,
            confirmSends = store.getBoolean(CONFIRM_SENDS, defaults.confirmSends),
        )
    }

    private companion object {
        const val ENABLED = "enabled"
        const val PORT = "port"
        const val PERMISSIONS = "permissions"
        const val ACCOUNTS = "accounts"
        const val CONFIRM_SENDS = "confirm_sends"
    }
}
