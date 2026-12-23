package chat.estuary.desktop

import chat.estuary.mcp.ClaudeDesktopBundle
import chat.estuary.mcp.ClaudePlugin
import chat.estuary.mcp.McpAction
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Data
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Surface
import org.jetbrains.skia.svg.SVGDOM
import chat.estuary.mcp.McpActivity
import chat.estuary.mcp.McpApproval
import chat.estuary.mcp.McpConnection
import chat.estuary.mcp.McpHost
import chat.estuary.mcp.McpProtocol
import chat.estuary.mcp.McpSettingsStore
import chat.estuary.mcp.McpStatus
import chat.estuary.mcp.McpTools
import com.sun.jna.platform.win32.Crypt32Util
import com.sun.jna.platform.win32.WinCrypt
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The desktop's MCP server (Settings › MCP server): an HTTP endpoint on this computer only
 * (127.0.0.1), for clients holding the token. Off until the user turns it on; follows the
 * settings while the app runs. Clients that start their servers themselves (Claude Desktop) run
 * the app with `--mcp` ([McpBridge]), which reaches this one.
 */
internal class DesktopMcpHost(private val app: DesktopApp) : McpHost {
    override val settings = McpSettingsStore(app.preferences(STORE))

    private val _status = MutableStateFlow<McpStatus>(McpStatus.Off)
    override val status: StateFlow<McpStatus> = _status.asStateFlow()

    private val _activity = MutableStateFlow<List<McpActivity>>(emptyList())
    override val activity: StateFlow<List<McpActivity>> = _activity.asStateFlow()

    private val _approval = MutableStateFlow<McpApproval?>(null)
    override val approval: StateFlow<McpApproval?> = _approval.asStateFlow()

    /** One question at a time: the others wait their turn. */
    private val asking = Mutex()

    private val tools = McpTools(
        app = app,
        settings = settings,
        isLocked = { app.appLock.locked.value },
        confirm = ::confirm,
        record = { entry -> _activity.update { (listOf(entry) + it).take(MAX_ACTIVITY) } },
    )
    private val protocol = McpProtocol(tools, app.appVersion)

    @Volatile
    private var cachedToken: String? = null

    private var server: McpHttpServer? = null

    /** Starts following the settings: the server runs while it's on (again on another port). */
    fun start() {
        app.appScope.launch(Dispatchers.IO) {
            settings.settings.map { it.enabled to it.port }.distinctUntilChanged().collect { (enabled, port) ->
                server?.stop()
                server = null
                _status.value = if (!enabled) {
                    McpStatus.Off
                } else {
                    try {
                        // Made now, so `--mcp` (which reads it) finds one.
                        token()
                        server = McpHttpServer(protocol, ::token, port)
                        McpStatus.Running(endpoint(port))
                    } catch (e: IOException) {
                        McpStatus.Failed(e.message ?: e.toString())
                    }
                }
            }
        }
    }

    override fun token(): String = cachedToken ?: McpToken.getOrCreate(DesktopPaths.dataDir).also { cachedToken = it }

    override fun newToken() {
        cachedToken = McpToken.replace(DesktopPaths.dataDir)
    }

    override fun connection() = McpConnection(endpoint(settings.current.port), McpBridge.command)

    override suspend fun claudeDesktopBundle(): String = withContext(Dispatchers.IO) {
        val bundle = ClaudeDesktopBundle.build(app.appVersion, McpBridge.command, tools.catalog(), runCatching { iconPng() }.getOrNull())
        val file = DesktopPaths.cacheDir.resolve(ClaudeDesktopBundle.FILE_NAME)
        file.parentFile.mkdirs()
        file.writeBytes(bundle)
        file.absolutePath
    }

    override suspend fun claudePlugin(): String? = withContext(Dispatchers.IO) {
        val launcher = McpBridge.command ?: return@withContext null
        val file = DesktopPaths.cacheDir.resolve(ClaudePlugin.FILE_NAME)
        file.parentFile.mkdirs()
        file.writeBytes(ClaudePlugin.build(app.appVersion, launcher))
        file.absolutePath
    }

    /** Estuary's mark (estuary.svg) as a PNG, for the extension's icon. */
    private fun iconPng(): ByteArray {
        val svg = checkNotNull(DesktopApp::class.java.getResourceAsStream("/estuary.svg")) { "estuary.svg missing" }.use { it.readBytes() }
        val dom = SVGDOM(Data.makeFromBytes(svg))
        dom.setContainerSize(ICON_SIZE.toFloat(), ICON_SIZE.toFloat())
        val surface = Surface.makeRasterN32Premul(ICON_SIZE, ICON_SIZE)
        dom.render(surface.canvas)
        return checkNotNull(surface.makeImageSnapshot().encodeToData(EncodedImageFormat.PNG)).bytes
    }

    /** Asks the user (the approval window, Main.kt); no answer in time is a no. */
    private suspend fun confirm(client: String?, action: McpAction, chat: String, text: String?): Boolean = asking.withLock {
        val answer = CompletableDeferred<Boolean>()
        _approval.value = McpApproval(client, action, chat, text) { answer.complete(it) }
        try {
            withTimeoutOrNull(APPROVAL_TIMEOUT_MS) { answer.await() } ?: false
        } finally {
            _approval.value = null
        }
    }

    companion object {
        /** The settings' store: per device (not in backups, see DesktopBackup). */
        const val STORE = "mcp"

        const val PATH = "/mcp"

        private const val MAX_ACTIVITY = 50
        private const val ICON_SIZE = 256
        private const val APPROVAL_TIMEOUT_MS = 120_000L

        fun endpoint(port: Int) = "http://127.0.0.1:$port$PATH"
    }
}

/**
 * The token MCP clients send: 32 random bytes, made when first asked for, kept in the data folder
 * (not in the settings, so not in backups). Windows: sealed with DPAPI for this Windows account,
 * as the store key; elsewhere readable by this user only. [McpBridge] reads it the same way.
 */
internal object McpToken {
    private const val FILE = "mcp-token"
    private const val SEALED_FILE = "mcp-token.dpapi"
    private const val PREFIX = "estuary_"

    fun read(dir: File): String? = runCatching {
        if (DesktopPaths.isWindows) {
            dir.resolve(SEALED_FILE).takeIf { it.isFile }
                ?.let { Crypt32Util.cryptUnprotectData(it.readBytes(), WinCrypt.CRYPTPROTECT_UI_FORBIDDEN).decodeToString() }
        } else {
            dir.resolve(FILE).takeIf { it.isFile }?.readText()?.trim()
        }
    }.getOrNull()?.takeIf { it.startsWith(PREFIX) }

    @Synchronized
    fun getOrCreate(dir: File): String = read(dir) ?: replace(dir)

    @Synchronized
    fun replace(dir: File): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val token = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        dir.mkdirs()
        val target = dir.resolve(if (DesktopPaths.isWindows) SEALED_FILE else FILE)
        val partial = File(target.path + ".partial")
        partial.delete()
        if (DesktopPaths.isWindows) {
            partial.writeBytes(Crypt32Util.cryptProtectData(token.toByteArray(), WinCrypt.CRYPTPROTECT_UI_FORBIDDEN))
        } else {
            // Made private before anything is written into it.
            Files.createFile(partial.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            partial.writeText(token)
        }
        Files.move(partial.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return token
    }
}

/**
 * The HTTP side of [McpProtocol] (MCP's Streamable HTTP, JSON answers only): POSTs to [DesktopMcpHost.PATH]
 * on 127.0.0.1:[port]. Refused: other hosts and web pages (the Host and Origin headers, against
 * DNS rebinding), and anyone without the token. Throws if the port can't be had.
 */
internal class McpHttpServer(private val protocol: McpProtocol, private val token: () -> String, port: Int) {
    private val executor: ExecutorService = Executors.newVirtualThreadPerTaskExecutor()
    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), port), BACKLOG)
    private val hosts = setOf("127.0.0.1:$port", "localhost:$port")
    private val origins = setOf("http://127.0.0.1:$port", "http://localhost:$port")

    init {
        server.createContext("/") { exchange -> handle(exchange) }
        server.executor = executor
        server.start()
    }

    fun stop() {
        server.stop(0)
        executor.shutdownNow()
    }

    private fun handle(exchange: HttpExchange) {
        try {
            val headers = exchange.requestHeaders
            when {
                exchange.requestURI.path != DesktopMcpHost.PATH -> send(exchange, 404)
                headers.getFirst("Host")?.lowercase() !in hosts -> send(exchange, 403)
                headers.getFirst("Origin")?.let { it.lowercase() !in origins } == true -> send(exchange, 403)
                !authorized(headers.getFirst("Authorization")) -> send(exchange, 401, mapOf("WWW-Authenticate" to "Bearer realm=\"Estuary\""))
                // No event stream to open (GET) and no sessions to end (DELETE).
                exchange.requestMethod != "POST" -> send(exchange, 405, mapOf("Allow" to "POST"))
                else -> {
                    val body = exchange.requestBody.readNBytes(MAX_BODY_BYTES + 1)
                    if (body.size > MAX_BODY_BYTES) return send(exchange, 413)
                    val reply = runBlocking { protocol.post(body.decodeToString()) { headers.getFirst(it) } }
                    reply.headers.forEach { (name, value) -> exchange.responseHeaders.set(name, value) }
                    if (reply.body == null) return send(exchange, reply.status)
                    val bytes = reply.body!!.toByteArray()
                    exchange.responseHeaders.set("Content-Type", "application/json")
                    exchange.sendResponseHeaders(reply.status, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
            }
        } catch (_: Exception) {
            // Nothing of the request (or its messages) is logged.
            val _ = runCatching { send(exchange, 500) }
        } finally {
            exchange.close()
        }
    }

    /** `Bearer <token>`, compared in constant time. */
    private fun authorized(header: String?): Boolean {
        val given = header?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim() ?: return false
        return MessageDigest.isEqual(given.toByteArray(), token().toByteArray())
    }

    private fun send(exchange: HttpExchange, status: Int, headers: Map<String, String> = emptyMap()) {
        headers.forEach { (name, value) -> exchange.responseHeaders.set(name, value) }
        exchange.sendResponseHeaders(status, -1)
    }

    private companion object {
        const val BACKLOG = 16
        const val MAX_BODY_BYTES = 1 shl 20
    }
}
