package chat.estuary.mcp

import kotlinx.coroutines.flow.StateFlow

/**
 * The MCP server where the app has one (the desktop): its settings, whether it's running, the
 * token clients must send, and what assistants did. The tools themselves are [McpTools].
 */
interface McpHost {
    val settings: McpSettingsStore

    val status: StateFlow<McpStatus>

    /** The secret clients send (`Authorization: Bearer …`), made on first use. */
    fun token(): String

    /** Replaces the token: clients set up with the old one stop working. */
    fun newToken()

    /** How to connect: the server's address and ready-made settings for MCP clients. */
    fun connection(): McpConnection

    /**
     * Estuary as a Claude Desktop extension ([ClaudeDesktopBundle]), written to a file of the
     * app's: its path, for opening in Claude Desktop or saving elsewhere.
     */
    suspend fun claudeDesktopBundle(): String

    /**
     * Estuary as a Claude plugin for Cowork and Claude Code ([ClaudePlugin]), written to a file of
     * the app's: its path; `null` without an installed app to run (a run from Gradle).
     */
    suspend fun claudePlugin(): String?

    /** What assistants did lately (since the app started; nothing of it is stored). */
    val activity: StateFlow<List<McpActivity>>

    /** An assistant's request waiting for the user's yes or no ([McpSettings.confirmSends]). */
    val approval: StateFlow<McpApproval?>
}

sealed interface McpStatus {
    data object Off : McpStatus

    data class Running(val url: String) : McpStatus

    /** It couldn't start, e.g. the port is in use. */
    data class Failed(val reason: String) : McpStatus
}

/**
 * Ready-made settings for MCP clients. [url]: the server's endpoint. [launcher]: the installed
 * app's program, which MCP clients that start their servers themselves (Claude Desktop) run with
 * `--mcp` to reach the running app; `null` where there is none (runs from Gradle).
 */
data class McpConnection(val url: String, val launcher: String?)

/** One thing an assistant did, or tried to. [chat]: the chat's name, if it was about one. */
data class McpActivity(
    val atMs: Long,
    val client: String?,
    val tool: String,
    val chat: String?,
    val outcome: Outcome,
) {
    enum class Outcome { Done, Denied, Failed }
}

/** What an assistant asks the user's yes for. */
enum class McpAction { Send, Edit, Delete }

/**
 * An assistant ([client], by the name it gave) wants to [action] in [chat] ([text]: the message,
 * if there is one): [answer] with the user's choice. Unanswered, it's refused after a while.
 */
class McpApproval(
    val client: String?,
    val action: McpAction,
    val chat: String,
    val text: String?,
    val answer: (Boolean) -> Unit,
)
