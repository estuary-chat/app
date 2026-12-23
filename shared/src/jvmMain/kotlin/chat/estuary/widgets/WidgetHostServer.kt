package chat.estuary.widgets

import chat.estuary.resources.Res
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService

/**
 * The widgets' host page (composeResources/files/widget/host.html) from a real http origin,
 * `http://127.0.0.1:<port>`: widgets check that the messages they get come from the origin of
 * their `parentUrl`, so the page can't be a file or a data: address. One listener per process, on
 * a free loopback port (only this computer can reach it), started the first time it's asked for.
 *
 * It also carries the bridge for a host page open in the system browser ([WidgetHostSession]),
 * where the page has no native call into the app: the page reads its messages from an event
 * stream (`text/event-stream`) and posts its own. Each session has a random secret, which only
 * the page has (in its fragment, never sent in an address) and which comes in a header; requests
 * must also come from the page itself (`Host`, `Origin`), so neither another site in the browser
 * nor a page that guessed the port can use a session.
 */
internal object WidgetHostServer {
    private const val HOST = "127.0.0.1"
    private const val PAGE = "/widget/host.html"
    private const val EVENTS = "/widget/bridge/events"
    private const val SEND = "/widget/bridge/send"
    private const val BYE = "/widget/bridge/bye"

    /** The header a session's secret comes in. */
    const val SECRET_HEADER = "X-Estuary-Session"

    // The widget API can carry files (uploads), as base64 in a message.
    private const val MAX_BODY = 64 * 1024 * 1024

    private class Listening(val server: HttpServer, val port: Int)

    private val listening: Listening by lazy { start() }

    /** The host page's address, without a fragment. */
    val address: String get() = "http://$HOST:${listening.port}$PAGE"

    /** The host page's origin, the only one the bridge takes requests from. */
    val origin: String get() = "http://$HOST:${listening.port}"

    // Read on the listener's thread the first time the page is asked for, not on the caller's.
    private val page: ByteArray by lazy { runBlocking { Res.readBytes("files/widget/host.html") } }

    /** Open sessions by the SHA-256 of their secret, so looking one up reveals nothing about it. */
    private val sessions = ConcurrentHashMap<String, WidgetHostSession>()
    private val random = SecureRandom()

    /** Grace periods and heartbeats: one daemon thread for all sessions. */
    internal val timer: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "widget bridge timer").apply { isDaemon = true }
    }

    /** A new session for one host page in the browser; [listener] hears what the page posts. */
    fun openSession(listener: WidgetHostSession.Listener): WidgetHostSession {
        val bytes = ByteArray(32).also(random::nextBytes)
        val secret = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val session = WidgetHostSession(secret, listener)
        sessions[key(secret)] = session
        session.armFirstConnection()
        return session
    }

    internal fun forget(session: WidgetHostSession) {
        sessions.remove(key(session.secret), session)
    }

    private fun key(secret: String): String =
        MessageDigest.getInstance("SHA-256").digest(secret.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun start(): Listening {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName(HOST), 0), 0)
        val port = server.address.port
        server.createContext("/") { exchange ->
            try {
                when (exchange.requestURI.path) {
                    PAGE -> servePage(exchange)
                    EVENTS, SEND, BYE -> serveBridge(exchange, port)
                    else -> exchange.status(404)
                }
            } catch (_: IOException) {
                // The browser went away mid-answer.
            } finally {
                exchange.close()
            }
        }
        // Event streams stay open, each on a thread of its own; daemons, like the listener's
        // own thread (which takes after the thread that starts it), so they never keep the app
        // (or a test) from ending.
        server.executor = Executors.newCachedThreadPool { task -> Thread(task, "widget host").apply { isDaemon = true } }
        val starter = Thread({ server.start() }, "widget host start").apply { isDaemon = true }
        starter.start()
        starter.join()
        return Listening(server, port)
    }

    private fun servePage(exchange: HttpExchange) {
        val method = exchange.requestMethod
        if (method != "GET" && method != "HEAD") return exchange.status(404)
        exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
        exchange.responseHeaders.add("Cache-Control", "no-store")
        if (method == "GET") {
            exchange.sendResponseHeaders(200, page.size.toLong())
            exchange.responseBody.write(page)
        } else {
            exchange.sendResponseHeaders(200, -1)
        }
    }

    private fun serveBridge(exchange: HttpExchange, port: Int) {
        val headers = exchange.requestHeaders
        // The page's own requests only: POST from its origin to its address. A site elsewhere in
        // the browser can't set the secret's header without asking first (CORS), and is refused.
        val fromPage = exchange.requestMethod == "POST" &&
            headers.getFirst("Host") == "$HOST:$port" &&
            headers.getFirst("Origin") == "http://$HOST:$port" &&
            headers.getFirst("Sec-Fetch-Site").let { it == null || it == "same-origin" }
        if (!fromPage) return exchange.status(403)
        val session = headers.getFirst(SECRET_HEADER)?.let(::find) ?: return exchange.status(404)
        exchange.responseHeaders.add("Cache-Control", "no-store")
        exchange.responseHeaders.add("X-Content-Type-Options", "nosniff")
        when (exchange.requestURI.path) {
            EVENTS -> session.stream(exchange)
            SEND -> {
                val messages = readMessages(exchange) ?: return exchange.status(400)
                if (!session.receive(messages)) return exchange.status(404)
                exchange.status(204)
            }
            BYE -> {
                session.leaving()
                exchange.status(204)
            }
        }
    }

    /** The open session [secret] belongs to, compared in constant time. */
    private fun find(secret: String): WidgetHostSession? {
        val session = sessions[key(secret)] ?: return null
        return session.takeIf { MessageDigest.isEqual(it.secret.toByteArray(), secret.toByteArray()) }
    }

    /** The page's messages: a JSON array of strings, in the order it posted them. */
    private fun readMessages(exchange: HttpExchange): List<String>? {
        val body = exchange.requestBody.readNBytes(MAX_BODY + 1)
        if (body.size > MAX_BODY) return null
        val array = runCatching { Json.parseToJsonElement(body.decodeToString()) }.getOrNull() as? JsonArray ?: return null
        return array.map { (it as? JsonPrimitive)?.takeIf { item -> item.isString }?.content ?: return null }
    }

    private fun HttpExchange.status(code: Int) {
        sendResponseHeaders(code, -1)
    }
}
