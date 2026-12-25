package chat.estuary.platform

import androidx.compose.ui.input.pointer.PointerIcon
import kotlinx.coroutines.flow.StateFlow
import chat.estuary.core.OAuthClient
import chat.estuary.notifications.ChatTarget
import chat.estuary.resources.Res
import chat.estuary.resources.media_save_failed
import chat.estuary.resources.media_saved
import chat.estuary.resources.media_saved_count
import chat.estuary.resources.media_saved_some
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import chat.estuary.ui.common.UiText
import chat.estuary.ui.common.asUiText
import chat.estuary.ui.common.with
import org.jetbrains.compose.resources.StringResource

/**
 * What the shared UI asks of the system it runs on (Android, the desktop, later the web), from
 * [chat.estuary.app.AppServices.platform]. Every method may be called from any thread.
 */
interface Platform {
    /** The system and its version ("Android 17 (Motorola …)", "Windows 11 (aarch64)"), for bug reports. */
    val systemName: String
        get() = listOf("os.name", "os.version").joinToString(" ") { System.getProperty(it).orEmpty() } + " (${System.getProperty("os.arch")})"

    /**
     * Used with a mouse or touchpad: the desktop, and Android with one connected (DeX, Smart
     * Connect, desktop windowing on a monitor). The UI is the desktop's then: actions over the
     * message the pointer is on, right-click menus, text selected by dragging, centred dialogs.
     * Read in composition, it follows a mouse coming and going.
     */
    val mouseAndKeyboard: Boolean get() = false

    /**
     * A hardware keyboard is connected (the desktop: always): keyboard shortcuts, Enter sends
     * ("Automatic"), ↑ from the message box goes through the messages.
     */
    val hardwareKeyboard: Boolean get() = mouseAndKeyboard

    /** The screen is touched (Android, a DeX tablet too): long presses do what right-clicks do. */
    val touch: Boolean get() = !mouseAndKeyboard

    val horizontalResizeCursor: PointerIcon get() = PointerIcon.Default

    val verticalResizeCursor: PointerIcon get() = PointerIcon.Default

    /**
     * The app can find where this device is by itself ([locate]): the desktop (Windows' location
     * service). Android's screens ask for the permission and the fix themselves.
     */
    val canLocate: Boolean get() = false

    /** Where this device is, asking the system (it may say the app isn't allowed). */
    suspend fun locate(): Locating = Locating.Unknown

    /** Opens the system's location settings, where the app can be allowed to know. */
    fun openLocationSettings() {}

    /** Chats can open in windows of their own ([openChatWindow]): the desktop. */
    val chatWindows: Boolean get() = false

    /** Opens [chat] in a window of its own, or brings its window forward (see [chatWindows]). */
    fun openChatWindow(chat: ChatTarget) {}

    /** A short message over the app: Android's toast, a toast-like bubble on the desktop. */
    fun toast(text: UiText, long: Boolean = false)

    /**
     * Puts [text] on the clipboard. [label]: what it is, for systems that show it. [sensitive]
     * (keys, codes): kept out of clipboard previews where the system allows.
     */
    fun copyText(text: String, label: String = "", sensitive: Boolean = false)

    /** The text on the clipboard, if it holds some (Android may refuse while the app isn't in front). */
    fun clipboardText(): String?

    /**
     * Whether the clipboard holds files or a picture, which pasting into a chat with a hardware
     * keyboard (Ctrl+V) sends. On-screen keyboards hand pictures over themselves.
     */
    fun clipboardHasFiles(): Boolean = false

    /** The files on the clipboard as URIs, a copied picture saved as a PNG first. */
    suspend fun clipboardFiles(): List<String> = emptyList()

    /** Offers [text] to other apps (the share sheet); where there's none, copies it and says so. */
    fun shareText(text: String)

    /**
     * Opens [url] in the user's browser, never in an app that claims the link (on Android,
     * Estuary itself or WhatsApp would).
     */
    fun openInBrowser(url: String)

    /**
     * Opens a sign-in page (Matrix's account page for OAuth): Android's Custom Tab over the app,
     * the browser on the desktop. `false` if there's no browser to open it in.
     */
    suspend fun openSignInPage(url: String): Boolean

    /**
     * Gets ready for the browser's return from a sign-in page and gives the redirect URI to sign
     * in with; the return goes to [deliver]. Android: the app's custom scheme, which MainActivity
     * receives and hands to the core itself. Desktop: a loopback address (RFC 8252 §7.3), listened
     * on until [endSignIn].
     */
    suspend fun prepareSignInReturn(deliver: (String) -> Unit): String = OAuthClient.REDIRECT_URI

    /** Stops waiting for a sign-in's return (it came back, or the sign-in was abandoned). */
    fun endSignIn() {}

    /**
     * Opens [url] in the app that handles it (a meeting link in its app, else the browser);
     * says so if there's none.
     */
    fun openLink(url: String)

    /**
     * A place in the user's maps app (their choice; OpenStreetMap's site where there's none, and
     * on the desktop): at [latitude], [longitude] if known, else found by [label].
     */
    fun openMap(latitude: Double?, longitude: Double?, label: String?)

    /** Starts a phone call to [number] in the phone app (the number filled in, not dialled). */
    fun dial(number: String)

    /** Hands a contact card to the contacts app, to add. */
    fun addToContacts(name: String, phones: List<String>)

    /** Hands an event to the calendar app, to add ([endMs] an hour after the start if unknown). */
    fun addToCalendar(title: String, startMs: Long, endMs: Long?, place: String?, details: String?)

    /** Opens the downloaded file at [path] in the app the system picks for [mimeType]. */
    fun openFile(path: String, mimeType: String?)

    /** Offers the file at [path] to other apps (the share sheet; the file manager on the desktop). */
    fun shareFile(path: String, mimeType: String?)

    /**
     * Copies the file at [path] to where the user keeps their files (Pictures, Movies, Music or
     * Downloads, in an Estuary folder), as [filename] if given. `false` if it couldn't.
     */
    suspend fun saveToDevice(path: String, mimeType: String?, filename: String?): Boolean

    /**
     * Saves the file at [path] for the user's own "Save" and says how it went. The desktop puts it
     * in Downloads and offers to show it in its folder or open it; elsewhere it's [saveToDevice].
     */
    suspend fun saveForUser(path: String, mimeType: String?, filename: String?) {
        val saved = runCatching { saveToDevice(path, mimeType, filename) }.getOrDefault(false)
        toast(if (saved) Res.string.media_saved else Res.string.media_save_failed)
    }

    /**
     * [saveForUser] for several files at once (an album, a selection), [total] of them asked for
     * ([files] are those that could be downloaded): one message for all.
     */
    suspend fun saveAllForUser(files: List<FileToSave>, total: Int) {
        val saved = files.count { runCatching { saveToDevice(it.path, it.mimeType, it.filename) }.getOrDefault(false) }
        val text = when {
            saved == 0 -> getString(Res.string.media_save_failed)
            saved < total -> getString(Res.string.media_saved_some, saved, total)
            else -> getPluralString(Res.plurals.media_saved_count, saved, saved)
        }
        toast(text.asUiText())
    }

    /** Copies the file at [path] into [uri], a file the user chose (see [rememberDocumentCreator]). */
    suspend fun copyToUri(path: String, uri: String)

    /** Copies [uri], a file the user chose (see [rememberDocumentPicker]), into the file at [path]. */
    suspend fun copyFromUri(uri: String, path: String)

    /** Deletes the file at [path] (a temporary one made here), if it's there. */
    fun deleteFile(path: String)

    /** The folder [name] in the app's own storage (kept, unlike the cache), made if missing. */
    fun dataDir(name: String): String

    /** The folder [name] in the app's cache (the system may clear it), made if missing. */
    fun cacheDir(name: String): String

    /** A new, empty file in the app's cache for [purpose] ("keys", "export"); delete it when done. */
    suspend fun tempFile(purpose: String, extension: String): String

    /** Whether the device is on an unmetered network now (Wi-Fi, Ethernet), kept up to date. */
    val unmeteredNetwork: StateFlow<Boolean>
}

fun Platform.toast(text: String, long: Boolean = false) = toast(text.asUiText(), long)

/** [res] filled in with [args] (strings, numbers or UiText). */
fun Platform.toast(res: StringResource, vararg args: Any, long: Boolean = false) = toast(res.with(*args), long)

/** A place on OpenStreetMap's site: a pin at the coordinates, else a search for [label]. */
fun osmUrl(latitude: Double?, longitude: Double?, label: String?): String =
    if (latitude != null && longitude != null) {
        "https://www.openstreetmap.org/?mlat=$latitude&mlon=$longitude#map=16/$latitude/$longitude"
    } else {
        "https://www.openstreetmap.org/search?query=" + label.orEmpty().encodeURLComponent()
    }

/** [this] percent-encoded for a URL's query (UTF-8; letters, digits and `-._~` kept). */
fun String.encodeURLComponent(): String = buildString {
    for (byte in this@encodeURLComponent.encodeToByteArray()) {
        val c = byte.toInt() and 0xFF
        if (c.toChar().isLetterOrDigit() && c < 0x80 || c.toChar() in "-._~") append(c.toChar())
        else append('%').append(c.toString(16).uppercase().padStart(2, '0'))
    }
}

/** A vCard of one contact (name and phone numbers), for contacts apps to add. */
fun vCard(name: String, phones: List<String>): String {
    fun text(value: String) = value.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace("\n", "\\n")
    return buildString {
        append("BEGIN:VCARD\r\nVERSION:3.0\r\n")
        append("FN:").append(text(name)).append("\r\n")
        append("N:").append(text(name)).append(";;;;\r\n")
        phones.forEach { append("TEL;TYPE=CELL:").append(text(it)).append("\r\n") }
        append("END:VCARD\r\n")
    }
}

/** An iCalendar file of one event (times in UTC), for calendar apps to add. */
fun icsEvent(title: String, startMs: Long, endMs: Long, place: String?, details: String?): String {
    fun stamp(ms: Long): String {
        val t = kotlin.time.Instant.fromEpochMilliseconds(ms).toString() // 2026-12-13T08:15:30Z (maybe with fractions)
        return t.substringBefore('.').removeSuffix("Z").replace("-", "").replace(":", "") + "Z"
    }
    fun text(value: String) = value.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace("\n", "\\n")
    return buildString {
        append("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Estuary//EN\r\nBEGIN:VEVENT\r\n")
        append("UID:").append(startMs).append('-').append(title.hashCode()).append("@estuary\r\n")
        append("DTSTAMP:").append(stamp(epochMillis())).append("\r\n")
        append("DTSTART:").append(stamp(startMs)).append("\r\n")
        append("DTEND:").append(stamp(endMs)).append("\r\n")
        append("SUMMARY:").append(text(title)).append("\r\n")
        place?.let { append("LOCATION:").append(text(it)).append("\r\n") }
        details?.let { append("DESCRIPTION:").append(text(it)).append("\r\n") }
        append("END:VEVENT\r\nEND:VCALENDAR\r\n")
    }
}

/** A file to save for the user ([Platform.saveAllForUser]), as [Platform.saveForUser] takes one. */
data class FileToSave(val path: String, val mimeType: String?, val filename: String?)
