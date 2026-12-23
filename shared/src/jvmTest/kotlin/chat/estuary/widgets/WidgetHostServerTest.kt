package chat.estuary.widgets

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Socket
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** The loopback listener: the host page, and the browser bridge's sessions and their checks. */
class WidgetHostServerTest {
    private val port = URI(widgetParentUrl()).port
    private val origin = "http://127.0.0.1:$port"
    private val received = CopyOnWriteArrayList<String>()
    private val ended = CountDownLatch(1)
    private val listener = object : WidgetHostSession.Listener {
        override fun onMessage(session: WidgetHostSession, text: String) {
            received.add(text)
        }

        override fun onEnded(session: WidgetHostSession) = ended.countDown()
    }
    private val sessions = ArrayList<WidgetHostSession>()
    private val sockets = ArrayList<Socket>()
    private val timings = Triple(WidgetHostSession.heartbeatMs, WidgetHostSession.graceMs, WidgetHostSession.firstConnectionMs)

    @Before
    fun quick() {
        WidgetHostSession.heartbeatMs = 50
        WidgetHostSession.graceMs = 200
        WidgetHostSession.firstConnectionMs = 30_000
    }

    @After
    fun restore() {
        sessions.forEach { it.close() }
        sockets.forEach { it.close() }
        WidgetHostSession.heartbeatMs = timings.first
        WidgetHostSession.graceMs = timings.second
        WidgetHostSession.firstConnectionMs = timings.third
    }

    private fun open(): WidgetHostSession = WidgetHostServer.openSession(listener).also { sessions.add(it) }

    @Test
    fun servesOnlyTheHostPage() {
        assertTrue(widgetParentUrl().matches(Regex("""http://127\.0\.0\.1:\d+/widget/host\.html""")))
        val page = call("GET", "/widget/host.html", origin = null)
        assertEquals(200, page.status)
        assertEquals("text/html; charset=utf-8", page.header("Content-Type"))
        assertEquals("no-store", page.header("Cache-Control"))
        assertTrue(page.text().contains("window.estuaryReceive"))
        assertEquals(404, statusOf("GET", "/", origin = null))
        assertEquals(404, statusOf("GET", "/widget/other.html", origin = null))
        assertEquals(404, statusOf("POST", "/widget/host.html"))
    }

    @Test
    fun addressCarriesTheSecretInTheFragment() {
        val session = open()
        val address = session.address("https://example.org/w?a=b")
        assertTrue(address.startsWith(widgetParentUrl() + "#url=https%3A%2F%2Fexample.org%2Fw%3Fa%3Db&s="))
        assertEquals(session.secret, address.substringAfter("&s="))
        assertTrue(session.secret.matches(Regex("[A-Za-z0-9_-]{43}")))
        assertFalse(session.secret == open().secret)
    }

    @Test
    fun refusesWhatDoesNotComeFromThePage() {
        val secret = open().secret
        val send = "/widget/bridge/send"
        val body = """["x"]"""
        val wrong = (if (secret.first() == 'A') "B" else "A") + secret.drop(1)
        assertEquals(404, statusOf("POST", send, secret = wrong, body = body))
        assertEquals(404, statusOf("POST", send, secret = null, body = body))
        assertEquals(403, statusOf("POST", send, secret = secret, host = "localhost:$port", body = body))
        assertEquals(403, statusOf("POST", send, secret = secret, host = "127.0.0.1", body = body))
        assertEquals(403, statusOf("POST", send, secret = secret, origin = "https://evil.example", body = body))
        assertEquals(403, statusOf("POST", send, secret = secret, origin = "null", body = body))
        assertEquals(403, statusOf("POST", send, secret = secret, origin = null, body = body))
        assertEquals(403, statusOf("POST", send, secret = secret, fetchSite = "cross-site", body = body))
        assertEquals(403, statusOf("GET", send, secret = secret))
        assertEquals(403, statusOf("POST", "/widget/bridge/events", secret = secret, origin = "http://127.0.0.1:1"))
        assertEquals(400, statusOf("POST", send, secret = secret, body = """{"not":"a list"}"""))
        assertEquals(400, statusOf("POST", send, secret = secret, body = """[1]"""))
        assertTrue(received.isEmpty())
        assertEquals(204, statusOf("POST", send, secret = secret, fetchSite = "same-origin", body = body))
        assertEquals(listOf("x"), received)
    }

    @Test
    fun messagesGoBothWays() {
        val session = open()
        session.closedText = "Closed here."
        session.send("{\"api\":\"toWidget\"}")
        session.send("first line\nsecond line")
        val stream = call("POST", "/widget/bridge/events", secret = session.secret)
        assertEquals(200, stream.status)
        assertEquals("text/event-stream; charset=utf-8", stream.header("Content-Type"))
        assertEquals("hello" to "Closed here.", stream.nextEvent())
        // Held while there was no stream, then sent; data split over lines comes back whole.
        assertEquals("message" to """{"api":"toWidget"}""", stream.nextEvent())
        assertEquals("message" to "first line\nsecond line", stream.nextEvent())
        session.send("second")
        assertEquals("message" to "second", stream.nextEvent())

        val posted = """["estuary:ready","{\"api\":\"fromWidget\"}"]"""
        assertEquals(204, statusOf("POST", "/widget/bridge/send", secret = session.secret, body = posted))
        assertEquals(listOf("estuary:ready", """{"api":"fromWidget"}"""), received)

        assertTrue(session.reload())
        assertEquals("reload" to "", stream.nextEvent())

        session.close()
        assertEquals("closed" to "Closed here.", stream.nextEvent())
        assertEquals(404, statusOf("POST", "/widget/bridge/send", secret = session.secret, body = """["late"]"""))
        assertEquals(404, statusOf("POST", "/widget/bridge/events", secret = session.secret))
        assertFalse(session.reload())
    }

    @Test
    fun aPageStartingOverRestartsTheWidget() {
        val opened = CopyOnWriteArrayList<String>()
        val fromWidget = CopyOnWriteArrayList<String>()
        val restarts = AtomicInteger()
        val bridge = object : WidgetBridge {
            override fun fromWidget(message: String) {
                fromWidget.add(message)
            }

            override val toWidget: Flow<String> = emptyFlow()

            override fun restarted() {
                restarts.incrementAndGet()
            }
        }
        val page = BrowserWidgetPage("https://widget.example.org/", bridge) { opened.add(it) }
        try {
            val secret = opened.single().substringAfter("&s=")
            val first = """["estuary:ready","{\"api\":\"fromWidget\"}"]"""
            assertEquals(204, statusOf("POST", "/widget/bridge/send", secret = secret, body = first))
            assertEquals(0, restarts.get())
            // Reloaded in the browser: the widget starts over, and so must the core's side.
            assertEquals(204, statusOf("POST", "/widget/bridge/send", secret = secret, body = """["estuary:ready"]"""))
            assertEquals(1, restarts.get())
            assertEquals(listOf("""{"api":"fromWidget"}"""), fromWidget)
        } finally {
            page.close()
        }
    }

    @Test
    fun aNewerStreamTakesOver() {
        val session = open()
        session.replacedText = "Elsewhere."
        val first = call("POST", "/widget/bridge/events", secret = session.secret)
        assertEquals("hello", first.nextEvent().first)
        val second = call("POST", "/widget/bridge/events", secret = session.secret)
        assertEquals("hello", second.nextEvent().first)
        assertEquals("replaced" to "Elsewhere.", first.nextEvent())
        session.send("to the newer one")
        assertEquals("message" to "to the newer one", second.nextEvent())
    }

    @Test
    fun aReloadComesBackWithinTheGracePeriod() {
        val session = open()
        val first = call("POST", "/widget/bridge/events", secret = session.secret)
        assertEquals("hello", first.nextEvent().first)
        assertEquals(204, statusOf("POST", "/widget/bridge/bye", secret = session.secret))
        first.waitForEnd()
        session.send("while away")
        val again = call("POST", "/widget/bridge/events", secret = session.secret)
        assertEquals("hello", again.nextEvent().first)
        assertEquals("message" to "while away", again.nextEvent())
        assertFalse(ended.await(WidgetHostSession.graceMs + 100, TimeUnit.MILLISECONDS))
        assertFalse(session.ended)
    }

    @Test
    fun endsWhenThePageStaysAway() {
        val session = open()
        val stream = call("POST", "/widget/bridge/events", secret = session.secret)
        assertEquals("hello", stream.nextEvent().first)
        stream.socket.close()
        // Noticed at the next heartbeat (a write that fails), then the grace period runs out.
        assertTrue(ended.await(5, TimeUnit.SECONDS))
        assertTrue(session.ended)
        assertEquals(404, statusOf("POST", "/widget/bridge/send", secret = session.secret, body = """["late"]"""))
    }

    private class Response(val status: Int, private val headers: Map<String, String>, private val body: InputStream, val socket: Socket) {
        fun header(name: String): String? = headers[name.lowercase()]

        fun text(): String = body.readBytes().decodeToString().also { socket.close() }

        /** The next server-sent event (comments, the heartbeat, skipped) as its name and data. */
        fun nextEvent(): Pair<String, String> {
            while (true) {
                var name = "message"
                val data = ArrayList<String>()
                while (true) {
                    val line = readLine(body) ?: error("the stream ended")
                    if (line.isEmpty()) break
                    if (line.startsWith("event: ")) name = line.removePrefix("event: ")
                    if (line.startsWith("data: ")) data.add(line.removePrefix("data: "))
                }
                if (data.isNotEmpty()) return name to data.joinToString("\n")
            }
        }

        fun waitForEnd() {
            do {
                val byte = body.read()
            } while (byte >= 0)
        }
    }

    private fun call(
        method: String,
        path: String,
        secret: String? = null,
        host: String = "127.0.0.1:$port",
        origin: String? = this.origin,
        fetchSite: String? = null,
        body: String = "",
    ): Response {
        val socket = Socket("127.0.0.1", port).also { sockets.add(it) }
        socket.soTimeout = 5_000
        val bytes = body.toByteArray()
        val head = buildString {
            append("$method $path HTTP/1.1\r\nHost: $host\r\n")
            origin?.let { append("Origin: $it\r\n") }
            secret?.let { append("${WidgetHostServer.SECRET_HEADER}: $it\r\n") }
            fetchSite?.let { append("Sec-Fetch-Site: $it\r\n") }
            if (method == "POST") append("Content-Type: application/json\r\nContent-Length: ${bytes.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        val out = socket.getOutputStream()
        out.write(head.toByteArray() + bytes)
        out.flush()
        val input = BufferedInputStream(socket.getInputStream())
        val status = readLine(input)!!.split(' ')[1].toInt()
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input)!!
            if (line.isEmpty()) break
            headers[line.substringBefore(':').trim().lowercase()] = line.substringAfter(':').trim()
        }
        val content = if (headers["transfer-encoding"].equals("chunked", ignoreCase = true)) Chunked(input) else input
        return Response(status, headers, content, socket)
    }

    private fun statusOf(
        method: String,
        path: String,
        secret: String? = null,
        host: String = "127.0.0.1:$port",
        origin: String? = this.origin,
        fetchSite: String? = null,
        body: String = "",
    ): Int = call(method, path, secret, host, origin, fetchSite, body).let { response ->
        response.socket.close()
        response.status
    }

    /** HTTP/1.1's chunked body, decoded. */
    private class Chunked(private val input: InputStream) : InputStream() {
        private var left = 0
        private var done = false

        override fun read(): Int {
            if (done) return -1
            if (left == 0) {
                val size = readLine(input)?.substringBefore(';')?.trim()?.toInt(16) ?: return -1
                if (size == 0) {
                    done = true
                    return -1
                }
                left = size
            }
            val byte = input.read()
            left--
            if (left == 0) {
                val _ = readLine(input) // the chunk's CRLF
            }
            return byte
        }
    }

    private companion object {
        /** A line without its CR LF (or LF); null at the end. */
        fun readLine(input: InputStream): String? {
            val line = ByteArrayOutputStream()
            while (true) {
                val byte = input.read()
                if (byte < 0) return if (line.size() == 0) null else line.toString(Charsets.UTF_8)
                if (byte == '\n'.code) return line.toString(Charsets.UTF_8).removeSuffix("\r")
                line.write(byte)
            }
        }
    }
}
