package chat.estuary.ui.timeline

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.estuary.app.AppServices
import chat.estuary.app.LocalApp
import chat.estuary.links.DeepLinks
import chat.estuary.links.WhatsAppLink
import chat.estuary.links.isWhatsAppHost
import chat.estuary.links.parseWhatsAppLink
import chat.estuary.resources.*
import chat.estuary.ui.common.AppPopup
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * Marks where a link that opens inside the app leads (a pill, or an ID), for holding it: the
 * address, or nothing for a mention that has none.
 */
internal const val LINK_ADDRESS = "estuarylink"

/**
 * The link of [text] at [position] of its [layout]: its address, `""` for a mention without one,
 * or `null` where there's no link.
 */
internal fun linkAt(text: AnnotatedString, layout: TextLayoutResult?, position: Offset): String? {
    if (layout == null || text.isEmpty()) return null
    val near = layout.getOffsetForPosition(position)
    // The nearest place between two characters: the link is there if either is under the finger.
    val at = listOf(near, near - 1)
        .firstOrNull { it in 0 until layout.laidOutLength && layout.getBoundingBox(it).contains(position) }
        ?: return null
    text.getStringAnnotations(LINK_ADDRESS, at, at + 1).firstOrNull()?.let { return it.item }
    return text.getLinkAnnotations(at, at + 1).firstNotNullOfOrNull { (it.item as? LinkAnnotation.Url)?.url }
}

/**
 * Holding a link (or right-clicking it) does [onHold] with its address instead of opening it.
 * Links in text take the touch themselves and know no long press, so it's seen here first, on
 * its way to them, and kept from them once it has been held. [onHover]: the link a mouse is over
 * now (`null`: none), for whoever answers right-clicks around the text.
 */
@Composable
internal fun Modifier.holdLinks(linkAt: (Offset) -> String?, onHover: (String?) -> Unit, onHold: (String) -> Unit): Modifier {
    val haptics = LocalHapticFeedback.current
    val find by rememberUpdatedState(linkAt)
    val hold by rememberUpdatedState(onHold)
    val hover by rememberUpdatedState(onHover)
    return pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (down.type == PointerType.Mouse) return@awaitEachGesture
            val link = find(down.position) ?: return@awaitEachGesture
            val held = try {
                withTimeout(viewConfiguration.longPressTimeoutMillis) {
                    // Until it's let go or moves: then it was a tap, or a scroll.
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val finger = event.changes.firstOrNull { it.id == down.id }
                        if (finger == null || !finger.pressed || event.changes.size > 1) break
                        if ((finger.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                    }
                    false
                }
            } catch (_: PointerEventTimeoutCancellationException) {
                true
            }
            if (!held) return@awaitEachGesture
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            hold(link)
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
            } while (event.changes.any { it.pressed })
        }
    }.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val mouse = event.changes.firstOrNull()?.takeIf { it.type == PointerType.Mouse } ?: continue
                when (event.type) {
                    PointerEventType.Enter, PointerEventType.Move -> hover(find(mouse.position))
                    PointerEventType.Exit -> hover(null)
                    PointerEventType.Press -> if (event.buttons.isSecondaryPressed && !mouse.isConsumed) {
                        find(mouse.position)?.let { link ->
                            mouse.consume()
                            hold(link)
                        }
                    }
                    else -> Unit
                }
            }
        }
    }
}

/** What a link is, which decides what can be done with it. */
internal sealed interface LinkKind {
    data object Web : LinkKind

    /** A person, room or message ([parseMatrixLink]). */
    data object Matrix : LinkKind

    /** One Estuary opens itself; [number]: the phone number of the person it leads to. */
    data class WhatsApp(val number: String?) : LinkKind
    data class Email(val address: String) : LinkKind
    data class Phone(val number: String) : LinkKind

    /** Another app's (`geo:`, …). */
    data object Other : LinkKind
}

internal fun linkKind(url: String): LinkKind {
    val scheme = url.substringBefore(':', "").lowercase()
    if (parseMatrixLink(url) != null) return LinkKind.Matrix
    val whatsApp = if (isWhatsAppHost(url) || scheme == "whatsapp") parseWhatsAppLink(url) else null
    return when {
        whatsApp != null -> LinkKind.WhatsApp((whatsApp as? WhatsAppLink.Person)?.let { "+" + it.number })
        scheme == "http" || scheme == "https" -> LinkKind.Web
        scheme == "mailto" -> LinkKind.Email(percentDecode(url.substring(7).substringBefore('?')))
        scheme == "tel" -> LinkKind.Phone(percentDecode(url.substring(4)))
        else -> LinkKind.Other
    }
}

/**
 * What can be done with the link [url] being held: open it here or in the browser, copy or share
 * it; for a number or an email address, that itself. Its whole address shows on top, as where a
 * link leads isn't always what it says. [onOpen]: as tapping it does.
 */
@Composable
internal fun LinkMenu(url: String, onOpen: () -> Unit, onDismiss: () -> Unit) {
    val app = LocalApp.current
    val platform = app.platform
    val uriHandler = LocalUriHandler.current
    val kind = linkKind(url)
    val web = url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)
    val linksInApp = app.prefs.current.linksInApp

    @Composable
    fun Row(label: StringResource, icon: @Composable () -> Unit, action: () -> Unit) = ListItem(
        leadingContent = icon,
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable {
            onDismiss()
            action()
        }.padding(horizontal = 8.dp),
    ) { Text(stringResource(label)) }

    @Composable
    fun Copy(label: StringResource, text: String) =
        Row(label, { Icon(painterResource(Res.drawable.ic_copy), null) }) { platform.copyText(text) }

    val estuary: @Composable () -> Unit = { Icon(painterResource(Res.drawable.ic_tab_chats), null) }
    val outside: @Composable () -> Unit = { Icon(painterResource(Res.drawable.ic_open_in_new), null) }
    AppPopup(onDismissRequest = onDismiss, scrollable = true) {
        Column(Modifier.padding(bottom = 16.dp)) {
            Text(
                when (kind) {
                    is LinkKind.Email -> kind.address
                    is LinkKind.Phone -> kind.number
                    else -> url
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 5,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            when (kind) {
                LinkKind.Matrix -> Row(Res.string.link_open_estuary, estuary, onOpen)
                is LinkKind.WhatsApp -> Row(Res.string.link_open_estuary, estuary) { openInEstuary(app, url) }
                // In a tab of the app, unless the user's links go to the browser anyway.
                LinkKind.Web -> if (linksInApp && !platform.mouseAndKeyboard) Row(Res.string.link_open, outside, onOpen)
                is LinkKind.Email -> Row(Res.string.link_write_email, { Icon(Icons.Default.Email, null) }) {
                    val _ = runCatching { uriHandler.openUri(url) }
                }
                is LinkKind.Phone -> Row(Res.string.link_call, { Icon(Icons.Default.Call, null) }) { platform.dial(kind.number) }
                LinkKind.Other -> Row(Res.string.link_open, outside, onOpen)
            }
            if (web) Row(Res.string.link_open_browser, outside) { platform.openInBrowser(url) }
            when (kind) {
                is LinkKind.Email -> Copy(Res.string.link_copy_email, kind.address)
                is LinkKind.Phone -> Copy(Res.string.link_copy_number, kind.number)
                is LinkKind.WhatsApp -> kind.number?.let { Copy(Res.string.link_copy_number, it) }
                else -> Unit
            }
            if (kind !is LinkKind.Email && kind !is LinkKind.Phone) {
                Copy(Res.string.message_copy_link, url)
                Row(Res.string.link_share, { Icon(Icons.Default.Share, null) }) { platform.shareText(url) }
            }
        }
    }
}

/** Opens a WhatsApp link here, also when tapping one goes to the browser (Settings › Links). */
private fun openInEstuary(app: AppServices, url: String) {
    if (!DeepLinks.handle(app, url)) app.platform.openInBrowser(url)
}
