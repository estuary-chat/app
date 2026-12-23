package chat.estuary.widgets

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlinx.coroutines.flow.Flow

/*
 * The platform part of room widgets ("extensions"): a web view showing the host page
 * (composeResources/files/widget/host.html) at [widgetParentUrl], with the widget in a sandboxed
 * frame inside it. The host page passes the widget API's messages between the frame and the app
 * (see the comment at the top of host.html); the app passes them to and from the core's widget
 * driver through a [WidgetBridge].
 */

/** Passes messages between a widget's page and the core's widget driver. */
interface WidgetBridge {
    /** A message the widget posted (the widget API's JSON). */
    fun fromWidget(message: String)

    /** Messages for the widget, in order: post each into the page (`estuaryReceive`). */
    val toWidget: Flow<String>

    /**
     * The widget started over after it had begun talking (its page reloaded, or moved to the
     * browser): the core's driver is replaced by a fresh one, since a driver goes through the
     * widget API's opening steps only once. The page stays.
     */
    fun restarted()
}

/**
 * One widget's page, kept for as long as the widget is open. [Show] may be called from different
 * places over time (the bottom sheet, the panel above the messages, full screen), one at a time:
 * moving it must not reload the page.
 */
interface WidgetPage : AutoCloseable {
    @Composable
    fun Show(modifier: Modifier)

    /** Loads the widget again from its address (its menu's Reload). */
    fun reload()
}

/**
 * A page for the widget at [url] (placeholders already filled in). Links the widget opens in a
 * new window go to [onOpenLink] (the system browser), never into the app's web view. Messages
 * for the widget sent before the host page says `estuary:ready` are held. [inDialog]: shown in
 * an extension's dialog, over the other pages ([CoversExtensionsBelow]).
 */
expect fun createWidgetPage(url: String, bridge: WidgetBridge, onOpenLink: (String) -> Unit, inDialog: Boolean = false): WidgetPage

/**
 * Whether a widget's page draws over the app's menus and pop-ups where they meet (the desktop's
 * system web view, a window of its own over the app's), so they're kept off it.
 */
expect val widgetPagesCoverPopups: Boolean

/**
 * The address of the host page on this platform, without its fragment: the widgets'
 * `parentUrl`, whose origin they post their messages to.
 */
expect fun widgetParentUrl(): String

/** The host page's address with the widget's [url] in its fragment, to load in the web view. */
fun widgetHostAddress(url: String): String =
    widgetParentUrl() + "#url=" + encodeUriComponent(url)

/** JavaScript's `encodeURIComponent`, for the fragment. */
internal fun encodeUriComponent(text: String): String {
    val unreserved = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.!~*'()"
    val out = StringBuilder(text.length)
    for (byte in text.encodeToByteArray()) {
        val char = (byte.toInt() and 0xFF).toChar()
        if (char in unreserved) {
            out.append(char)
        } else {
            out.append('%').append("0123456789ABCDEF"[(byte.toInt() shr 4) and 0xF]).append("0123456789ABCDEF"[byte.toInt() and 0xF])
        }
    }
    return out.toString()
}
