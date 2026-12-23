package chat.estuary.widgets

import com.sun.net.httpserver.HttpExchange
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * One host page open in the system browser, talking to the app through [WidgetHostServer]: the
 * page reads what the app sends from an event stream it keeps open, and posts what it has.
 *
 * - The page may reload, or its connection drop: its stream comes back, with the same secret,
 *   and what was sent meanwhile goes to it then. A newer stream (the same page in a second tab)
 *   takes over from an older one, which is told so and stops.
 * - A heartbeat runs on the stream, so a page that's gone is noticed; once it has been gone for
 *   [graceMs] (or never came, within [firstConnectionMs]), the session ends: its secret stops
 *   working and [Listener.onEnded] runs.
 * - [close] ends it from the app's side; the page, if it's still open, says so.
 *
 * Nothing of the messages is logged: they carry the widget API's data, tokens among it.
 */
internal class WidgetHostSession internal constructor(
    val secret: String,
    private val listener: Listener,
) {
    interface Listener {
        /** What the page posted, in order: "estuary:ready", then the widget's messages. */
        fun onMessage(session: WidgetHostSession, text: String)

        /** The page is gone (closed, or never opened) and the session has ended. */
        fun onEnded(session: WidgetHostSession)
    }

    /** Shown by the page when the app closes the extension (and when the app can't be reached). */
    @Volatile
    var closedText: String = "Closed."

    /** Shown by an older tab when the same page opens in a newer one. */
    @Volatile
    var replacedText: String = "Open in another tab."

    /** Whether the session has ended (its secret no longer works). */
    @Volatile
    var ended: Boolean = false
        private set

    /** The page's address in the browser: the host page with the widget and this session's secret. */
    fun address(widgetUrl: String): String = widgetHostAddress(widgetUrl) + "&s=" + secret

    private sealed interface Event {
        class Message(val text: String) : Event
        object Reload : Event
        class Closed(val text: String) : Event
        object Replaced : Event
        object Leaving : Event
    }

    private class Stream {
        val events = LinkedBlockingQueue<Event>()
    }

    private val lock = Any()
    private var stream: Stream? = null
    private val pending = ArrayDeque<Event>()
    private var endCheck: ScheduledFuture<*>? = null

    /** Sends [text] to the page (`estuaryReceive`); kept while it's reconnecting. */
    fun send(text: String) = offer(Event.Message(text))

    /** Has the page load itself again; false if no page is connected. */
    fun reload(): Boolean = synchronized(lock) {
        val current = stream ?: return false
        current.events.offer(Event.Reload)
    }

    /** Ends the session; a page still open shows [closedText]. */
    fun close() {
        synchronized(lock) {
            if (ended) return
            ended = true
            endCheck?.cancel(false)
            pending.clear()
            stream?.events?.offer(Event.Closed(closedText))
            stream = null
        }
        WidgetHostServer.forget(this)
    }

    private fun offer(event: Event) {
        synchronized(lock) {
            if (ended) return
            val current = stream
            if (current != null) current.events.offer(event) else pending.addLast(event)
        }
    }

    internal fun armFirstConnection() = scheduleEnd(firstConnectionMs)

    /** The page's messages: false once the session has ended. */
    internal fun receive(messages: List<String>): Boolean {
        if (ended) return false
        messages.forEach { listener.onMessage(this, it) }
        return true
    }

    /** The page is going away (unloading): its stream ends now rather than at the next heartbeat. */
    internal fun leaving() {
        synchronized(lock) { stream?.events?.offer(Event.Leaving) }
    }

    /** Serves the page's event stream until it drops, is replaced or the session ends. */
    internal fun stream(exchange: HttpExchange) {
        val mine = Stream()
        synchronized(lock) {
            if (ended) {
                exchange.sendResponseHeaders(404, -1)
                return
            }
            endCheck?.cancel(false)
            endCheck = null
            // What an older stream hadn't sent yet comes first, then what waited for a stream.
            stream?.let { older ->
                val unsent = ArrayList<Event>()
                older.events.drainTo(unsent)
                for (event in unsent) if (event is Event.Message || event is Event.Reload) mine.events.add(event)
                older.events.offer(Event.Replaced)
            }
            while (pending.isNotEmpty()) mine.events.offer(pending.removeFirst())
            stream = mine
        }
        exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
        exchange.sendResponseHeaders(200, 0)
        val out = exchange.responseBody
        var replaced = false
        try {
            out.event("hello", closedText)
            while (true) {
                when (val event = mine.events.poll(heartbeatMs, TimeUnit.MILLISECONDS)) {
                    null -> out.comment()
                    is Event.Message -> out.event("message", event.text)
                    Event.Reload -> out.event("reload", "")
                    is Event.Closed -> {
                        out.event("closed", event.text)
                        return
                    }
                    Event.Replaced -> {
                        replaced = true
                        out.event("replaced", replacedText)
                        return
                    }
                    Event.Leaving -> return
                }
            }
        } catch (_: IOException) {
            // The page or its connection is gone.
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            if (!replaced) dropped(mine)
        }
    }

    /** [gone]'s page went away: what it hadn't sent waits for its return, for a while. */
    private fun dropped(gone: Stream) {
        synchronized(lock) {
            if (stream !== gone || ended) return
            stream = null
            val unsent = ArrayList<Event>()
            gone.events.drainTo(unsent)
            unsent.filter { it is Event.Message }.asReversed().forEach(pending::addFirst)
            scheduleEnd(graceMs)
        }
    }

    private fun scheduleEnd(delayMs: Long) {
        synchronized(lock) {
            endCheck?.cancel(false)
            endCheck = WidgetHostServer.timer.schedule({ endIfGone() }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun endIfGone() {
        synchronized(lock) {
            if (ended || stream != null) return
            ended = true
            pending.clear()
        }
        WidgetHostServer.forget(this)
        listener.onEnded(this)
    }

    /** One server-sent event; [data] on as many `data:` lines as it has lines. */
    private fun OutputStream.event(name: String, data: String) {
        val text = StringBuilder("event: ").append(name).append('\n')
        data.split('\n').forEach { line -> text.append("data: ").append(line.removeSuffix("\r")).append('\n') }
        text.append('\n')
        write(text.toString().toByteArray())
        flush()
    }

    private fun OutputStream.comment() {
        write(": ping\n\n".toByteArray())
        flush()
    }

    companion object {
        /** How often the stream says it's alive (and learns whether the page still is). */
        @Volatile
        internal var heartbeatMs = 10_000L

        /** How long a page may be gone (a reload, a dropped connection) before the session ends. */
        @Volatile
        internal var graceMs = 15_000L

        /** How long the browser has to open the page the first time. */
        @Volatile
        internal var firstConnectionMs = 120_000L
    }
}
