package chat.estuary.widgets

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import chat.estuary.resources.Res
import chat.estuary.resources.widget_browser_closed
import chat.estuary.resources.widget_browser_open_again
import chat.estuary.resources.widget_browser_opened
import chat.estuary.resources.widget_browser_page_closed
import chat.estuary.resources.widget_browser_page_replaced
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

/**
 * A widget's page in the system browser: the desktop's way to show a widget where the app
 * has no web view of its own. The host page opens from the app's loopback listener with a
 * session of its own ([WidgetHostSession]) and talks to the app through it; in the app, [Show]
 * is a card saying where it is, with a way to open it again.
 *
 * - Messages for the widget wait until the page says it has started ("estuary:ready").
 * - Closed in the browser, it can be opened again: in the same session while that's still
 *   waiting for the page to come back, else in a new one (the page starts afresh). Either way,
 *   and after a reload, the widget starts over, so the core's side does too
 *   ([WidgetBridge.restarted]).
 * - [close] ends the session; the page, if it's still open, says so.
 *
 * [openInBrowser] opens an address in the system browser (the app's way of opening links).
 */
internal class BrowserWidgetPage(
    private val url: String,
    private val bridge: WidgetBridge,
    private val openInBrowser: (String) -> Unit,
) : WidgetPage {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()
    private var session: WidgetHostSession? = null
    private var ready = false

    /** Whether the widget has begun (the page said it started, once). */
    private var started = false
    private val held = ArrayDeque<String>()
    private var closed = false

    /** What the page says when closed or replaced, in the app's language once read. */
    private var pageTexts: Pair<String, String>? = null

    /** False once the page has been closed in the browser (or never came). */
    private var inBrowser by mutableStateOf(true)

    private val listener = object : WidgetHostSession.Listener {
        override fun onMessage(session: WidgetHostSession, text: String) {
            if (text == READY) {
                val again = synchronized(lock) {
                    if (session !== this@BrowserWidgetPage.session) return
                    val again = started
                    started = true
                    ready = true
                    // Started over (reloaded, or opened again) after it had begun: what the old
                    // session sent is for nobody now, and a fresh session comes.
                    if (again) held.clear() else while (held.isNotEmpty()) session.send(held.removeFirst())
                    again
                }
                if (again) bridge.restarted()
            } else if (synchronized(lock) { session === this@BrowserWidgetPage.session }) {
                bridge.fromWidget(text)
            }
        }

        override fun onEnded(session: WidgetHostSession) {
            synchronized(lock) {
                if (session !== this@BrowserWidgetPage.session) return
                ready = false
            }
            inBrowser = false
        }
    }

    init {
        scope.launch {
            val texts = getString(Res.string.widget_browser_page_closed) to getString(Res.string.widget_browser_page_replaced)
            synchronized(lock) {
                pageTexts = texts
                session?.let { applyTexts(it, texts) }
            }
        }
        scope.launch {
            bridge.toWidget.collect { text ->
                synchronized(lock) {
                    val current = session
                    if (ready && current != null) {
                        current.send(text)
                    } else {
                        // A page that's gone for good starts afresh, so only so much is kept for it.
                        if (held.size >= MAX_HELD) {
                            val _ = held.removeFirst()
                        }
                        held.addLast(text)
                    }
                }
            }
        }
        openAgain()
    }

    @Composable
    override fun Show(modifier: Modifier) {
        val site = remember(url) { widgetDomain(url) ?: url }
        val title = if (inBrowser) Res.string.widget_browser_opened else Res.string.widget_browser_closed
        Box(modifier, contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                Text(stringResource(title), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                Spacer(Modifier.height(4.dp))
                Text(
                    site,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(16.dp))
                FilledTonalButton(onClick = ::openAgain) { Text(stringResource(Res.string.widget_browser_open_again)) }
            }
        }
    }

    /** The page loads again in the browser; opened again if it's no longer there. */
    override fun reload() {
        val current = synchronized(lock) { session?.takeUnless { it.ended } }
        if (current?.reload() != true) openAgain()
    }

    override fun close() {
        val current = synchronized(lock) {
            closed = true
            ready = false
            held.clear()
            session.also { session = null }
        }
        scope.cancel()
        current?.close()
    }

    /** Opens the page in the browser: in the current session if it's still open, else a new one. */
    private fun openAgain() {
        val address = synchronized(lock) {
            if (closed) return
            val current = session?.takeUnless { it.ended } ?: WidgetHostServer.openSession(listener).also { fresh ->
                pageTexts?.let { applyTexts(fresh, it) }
                session = fresh
                // A new page: what the app sends waits for it to start.
                ready = false
            }
            current.address(url)
        }
        inBrowser = true
        openInBrowser(address)
    }

    private fun applyTexts(session: WidgetHostSession, texts: Pair<String, String>) {
        session.closedText = texts.first
        session.replacedText = texts.second
    }

    private companion object {
        const val READY = "estuary:ready"
        const val MAX_HELD = 1_000
    }
}
