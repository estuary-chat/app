package chat.estuary.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import chat.estuary.core.ChatSummary
import chat.estuary.prefs.TaskbarBadge
import kotlinx.coroutines.flow.flowOf
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.Taskbar
import java.awt.Window
import java.awt.image.BufferedImage
import javax.swing.SwingUtilities

/** The unread [chats] and [messages] the taskbar icon counts. */
internal data class UnreadTotals(val chats: Int = 0, val messages: Int = 0) {
    companion object {
        /** Of the unread chats in [unread], leaving out muted and archived (low-priority) ones. */
        fun of(unread: List<ChatSummary>): UnreadTotals {
            val counted = unread.filter { !it.isMuted && !it.isLowPriority }
            // A chat marked unread, or an invitation, counts as one message.
            return UnreadTotals(counted.size, counted.sumOf { it.unreadCount.toInt().coerceAtLeast(1) })
        }
    }
}

/**
 * The unread count on the main window's taskbar button (Windows: a badge over the icon), the Dock
 * icon (macOS) or the launcher icon (Linux desktops that show counts), as Settings ›
 * Notifications says ([TaskbarBadge]). Set again whenever the window shows: Windows forgets it
 * while the button is gone (the window in the tray). The unread chats are followed only while the
 * window shows (also minimised) and the badge is on.
 */
@Composable
internal fun TaskbarBadgeEffect(app: DesktopApp, window: Window, shown: Boolean) {
    val prefs by app.prefs.prefs.collectAsState()
    val badge = prefs.taskbarBadge
    LaunchedEffect(badge, shown) {
        if (!shown) return@LaunchedEffect
        val unread = if (badge == TaskbarBadge.Off) flowOf(UnreadTotals()) else app.unreadTotals
        unread.collect { totals ->
            val count = when (badge) {
                TaskbarBadge.UnreadChats -> totals.chats
                TaskbarBadge.UnreadMessages -> totals.messages
                TaskbarBadge.Dot -> if (totals.chats > 0) DOT else 0
                TaskbarBadge.Off -> 0
            }
            SwingUtilities.invokeLater { val _ = runCatching { setBadge(window, count, totals.chats) } }
        }
    }
}

/** [count] as the badge; [DOT] for a dot alone ([chats] where only numbers can show); 0 for none. */
private fun setBadge(window: Window, count: Int, chats: Int) {
    if (!Taskbar.isTaskbarSupported()) return
    val taskbar = Taskbar.getTaskbar()
    when {
        // Windows: an image over the taskbar button's icon.
        taskbar.isSupported(Taskbar.Feature.ICON_BADGE_IMAGE_WINDOW) ->
            taskbar.setWindowIconBadge(window, if (count == 0) null else badgeImage(count))
        // macOS: text on the Dock icon.
        taskbar.isSupported(Taskbar.Feature.ICON_BADGE_TEXT) ->
            taskbar.setIconBadge(
                when (count) {
                    0 -> null
                    DOT -> "•"
                    else -> label(count)
                },
            )
        // Linux (Unity's launcher API, which docks such as Dash to Dock and KDE's task manager read):
        // numbers only.
        taskbar.isSupported(Taskbar.Feature.ICON_BADGE_NUMBER) ->
            taskbar.setIconBadge(
                when (count) {
                    0 -> null
                    DOT -> chats.toString()
                    else -> count.toString()
                },
            )
    }
}

/** "99+" past 99. */
private fun label(count: Int) = if (count > 99) "99+" else count.toString()

/**
 * Windows' overlay: a red disc with the count in white (or the disc alone), drawn at 32 pixels for
 * Windows to scale to the taskbar's size.
 */
private fun badgeImage(count: Int): BufferedImage {
    val size = 32
    val image = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
    val g = image.createGraphics()
    try {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.color = BADGE_RED
        if (count == DOT) {
            g.fillOval(6, 6, size - 12, size - 12)
            return image
        }
        g.fillOval(0, 0, size, size)
        val text = label(count)
        g.font = Font(Font.SANS_SERIF, Font.BOLD, when (text.length) {
            1 -> 22
            2 -> 18
            else -> 13
        })
        val metrics = g.fontMetrics
        g.color = Color.WHITE
        g.drawString(text, (size - metrics.stringWidth(text)) / 2, (size - metrics.height) / 2 + metrics.ascent)
    } finally {
        g.dispose()
    }
    return image
}

/** A dot without a number. */
private const val DOT = -1

private val BADGE_RED = Color(0xD9, 0x30, 0x25)
