package chat.estuary.desktop

import chat.estuary.mcp.McpProtocol
import chat.estuary.mcp.McpToolSet
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI

class McpHttpServerTest {
    private object NoTools : McpToolSet {
        override fun list() = JsonArray(emptyList())
        override fun exists(name: String) = false
        override suspend fun call(name: String, args: JsonObject, client: String?) = JsonObject(emptyMap())
    }

    private val port = ServerSocket(0).use { it.localPort }
    private val server = McpHttpServer(McpProtocol(NoTools, "test"), { TOKEN }, port)

    @After
    fun stop() = server.stop()

    private fun request(
        method: String = "POST",
        path: String = DesktopMcpHost.PATH,
        token: String? = TOKEN,
        body: String = PING,
    ): Pair<Int, String> {
        val connection = URI("http://127.0.0.1:$port$path").toURL().openConnection() as HttpURLConnection
        connection.requestMethod = method
        token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
        if (method == "POST") {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body.toByteArray()) }
        }
        val status = connection.responseCode
        val text = (if (status < 400) connection.inputStream else connection.errorStream)?.use { it.readBytes().decodeToString() }.orEmpty()
        return status to text
    }

    @Test
    fun answersWithTheToken() {
        val (status, body) = request()
        assertEquals(200, status)
        assertTrue(body.contains("\"result\""))
    }

    @Test
    fun refusesWithoutTheRightToken() {
        assertEquals(401, request(token = null).first)
        assertEquals(401, request(token = "estuary_wrong").first)
    }

    /**
     * The status of a POST written by hand: HttpURLConnection won't send the Host and Origin
     * headers it's given.
     */
    private fun rawStatus(host: String, origin: String? = null): Int = Socket().use { socket ->
        socket.connect(InetSocketAddress("127.0.0.1", port))
        val request = "POST ${DesktopMcpHost.PATH} HTTP/1.1\r\nHost: $host\r\nAuthorization: Bearer $TOKEN\r\n" +
            (origin?.let { "Origin: $it\r\n" } ?: "") +
            "Content-Type: application/json\r\nContent-Length: ${PING.length}\r\nConnection: close\r\n\r\n$PING"
        socket.getOutputStream().write(request.toByteArray())
        socket.getInputStream().bufferedReader().readLine().split(' ')[1].toInt()
    }

    @Test
    fun refusesWebPages() {
        assertEquals(403, rawStatus("127.0.0.1:$port", origin = "https://evil.example"))
        assertEquals(200, rawStatus("127.0.0.1:$port", origin = "http://127.0.0.1:$port"))
        assertEquals(200, rawStatus("localhost:$port"))
    }

    @Test
    fun refusesOtherHostNames() {
        // DNS rebinding: a page's own name in the Host header.
        assertEquals(403, rawStatus("evil.example:$port"))
    }

    @Test
    fun onlyPostOnTheEndpoint() {
        assertEquals(405, request(method = "GET").first)
        assertEquals(405, request(method = "DELETE").first)
        assertEquals(404, request(path = "/other").first)
    }

    @Test
    fun notificationsGet202() {
        assertEquals(202, request(body = """{"jsonrpc":"2.0","method":"notifications/initialized"}""").first)
    }

    private companion object {
        const val TOKEN = "estuary_test-token"
        const val PING = """{"jsonrpc":"2.0","id":1,"method":"ping"}"""
    }
}
