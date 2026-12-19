package chat.estuary.mcp

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.security.SecureRandom

/** The tools [McpProtocol] serves ([McpTools]). */
interface McpToolSet {
    /** `tools/list`'s tools: those the user allows now. */
    fun list(): JsonArray

    /** Whether there's a tool of this name (allowed or not). */
    fun exists(name: String): Boolean

    /** `tools/call`'s result (`content`, `structuredContent`, `isError`). */
    suspend fun call(name: String, args: JsonObject, client: String?): JsonObject
}

/**
 * MCP's messages (JSON-RPC 2.0) as they come over HTTP: one request per POST, answered with JSON
 * (no event streams: nothing here runs long enough to need one, and the server sends nothing on
 * its own). Both kinds of client are served:
 * - the stateless protocol ([MODERN_VERSIONS], 2026-07-28): every request names its version,
 *   client and capabilities in `_meta`, and the HTTP headers repeat the version and method;
 * - the earlier ones ([LEGACY_VERSIONS]): an `initialize` request first, then plain requests.
 *
 * Transport-neutral: the HTTP server (the desktop's) passes each POST's body and headers and sends
 * back the [Reply]. Who may call at all (the token, the Origin) is the server's to check.
 */
class McpProtocol(private val tools: McpToolSet, private val appVersion: String) {
    /** What to answer: the HTTP status, a JSON body (none for 202) and extra headers. */
    class Reply(val status: Int, val body: String?, val headers: Map<String, String> = emptyMap())

    /** Legacy clients' names by the session id they were given, for approvals and the activity list. */
    private val sessions = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > MAX_SESSIONS
    }

    /** One POST: [body], and its headers by name ([header], any case). */
    suspend fun post(body: String, header: (String) -> String?): Reply {
        val message = try {
            Json.parseToJsonElement(body)
        } catch (_: SerializationException) {
            return error(400, null, PARSE_ERROR, "The body isn't JSON")
        }
        // Batches went in 2025-06-18; nobody sends them now.
        if (message !is JsonObject) return error(400, null, INVALID_REQUEST, "Send one JSON-RPC message per request")
        val id = message["id"]?.takeIf { it !is JsonNull }
        val method = (message["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (method == null) {
            // A client's answer to a request of ours: there are none, so nothing to do.
            if (id != null && ("result" in message || "error" in message)) return Reply(202, null)
            return error(400, id, INVALID_REQUEST, "No method")
        }
        // Notifications (initialized, cancelled): nothing to answer.
        if (id == null) return Reply(202, null)
        if (id !is JsonPrimitive || (!id.isString && id.longOrNull == null)) {
            return error(400, null, INVALID_REQUEST, "The id must be a string or a number")
        }
        val params = message["params"] as? JsonObject ?: JsonObject(emptyMap())
        val meta = params["_meta"] as? JsonObject
        val version = (meta?.get(META_VERSION) as? JsonPrimitive)?.contentOrNull
        return when {
            method == "initialize" -> initialize(id, params)
            version != null -> modern(id, method, params, meta, version, header)
            else -> legacy(id, method, params, header)
        }
    }

    // --- The stateless protocol ----------------------------------------------------------------

    private suspend fun modern(
        id: JsonElement,
        method: String,
        params: JsonObject,
        meta: JsonObject,
        version: String,
        header: (String) -> String?,
    ): Reply {
        if (version !in MODERN_VERSIONS) {
            return error(400, id, UNSUPPORTED_VERSION, "Protocol version $version isn't supported", buildJsonObject {
                putJsonArray("supported") { MODERN_VERSIONS.forEach { add(JsonPrimitive(it)) } }
                put("requested", version)
            })
        }
        // The headers must say what the body says (proxies and servers route on them).
        if (header(HEADER_VERSION) != version) return error(400, id, HEADER_MISMATCH, "$HEADER_VERSION doesn't match the request")
        if (header(HEADER_METHOD) != method) return error(400, id, HEADER_MISMATCH, "$HEADER_METHOD doesn't match the request")
        if (method == "tools/call" && header(HEADER_NAME) != (params["name"] as? JsonPrimitive)?.contentOrNull) {
            return error(400, id, HEADER_MISMATCH, "$HEADER_NAME doesn't match the request")
        }
        if (meta[META_CAPABILITIES] !is JsonObject) return error(400, id, INVALID_PARAMS, "_meta needs $META_CAPABILITIES")
        val client = ((meta[META_CLIENT] as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull
        val result = when (method) {
            "server/discover" -> buildJsonObject {
                putJsonArray("supportedVersions") { MODERN_VERSIONS.forEach { add(JsonPrimitive(it)) } }
                putJsonObject("capabilities") { putJsonObject("tools") {} }
                putJsonObject("_meta") { put(META_SERVER, serverInfo()) }
                put("instructions", INSTRUCTIONS)
                cacheHints()
            }
            "ping" -> JsonObject(emptyMap())
            // Strict clients (Claude's Cowork and Code sessions) refuse a list without the hints.
            "tools/list" -> buildJsonObject {
                put("tools", tools.list())
                cacheHints()
            }
            "tools/call" -> when (val called = callTool(params, client)) {
                is Called.Result -> called.result
                is Called.Unknown -> return error(400, id, INVALID_PARAMS, called.message)
            }
            else -> return error(404, id, METHOD_NOT_FOUND, "No method $method")
        }
        return success(id, JsonObject(mapOf("resultType" to JsonPrimitive("complete")) + result))
    }

    // --- The earlier protocols -----------------------------------------------------------------

    private fun initialize(id: JsonElement, params: JsonObject): Reply {
        val requested = (params["protocolVersion"] as? JsonPrimitive)?.contentOrNull
        // Theirs if it's one of ours, else our newest: the client decides whether it can go on.
        val chosen = requested?.takeIf { it in LEGACY_VERSIONS } ?: LEGACY_VERSIONS.first()
        val client = ((params["clientInfo"] as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull
        val session = newSessionId()
        synchronized(sessions) { sessions[session] = client ?: "" }
        return success(id, buildJsonObject {
            put("protocolVersion", chosen)
            putJsonObject("capabilities") { putJsonObject("tools") { put("listChanged", false) } }
            put("serverInfo", serverInfo())
            put("instructions", INSTRUCTIONS)
        }, mapOf(HEADER_SESSION to session))
    }

    private suspend fun legacy(id: JsonElement, method: String, params: JsonObject, header: (String) -> String?): Reply {
        val version = header(HEADER_VERSION)
        if (version != null && version !in LEGACY_VERSIONS) {
            return if (version in MODERN_VERSIONS) {
                error(400, id, INVALID_PARAMS, "_meta needs $META_VERSION")
            } else {
                error(400, id, INVALID_REQUEST, "Protocol version $version isn't supported")
            }
        }
        // Sessions only name the client: one we don't know (the app restarted) is served anyway.
        val client = header(HEADER_SESSION)?.let { synchronized(sessions) { sessions[it] } }?.ifEmpty { null }
            ?: userAgentName(header("User-Agent"))
        val result = when (method) {
            "ping" -> JsonObject(emptyMap())
            "tools/list" -> buildJsonObject { put("tools", tools.list()) }
            "tools/call" -> when (val called = callTool(params, client)) {
                is Called.Result -> called.result
                is Called.Unknown -> return error(200, id, INVALID_PARAMS, called.message)
            }
            else -> return error(200, id, METHOD_NOT_FOUND, "No method $method")
        }
        return success(id, result)
    }

    // --- Both -----------------------------------------------------------------------------------

    private sealed interface Called {
        class Result(val result: JsonObject) : Called

        class Unknown(val message: String) : Called
    }

    private suspend fun callTool(params: JsonObject, client: String?): Called {
        val name = (params["name"] as? JsonPrimitive)?.contentOrNull
        if (name == null || !tools.exists(name)) return Called.Unknown("No tool ${name.orEmpty()}")
        val args = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())
        return Called.Result(tools.call(name, args, client))
    }

    /**
     * The caching hints 2026-07-28 requires on `server/discover` and list results. Private: the
     * tools depend on what this user allows. Short, as there's no list-changed stream: a tool the
     * user turns on shows within a minute, and one turned off is refused at once ([McpToolSet.call]).
     */
    private fun JsonObjectBuilder.cacheHints() {
        put("ttlMs", CACHE_TTL_MS)
        put("cacheScope", "private")
    }

    private fun serverInfo() = buildJsonObject {
        put("name", "estuary")
        put("title", "Estuary")
        put("version", appVersion)
    }

    private fun success(id: JsonElement, result: JsonObject, headers: Map<String, String> = emptyMap()) = Reply(
        200,
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        }.toString(),
        headers,
    )

    private fun error(status: Int, id: JsonElement?, code: Int, message: String, data: JsonElement? = null) = Reply(
        status,
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id ?: JsonNull)
            putJsonObject("error") {
                put("code", code)
                put("message", message)
                data?.let { put("data", it) }
            }
        }.toString(),
    )

    private fun newSessionId(): String =
        ByteArray(16).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private val random = SecureRandom()

    companion object {
        /** The stateless protocol's versions, newest first. */
        val MODERN_VERSIONS = listOf("2026-07-28")

        /** The versions with an `initialize` handshake, newest first. */
        val LEGACY_VERSIONS = listOf("2025-11-25", "2025-06-18", "2025-03-26")

        const val HEADER_VERSION = "MCP-Protocol-Version"
        const val HEADER_METHOD = "Mcp-Method"
        const val HEADER_NAME = "Mcp-Name"
        const val HEADER_SESSION = "Mcp-Session-Id"

        private const val META_VERSION = "io.modelcontextprotocol/protocolVersion"
        private const val META_CLIENT = "io.modelcontextprotocol/clientInfo"
        private const val META_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities"
        private const val META_SERVER = "io.modelcontextprotocol/serverInfo"

        private const val PARSE_ERROR = -32700
        private const val INVALID_REQUEST = -32600
        private const val METHOD_NOT_FOUND = -32601
        private const val INVALID_PARAMS = -32602
        private const val HEADER_MISMATCH = -32020
        private const val UNSUPPORTED_VERSION = -32022

        private const val MAX_SESSIONS = 64
        private const val CACHE_TTL_MS = 60_000L

        private const val INSTRUCTIONS =
            "Estuary is the user's messaging app: their Matrix and WhatsApp chats in one inbox. Find chats " +
                "with list_chats (or search_messages), then use their account_id and chat_id with the other " +
                "tools. Anything you send goes out in the user's name, to real people: only send what the user " +
                "asked for. Some tools may be missing: the user chooses what assistants may do."

        /** A client's name from its User-Agent ("claude-code/2.1.0 (…)" → "claude-code"). */
        fun userAgentName(agent: String?): String? =
            agent?.substringBefore(' ')?.substringBefore('/')?.takeIf { it.isNotBlank() }?.take(40)
    }
}
