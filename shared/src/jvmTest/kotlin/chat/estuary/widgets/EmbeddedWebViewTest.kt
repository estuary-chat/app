package chat.estuary.widgets

import com.sun.jna.Native
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.URI
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.swing.JFrame
import javax.swing.SwingUtilities

/**
 * The desktop web view end to end, on this computer (Windows, Linux): the helper program
 * (rust/crates/webview, built by :bindings:cargoWebViewBuild) lays a view over a window of the
 * test's, loads the real host page from WidgetHostServer with a test widget from a second loopback
 * origin, and messages go both ways. It opens a small window for a few seconds, so it runs only
 * when asked: ESTUARY_WEBVIEW_TEST=1.
 */
class EmbeddedWebViewTest {

    @Test
    fun messagesGoBothWays() {
        assumeTrue(System.getenv("ESTUARY_WEBVIEW_TEST") == "1")
        val helper = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "bindings/build/rust/webview/${HelperWebViewHost.fileName}") }
            .firstOrNull { it.isFile }
        assumeTrue("build :bindings:cargoWebViewBuild first", helper != null)

        // The widget: answers the app's message with what it got, after saying hello.
        val widget = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/widget") { exchange ->
                val page = """
                    <!DOCTYPE html><html><body><script>
                    // Not "parent": a global of that name would replace window.parent.
                    var parentUrl = new URLSearchParams(location.search).get("parentUrl");
                    var origin = new URL(parentUrl).origin;
                    window.addEventListener("message", function (event) {
                      if (event.origin !== origin) return;
                      window.parent.postMessage({ api: "fromWidget", action: "echo", requestId: "2", widgetId: "w", data: event.data }, origin);
                    });
                    window.parent.postMessage({ api: "fromWidget", action: "hello", requestId: "1", widgetId: "w", data: {} }, origin);
                    </script></body></html>
                """.trimIndent().toByteArray()
                exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                exchange.sendResponseHeaders(200, page.size.toLong())
                exchange.responseBody.use { it.write(page) }
            }
            start()
        }
        val received = LinkedBlockingQueue<Pair<Int, String>>()
        // What the helper says went wrong, for the failure message.
        val errors = File.createTempFile("estuary-webview-test", ".log")
        val process = ProcessBuilder(helper!!.path).redirectError(errors).start()
        val host = HelperWebViewHost(process, { _, kind, text -> received.add(kind to text) }) { received.add(0 to "gone") }

        val frame = arrayOfNulls<JFrame>(1)
        SwingUtilities.invokeAndWait {
            frame[0] = JFrame("Estuary web view test").apply {
                setSize(480, 360)
                isVisible = true
            }
        }
        val dataDir = Files.createTempDirectory("estuary-webview-test").toFile()
        try {
            val hostPage = WidgetHostServer.address
            val served = URI(hostPage).toURL().openStream().use { it.readBytes() }.decodeToString()
            assertTrue("the host page isn't served", served.contains("estuaryReceive"))
            val widgetUrl = "http://127.0.0.1:${widget.address.port}/widget?parentUrl=" + encodeUriComponent(hostPage)
            val secret = "0123456789abcdef"
            host.create(
                7,
                Native.getWindowID(frame[0]!!),
                widgetHostAddress(widgetUrl) + "&s=" + secret,
                hostPage,
                secret,
                dataDir.absolutePath,
                0, 0, 400, 300,
                true,
            )
            fun next(what: String): Pair<Int, String> = received.poll(30, TimeUnit.SECONDS)
                ?: error("no $what from the web view; the helper said: " + errors.readText().ifBlank { "nothing" })
            assertEquals(1 to "estuary:ready", next("ready"))
            val hello = next("hello")
            assertEquals(1, hello.first)
            assertTrue(hello.second, hello.second.contains("\"action\":\"hello\""))
            host.eval(7, "window.estuaryReceive(${kotlinx.serialization.json.JsonPrimitive("{\"ping\":42}")})")
            val echo = next("echo")
            assertTrue(echo.second, echo.second.contains("\"action\":\"echo\"") && echo.second.contains("\"ping\":42"))
            host.destroy(7)
        } finally {
            process.outputStream.close()
            SwingUtilities.invokeAndWait { frame[0]?.dispose() }
            errors.delete()
            widget.stop(0)
            dataDir.deleteRecursively()
        }
    }
}
