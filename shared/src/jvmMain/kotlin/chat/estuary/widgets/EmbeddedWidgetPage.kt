package chat.estuary.widgets

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import chat.estuary.app.LocalApp
import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.awt.Toolkit
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * The window a composable is in, for laying a web view over it: provided by each of the desktop
 * app's windows (Main.kt, ChatWindow.kt).
 */
val LocalWidgetWindow = staticCompositionLocalOf<ComposeWindow?> { null }

/**
 * Where the app's web views run (rust/crates/webview): every call only passes the work on and
 * returns; what the views say comes back through [NativeWebViews.tell].
 */
internal interface WebViewHost {
    fun create(id: Long, parent: Long, url: String, host: String, secret: String, dataDir: String, x: Int, y: Int, width: Int, height: Int, visible: Boolean)

    fun bounds(id: Long, x: Int, y: Int, width: Int, height: Int)

    fun visible(id: Long, visible: Boolean)

    fun eval(id: Long, script: String)

    fun reload(id: Long)

    fun destroy(id: Long)
}

/** macOS: estuary_webview in the app's process, through JNA (views run on the main thread). */
@Suppress("FunctionName")
internal interface WebViewLibrary : Library {
    fun interface Events : Callback {
        fun invoke(id: Long, kind: Int, text: String?)
    }

    fun estuary_webview_start(events: Events): Int

    fun estuary_webview_create(id: Long, parent: Long, url: String, host: String, secret: String, dataDir: String, x: Int, y: Int, width: Int, height: Int)

    fun estuary_webview_bounds(id: Long, x: Int, y: Int, width: Int, height: Int)

    fun estuary_webview_visible(id: Long, visible: Int)

    fun estuary_webview_eval(id: Long, script: String)

    fun estuary_webview_reload(id: Long)

    fun estuary_webview_destroy(id: Long)
}

private class LibraryWebViewHost(private val library: WebViewLibrary) : WebViewHost {
    override fun create(id: Long, parent: Long, url: String, host: String, secret: String, dataDir: String, x: Int, y: Int, width: Int, height: Int, visible: Boolean) {
        library.estuary_webview_create(id, parent, url, host, secret, dataDir, x, y, width, height)
        if (!visible) library.estuary_webview_visible(id, 0)
    }

    override fun bounds(id: Long, x: Int, y: Int, width: Int, height: Int) = library.estuary_webview_bounds(id, x, y, width, height)

    override fun visible(id: Long, visible: Boolean) = library.estuary_webview_visible(id, if (visible) 1 else 0)

    override fun eval(id: Long, script: String) = library.estuary_webview_eval(id, script)

    override fun reload(id: Long) = library.estuary_webview_reload(id)

    override fun destroy(id: Long) = library.estuary_webview_destroy(id)
}

/**
 * Windows and Linux: the helper program estuary-webview-host, which puts its views in the app's
 * window from its own process (see rust/crates/webview/src/main.rs for the protocol: a JSON object
 * a line each way). Commands go out on a thread of their own, so a busy helper never holds up the
 * app. What the views say goes to [onEvent] (view id, kind, text); when the helper ends (or can't
 * run views here), [onGone].
 */
internal class HelperWebViewHost(
    private val process: Process,
    private val onEvent: (Long, Int, String) -> Unit,
    private val onGone: () -> Unit,
) : WebViewHost {
    private val commands = LinkedBlockingQueue<String>()

    init {
        thread(name = "webview-commands", isDaemon = true) {
            try {
                process.outputStream.bufferedWriter(Charsets.UTF_8).use { out ->
                    while (true) {
                        out.write(commands.take())
                        out.newLine()
                        if (commands.isEmpty()) out.flush()
                    }
                }
            } catch (_: Exception) {
                // The helper is gone (the events' thread says so) or the app is quitting.
            }
        }
        thread(name = "webview-events", isDaemon = true) {
            try {
                process.inputStream.bufferedReader(Charsets.UTF_8).forEachLine(::read)
            } catch (_: Exception) {
                // Its output closed: it's gone.
            }
            onGone()
        }
    }

    private fun read(line: String) {
        val event = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return
        val id = event["id"]?.jsonPrimitive?.longOrNull ?: return
        fun text(key: String) = event[key]?.jsonPrimitive?.contentOrNull.orEmpty()
        when (event["event"]?.jsonPrimitive?.contentOrNull) {
            "message" -> onEvent(id, NativeWebViews.MESSAGE, text("text"))
            "open" -> onEvent(id, NativeWebViews.OPEN, text("url"))
            "failed" -> onEvent(id, NativeWebViews.FAILED, text("reason"))
        }
    }

    private fun send(op: String, id: Long, fields: Map<String, JsonElement> = emptyMap()) {
        commands.put(JsonObject(mapOf("op" to JsonPrimitive(op), "id" to JsonPrimitive(id)) + fields).toString())
    }

    override fun create(id: Long, parent: Long, url: String, host: String, secret: String, dataDir: String, x: Int, y: Int, width: Int, height: Int, visible: Boolean) =
        send(
            "create",
            id,
            mapOf(
                "parent" to JsonPrimitive(parent),
                "url" to JsonPrimitive(url),
                "host" to JsonPrimitive(host),
                "secret" to JsonPrimitive(secret),
                "data_dir" to JsonPrimitive(dataDir),
                "visible" to JsonPrimitive(visible),
            ) + place(x, y, width, height),
        )

    override fun bounds(id: Long, x: Int, y: Int, width: Int, height: Int) = send("bounds", id, place(x, y, width, height))

    override fun visible(id: Long, visible: Boolean) = send("visible", id, mapOf("visible" to JsonPrimitive(visible)))

    override fun eval(id: Long, script: String) = send("eval", id, mapOf("script" to JsonPrimitive(script)))

    override fun reload(id: Long) = send("reload", id)

    override fun destroy(id: Long) = send("destroy", id)

    private fun place(x: Int, y: Int, width: Int, height: Int): Map<String, JsonElement> = mapOf(
        "x" to JsonPrimitive(x),
        "y" to JsonPrimitive(y),
        "width" to JsonPrimitive(width.coerceAtLeast(1)),
        "height" to JsonPrimitive(height.coerceAtLeast(1)),
    )

    companion object {
        val fileName = if (isWindows()) "estuary-webview-host.exe" else "estuary-webview-host"

        /** Next to the core (Main.kt points JNA there; a run from Gradle lists its build folders). */
        fun find(): File? = (System.getProperty("jna.library.path").orEmpty().split(File.pathSeparator) + listOfNotNull(System.getProperty("compose.application.resources.dir")))
            .filter { it.isNotBlank() }
            .map { File(it, fileName) }
            .firstOrNull { it.isFile }
            ?.takeIf { it.canExecute() || it.setExecutable(true) }

        fun start(file: File, onEvent: (Long, Int, String) -> Unit, onGone: () -> Unit): HelperWebViewHost? = try {
            // Its errors (never a message's contents) go where the app's own do.
            HelperWebViewHost(ProcessBuilder(file.path).redirectError(ProcessBuilder.Redirect.INHERIT).start(), onEvent, onGone)
        } catch (_: Exception) {
            null
        }
    }
}

private fun isWindows() = System.getProperty("os.name").orEmpty().startsWith("Windows")

/**
 * The app's web views, set up on first use: `null` where they can't run here (the helper or the
 * library missing, or a window system it can't place views in), and extensions open in the
 * browser instead.
 */
internal object NativeWebViews {
    const val MESSAGE = 1
    const val OPEN = 2
    const val FAILED = 3

    private val ids = AtomicLong()
    private val pages = ConcurrentHashMap<Long, EmbeddedWidgetPage>()

    /** Set once a view couldn't be made, or the helper ended: the rest open in the browser too. */
    @Volatile
    var broken = false

    private val os = System.getProperty("os.name").orEmpty().lowercase()

    // Held here: JNA calls it from the main thread for as long as the library is loaded.
    private val events = WebViewLibrary.Events { id, kind, text -> tell(id, kind, text.orEmpty()) }

    val host: WebViewHost? by lazy {
        when {
            os.contains("mac") -> try {
                val library = Native.load("estuary_webview", WebViewLibrary::class.java, mapOf(Library.OPTION_STRING_ENCODING to "UTF-8"))
                library.takeIf { it.estuary_webview_start(events) == 0 }?.let(::LibraryWebViewHost)
            } catch (_: Throwable) {
                // UnsatisfiedLinkError: no library.
                null
            }
            // Java's own Wayland windows (an opt-in toolkit) can't have views placed in them.
            os.contains("linux") && Toolkit.getDefaultToolkit().javaClass.name != "sun.awt.X11.XToolkit" -> null
            else -> HelperWebViewHost.find()?.let { file -> HelperWebViewHost.start(file, ::tell, ::helperGone) }
        }
    }

    val available: Boolean get() = !broken && host != null

    /** What a view says, from whichever thread hears it. */
    fun tell(id: Long, kind: Int, text: String) {
        pages[id]?.onNative(kind, text)
    }

    /** The helper ended (or couldn't run its views here): the open ones carry on in the browser. */
    private fun helperGone() {
        broken = true
        pages.values.forEach { it.onNative(FAILED, "") }
    }

    fun register(page: EmbeddedWidgetPage): Long = ids.incrementAndGet().also { pages[it] = page }

    fun unregister(id: Long) {
        pages.remove(id)
    }

    /** The system's handle for [window], as the views want it. */
    fun handleOf(window: ComposeWindow): Long =
        // Windows: the HWND; macOS: the NSWindow; Linux: the X11 window (Compose's handle there is
        // the X display).
        if (os.contains("linux")) Native.getWindowID(window) else window.windowHandle
}

private const val READY = "estuary:ready"

/**
 * A widget's page in the system's own web view, laid over the part of the window where [Show]
 * is (one place at a time; moving it only moves the view, nothing reloads). It hides while
 * nothing shows it, or while something of the app's covers it ([NativeOverlays]). Where the
 * view can't be made, the page carries on in the browser ([BrowserWidgetPage]).
 */
internal class EmbeddedWidgetPage(
    private val url: String,
    private val bridge: WidgetBridge,
    private val openInBrowser: (String) -> Unit,
    /** In an extension's dialog: over the other pages, not hidden by its own dialog. */
    private val inDialog: Boolean = false,
) : WidgetPage {
    private val host = checkNotNull(NativeWebViews.host)
    private val id = NativeWebViews.register(this)
    private val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // All on the UI thread (the scope's).
    private var created = false
    private var ready = false
    private val held = ArrayDeque<String>()
    private var bounds: Rect? = null
    private var shown = false
    private var closed = false

    /** Which [Show] places the view: the newest. */
    private var placer = 0

    /** The browser page it carries on in, if the view couldn't be made. */
    private var fallback by mutableStateOf<WidgetPage?>(null)
    private val forwarding: Job = scope.launch {
        bridge.toWidget.collect { text -> if (ready) send(text) else held.addLast(text) }
    }

    fun onNative(kind: Int, text: String) {
        scope.launch {
            if (closed) return@launch
            when (kind) {
                NativeWebViews.MESSAGE -> if (text == READY) {
                    // Started over (reloaded) after it had begun: a fresh session.
                    if (ready) bridge.restarted()
                    ready = true
                    while (held.isNotEmpty()) send(held.removeFirst())
                } else {
                    bridge.fromWidget(text)
                }
                NativeWebViews.OPEN -> openInBrowser(text)
                NativeWebViews.FAILED -> fallBack()
            }
        }
    }

    private fun send(text: String) {
        host.eval(id, "window.estuaryReceive && window.estuaryReceive(${JsonPrimitive(text)})")
    }

    /**
     * The view couldn't be made, or the helper ended: the same widget, in the browser. Before the
     * widget began, what's waiting for it goes with it; after, it starts over with a fresh session.
     */
    private fun fallBack() {
        if (fallback != null) return
        NativeWebViews.broken = true
        forwarding.cancel()
        val waiting = held.toList()
        held.clear()
        if (ready) {
            bridge.restarted()
            fallback = BrowserWidgetPage(url, bridge, openInBrowser)
            return
        }
        val replaying = object : WidgetBridge {
            override fun fromWidget(message: String) = bridge.fromWidget(message)
            override val toWidget: Flow<String> = flow {
                waiting.forEach { emit(it) }
                bridge.toWidget.collect { emit(it) }
            }
            override fun restarted() = bridge.restarted()
        }
        fallback = BrowserWidgetPage(url, replaying, openInBrowser)
    }

    private fun place(window: ComposeWindow, rect: Rect, dataDir: String) {
        if (closed || rect.width < 1f || rect.height < 1f) return
        if (rect == bounds && created) return
        bounds = rect
        val x = rect.left.roundToInt()
        val y = rect.top.roundToInt()
        val width = rect.width.roundToInt()
        val height = rect.height.roundToInt()
        if (!created) {
            created = true
            // Shown from the start unless something covers it: WebView2 made hidden, then shown
            // without a resize, could stay blank (the side pane's first open).
            shown = !NativeOverlays.covers(inDialog)
            val address = widgetHostAddress(url) + "&s=" + secret
            host.create(id, NativeWebViews.handleOf(window), address, widgetParentUrl(), secret, dataDir, x, y, width, height, shown)
        } else {
            host.bounds(id, x, y, width, height)
        }
    }

    private fun setShown(visible: Boolean) {
        if (shown == visible) return
        shown = visible
        if (created && !closed) host.visible(id, visible)
    }

    @Composable
    override fun Show(modifier: Modifier) {
        fallback?.let { browser ->
            browser.Show(modifier)
            return
        }
        val window = LocalWidgetWindow.current
        val dataDir = LocalApp.current.platform.dataDir("webview")
        val token = remember { ++placer }
        val covered = NativeOverlays.covers(inDialog)
        Box(
            modifier
                .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                .onGloballyPositioned { coordinates ->
                    if (window != null && token == placer) place(window, coordinates.boundsInWindow(), dataDir)
                },
        )
        LaunchedEffect(covered, token) {
            if (token == placer) setShown(!covered)
        }
        DisposableEffect(token) {
            onDispose {
                // Another place may already have it; only the last one hides it.
                if (token == placer) setShown(false)
            }
        }
    }

    override fun reload() {
        fallback?.reload() ?: run { if (created && !closed) host.reload(id) }
    }

    override fun close() {
        if (closed) return
        closed = true
        fallback?.close()
        NativeWebViews.unregister(id)
        if (created) host.destroy(id)
        scope.cancel()
    }
}
