package chat.estuary.desktop

import chat.estuary.mcp.McpProtocol
import chat.estuary.mcp.McpSettingsStore
import chat.estuary.prefs.PropertiesFileStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.Executors

/**
 * `Estuary --mcp`: MCP over stdio, for clients that start their servers themselves (Claude
 * Desktop). Each message read is passed on to the running app's server ([DesktopMcpHost]) with
 * the token, and its answer written back; the app is started in the tray if it isn't running.
 * Nothing else is started here (no window, no core), and nothing but MCP messages goes to stdout.
 */
internal object McpBridge {
    const val FLAG = "--mcp"

    /**
     * What MCP clients run (with [FLAG]): the installed app's launcher; from the MSIX, its alias
     * (the package's own path can't be run by other apps). `null` in runs from Gradle.
     */
    val command: String? by lazy {
        if (WindowsPackage.family != null && !WindowsPackage.foreign) {
            System.getenv("LOCALAPPDATA")?.let { File(it, "Microsoft\\WindowsApps\\estuary.exe").path }
        } else {
            DesktopPaths.launcher
        }
    }

    private val out = BufferedWriter(OutputStreamWriter(FileOutputStream(FileDescriptor.out), Charsets.UTF_8))

    /** The protocol version agreed by an `initialize` (the earlier protocols), and its session. */
    @Volatile private var agreed: String? = null
    @Volatile private var session: String? = null

    fun run() {
        // Anything else printed would corrupt the messages: what libraries print goes to stderr,
        // which MCP clients keep in their logs (so does what's said here; never a message).
        System.setOut(System.err)
        System.err.println("Estuary ${desktopAppVersion()}: passing MCP messages to the app")
        val input = BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))
        // Requests may overlap (a send waiting for the user's yes shouldn't hold up the others).
        Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            try {
                while (true) {
                    val line = input.readLine() ?: break
                    if (line.isBlank()) continue
                    pool.submit { forward(line) }
                }
            } catch (e: IOException) {
                System.err.println("Estuary: the client's messages couldn't be read: $e")
            }
        }
        System.err.println("Estuary: the client closed the connection")
    }

    private fun forward(line: String) {
        val message = runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull()
        val id = message?.get("id")?.takeIf { it !is JsonNull }
        val method = (message?.get("method") as? JsonPrimitive)?.contentOrNull
        val settings = McpSettingsStore(PropertiesFileStore(DesktopPaths.dataDir.resolve("${DesktopMcpHost.STORE}.properties"))).current
        if (!settings.enabled) {
            System.err.println("Estuary's MCP server is off: turn it on in Estuary › Settings › MCP server.")
            if (id != null) write(error(id, "Estuary's MCP server is off: the user can turn it on in Estuary › Settings › MCP server."))
            return
        }
        // Made when the app's server starts: if there's none yet, the app (started now) makes it.
        var token = McpToken.read(DesktopPaths.dataDir)
        if (token == null) {
            val why = startApp(settings.port)
            if (why != null) {
                if (id != null) write(error(id, why))
                return
            }
            token = McpToken.read(DesktopPaths.dataDir)
        }
        if (token == null) {
            if (id != null) write(error(id, "Estuary couldn't be reached: open Estuary › Settings › MCP server once."))
            return
        }
        val headers = linkedMapOf(
            "Content-Type" to "application/json",
            "Accept" to "application/json, text/event-stream",
            "Authorization" to "Bearer $token",
            "User-Agent" to "estuary-mcp-bridge",
        )
        val params = message?.get("params") as? JsonObject
        val version = ((params?.get("_meta") as? JsonObject)?.get(META_VERSION) as? JsonPrimitive)?.contentOrNull
        if (version != null) {
            // The stateless protocol: over HTTP the headers repeat the body.
            headers[McpProtocol.HEADER_VERSION] = version
            method?.let { headers[McpProtocol.HEADER_METHOD] = it }
            if (method == "tools/call") (params?.get("name") as? JsonPrimitive)?.contentOrNull?.let { headers[McpProtocol.HEADER_NAME] = it }
        } else if (method != "initialize") {
            agreed?.let { headers[McpProtocol.HEADER_VERSION] = it }
            session?.let { headers[McpProtocol.HEADER_SESSION] = it }
        }
        val url = DesktopMcpHost.endpoint(settings.port)
        val response = try {
            post(url, line, headers)
        } catch (_: ConnectException) {
            // Not running: started in the tray, then once more.
            startApp(settings.port)?.let { why ->
                if (id != null) write(error(id, why))
                return
            }
            runCatching { post(url, line, headers) }.getOrElse {
                if (id != null) write(error(id, "Estuary didn't answer."))
                return
            }
        } catch (e: IOException) {
            if (id != null) write(error(id, "Estuary didn't answer (${e.message})."))
            return
        }
        if (method == "initialize" && response.status == 200) {
            session = response.session
            agreed = runCatching {
                ((Json.parseToJsonElement(response.body) as JsonObject)["result"] as JsonObject)["protocolVersion"]
                    ?.let { (it as JsonPrimitive).content }
            }.getOrNull()
        }
        when {
            response.status == 202 -> Unit
            response.body.startsWith("{") -> write(response.body)
            id != null -> write(error(id, "Estuary refused the request (HTTP ${response.status})."))
        }
    }

    private class Response(val status: Int, val body: String, val session: String?)

    private fun post(url: String, body: String, headers: Map<String, String>): Response {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = 2_000
            // Long enough for the user to answer an approval.
            connection.readTimeout = 180_000
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            connection.outputStream.use { it.write(body.toByteArray()) }
            val status = connection.responseCode
            val text = (if (status < 400) connection.inputStream else connection.errorStream)
                ?.use { it.readBytes().decodeToString() }.orEmpty()
            return Response(status, text.trim(), connection.getHeaderField(McpProtocol.HEADER_SESSION))
        } finally {
            connection.disconnect()
        }
    }

    /** Starts Estuary in the tray and waits for its server: `null` once it answers, else why not. */
    @Synchronized
    private fun startApp(port: Int): String? {
        if (listening(port)) return null
        // Started from another app's package (Claude Desktop from the Microsoft Store): Estuary
        // started from here would run in that app's container, its data kept in that app's folder.
        if (WindowsPackage.foreign) return "Estuary isn't running: open it, then try again (it can't be started from here)."
        val command = command ?: return "Estuary isn't running: open it, then try again."
        val started = runCatching {
            ProcessBuilder(command, StartAtLogin.BACKGROUND)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
                .also { it.outputStream.close() }
        }.getOrElse { return "Estuary isn't running and couldn't be started: open it, then try again." }
        repeat(START_TRIES) {
            Thread.sleep(500)
            if (listening(port)) return null
            // Gone at once without a server: another Estuary has the data, one without it (older).
            if (!started.isAlive && !listening(port)) {
                return "Another Estuary is running without the MCP server (an older version?): update it, or quit it and try again."
            }
        }
        return "Estuary didn't start in time."
    }

    private fun listening(port: Int): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) }
    }.isSuccess

    @Synchronized
    private fun write(json: String) {
        out.write(json.replace("\n", ""))
        out.write("\n")
        out.flush()
    }

    private fun error(id: JsonElement, message: String): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        putJsonObject("error") {
            put("code", -32603)
            put("message", message)
        }
    }.toString()

    private const val META_VERSION = "io.modelcontextprotocol/protocolVersion"

    /** Up to 45 seconds for the app (and its core) to start. */
    private const val START_TRIES = 90
}
