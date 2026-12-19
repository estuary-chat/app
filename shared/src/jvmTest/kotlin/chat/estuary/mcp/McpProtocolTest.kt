package chat.estuary.mcp

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpProtocolTest {
    /** One tool, `echo`, which answers with its arguments and who called. */
    private class EchoTools : McpToolSet {
        var lastClient: String? = null

        override fun list(): JsonArray = buildJsonArray {
            add(buildJsonObject { put("name", "echo") })
        }

        override fun exists(name: String) = name == "echo"

        override suspend fun call(name: String, args: JsonObject, client: String?): JsonObject {
            lastClient = client
            return buildJsonObject {
                putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", args.toString()) }) }
                put("isError", false)
            }
        }
    }

    private val tools = EchoTools()
    private val protocol = McpProtocol(tools, "1.2.3")

    private fun post(body: String, headers: Map<String, String> = emptyMap()): McpProtocol.Reply = runBlocking {
        val byName = headers.mapKeys { it.key.lowercase() }
        protocol.post(body) { byName[it.lowercase()] }
    }

    private fun json(reply: McpProtocol.Reply): JsonObject = Json.parseToJsonElement(reply.body!!).jsonObject

    private fun errorCode(reply: McpProtocol.Reply): Int = json(reply)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int

    private val modernMeta = """"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28",""" +
        """"io.modelcontextprotocol/clientInfo":{"name":"test-client","version":"1"},""" +
        """"io.modelcontextprotocol/clientCapabilities":{}}"""

    private fun modernHeaders(method: String, name: String? = null) = buildMap {
        put("MCP-Protocol-Version", "2026-07-28")
        put("Mcp-Method", method)
        name?.let { put("Mcp-Name", it) }
    }

    @Test
    fun initializeAgreesOnTheClientsVersionAndGivesASession() {
        val reply = post("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"claude-ai","version":"0.1"}}}""")
        assertEquals(200, reply.status)
        val result = json(reply)["result"]!!.jsonObject
        assertEquals("2025-06-18", result["protocolVersion"]!!.jsonPrimitive.content)
        assertEquals("estuary", result["serverInfo"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        val session = reply.headers[McpProtocol.HEADER_SESSION]!!

        // Later requests in that session carry the client's name to the tools.
        val call = post(
            """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"echo","arguments":{"a":1}}}""",
            mapOf("MCP-Protocol-Version" to "2025-06-18", "Mcp-Session-Id" to session),
        )
        assertEquals(200, call.status)
        assertEquals("claude-ai", tools.lastClient)
    }

    @Test
    fun initializeWithAnUnknownVersionOffersTheNewest() {
        val reply = post("""{"jsonrpc":"2.0","id":"x","method":"initialize","params":{"protocolVersion":"2024-11-05","capabilities":{}}}""")
        assertEquals(McpProtocol.LEGACY_VERSIONS.first(), json(reply)["result"]!!.jsonObject["protocolVersion"]!!.jsonPrimitive.content)
    }

    @Test
    fun notificationsAndResponsesGetAnEmpty202() {
        val notification = post("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        assertEquals(202, notification.status)
        assertNull(notification.body)
        assertEquals(202, post("""{"jsonrpc":"2.0","id":5,"result":{}}""").status)
    }

    @Test
    fun badBodiesAreRefused() {
        assertEquals(400, post("not json").status)
        assertEquals(-32700, errorCode(post("not json")))
        assertEquals(-32600, errorCode(post("""[{"jsonrpc":"2.0","id":1,"method":"ping"}]""")))
        assertEquals(-32600, errorCode(post("""{"jsonrpc":"2.0","id":1}""")))
    }

    @Test
    fun legacyListsToolsAndAnswersPing() {
        val list = post("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
        assertEquals("echo", json(list)["result"]!!.jsonObject["tools"]!!.jsonArray[0].jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals(JsonObject(emptyMap()), json(post("""{"jsonrpc":"2.0","id":2,"method":"ping"}"""))["result"])
        val unknown = post("""{"jsonrpc":"2.0","id":3,"method":"resources/list"}""")
        assertEquals(-32601, errorCode(unknown))
    }

    @Test
    fun unknownToolIsInvalidParams() {
        assertEquals(-32602, errorCode(post("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"nope"}}""")))
    }

    @Test
    fun modernDiscoverDescribesTheServer() {
        val reply = post("""{"jsonrpc":"2.0","id":1,"method":"server/discover","params":{$modernMeta}}""", modernHeaders("server/discover"))
        assertEquals(200, reply.status)
        val result = json(reply)["result"]!!.jsonObject
        assertEquals("complete", result["resultType"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive("2026-07-28"), result["supportedVersions"]!!.jsonArray[0])
        assertTrue("tools" in result["capabilities"]!!.jsonObject)
        assertEquals("1.2.3", result["_meta"]!!.jsonObject["io.modelcontextprotocol/serverInfo"]!!.jsonObject["version"]!!.jsonPrimitive.content)
        assertTrue("ttlMs" in result && "cacheScope" in result)
    }

    @Test
    fun modernToolListCarriesCacheHints() {
        val reply = post("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{$modernMeta}}""", modernHeaders("tools/list"))
        assertEquals(200, reply.status)
        val result = json(reply)["result"]!!.jsonObject
        assertEquals("complete", result["resultType"]!!.jsonPrimitive.content)
        assertEquals("echo", result["tools"]!!.jsonArray[0].jsonObject["name"]!!.jsonPrimitive.content)
        // Required by 2026-07-28 (Claude's Cowork sessions refuse the list without them).
        assertTrue(result["ttlMs"]!!.jsonPrimitive.long >= 0)
        assertEquals("private", result["cacheScope"]!!.jsonPrimitive.content)
    }

    @Test
    fun modernToolCallNamesTheClient() {
        val reply = post(
            """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"echo","arguments":{},$modernMeta}}""",
            modernHeaders("tools/call", "echo"),
        )
        assertEquals(200, reply.status)
        assertEquals("complete", json(reply)["result"]!!.jsonObject["resultType"]!!.jsonPrimitive.content)
        assertEquals("test-client", tools.lastClient)
    }

    @Test
    fun modernHeadersMustMatchTheBody() {
        val body = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"echo",$modernMeta}}"""
        assertEquals(-32020, errorCode(post(body, modernHeaders("tools/list", "echo"))))
        assertEquals(-32020, errorCode(post(body, modernHeaders("tools/call", "other"))))
        assertEquals(-32020, errorCode(post(body, modernHeaders("tools/call"))))
        assertEquals(400, post(body, emptyMap()).status)
    }

    @Test
    fun modernUnsupportedVersionListsOurs() {
        val meta = modernMeta.replace("2026-07-28", "2099-01-01")
        val reply = post("""{"jsonrpc":"2.0","id":1,"method":"ping","params":{$meta}}""", modernHeaders("ping") + ("MCP-Protocol-Version" to "2099-01-01"))
        assertEquals(400, reply.status)
        val error = json(reply)["error"]!!.jsonObject
        assertEquals(-32022, error["code"]!!.jsonPrimitive.int)
        assertEquals("2099-01-01", error["data"]!!.jsonObject["requested"]!!.jsonPrimitive.content)
    }

    @Test
    fun modernNeedsClientCapabilitiesAndKnownMethods() {
        val noCapabilities = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "ping")
            putJsonObject("params") { putJsonObject("_meta") { put("io.modelcontextprotocol/protocolVersion", "2026-07-28") } }
        }.toString()
        assertEquals(-32602, errorCode(post(noCapabilities, modernHeaders("ping"))))
        val unknown = post("""{"jsonrpc":"2.0","id":1,"method":"resources/list","params":{$modernMeta}}""", modernHeaders("resources/list"))
        assertEquals(404, unknown.status)
        assertEquals(-32601, errorCode(unknown))
    }

    @Test
    fun userAgentNames() {
        assertEquals("claude-code", McpProtocol.userAgentName("claude-code/2.1.0 (cli)"))
        assertNull(McpProtocol.userAgentName(null))
    }
}
