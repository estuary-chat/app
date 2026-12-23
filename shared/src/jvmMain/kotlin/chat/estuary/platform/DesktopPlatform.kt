package chat.estuary.platform

import androidx.compose.ui.input.pointer.PointerIcon
import chat.estuary.resources.event_no_app
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import chat.estuary.core.ChatRef
import chat.estuary.notifications.ChatTarget
import chat.estuary.resources.Res
import chat.estuary.resources.platform_copied
import chat.estuary.resources.app_name
import chat.estuary.resources.login_browser_done
import org.jetbrains.compose.resources.getString
import chat.estuary.ui.common.UiText
import chat.estuary.ui.common.load
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import chat.estuary.resources.link_no_browser
import chat.estuary.resources.media_no_app
import chat.estuary.resources.media_open_file
import chat.estuary.resources.media_save_failed
import chat.estuary.resources.media_saved_to
import chat.estuary.resources.media_saved_count_to
import chat.estuary.resources.media_saved_some
import org.jetbrains.compose.resources.getPluralString
import chat.estuary.resources.media_show_in_folder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.Cursor
import java.awt.Desktop
import java.io.File
import java.awt.Toolkit
import java.net.URI
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.DataFlavor

/** [Platform] on the desktop: toasts in the window ([ToastHost] over [toasts]), the system clipboard. */
class DesktopPlatform(private val scope: CoroutineScope, private val dataDir: File, private val cacheDir: File) : Platform {

    val toasts = ToastQueue()

    override val mouseAndKeyboard: Boolean get() = true

    override val horizontalResizeCursor = PointerIcon(Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR))
    override val verticalResizeCursor = PointerIcon(Cursor.getPredefinedCursor(Cursor.N_RESIZE_CURSOR))

    override val chatWindows: Boolean get() = true

    private val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows")

    // Windows' location service (Linux's GeoClue isn't asked yet).
    override val canLocate: Boolean get() = isWindows

    /**
     * Windows' location service, through .NET's GeoCoordinateWatcher in Windows PowerShell: what
     * Settings › Privacy › Location › "Let desktop apps access your location" allows. Up to about
     * 15 s for a fix.
     */
    override suspend fun locate(): Locating = withContext(Dispatchers.IO) {
        if (!isWindows) return@withContext Locating.Unknown
        val script = $$"""
            Add-Type -AssemblyName System.Device
            $w = New-Object System.Device.Location.GeoCoordinateWatcher
            [void]$w.TryStart($false, [TimeSpan]::FromSeconds(10))
            $until = (Get-Date).AddSeconds(12)
            while ($w.Status -ne 'Ready' -and $w.Permission -ne 'Denied' -and (Get-Date) -lt $until) { Start-Sleep -Milliseconds 200 }
            $c = [Globalization.CultureInfo]::InvariantCulture
            if ($w.Permission -eq 'Denied') { 'denied' }
            elseif ($w.Position.Location.IsUnknown) { 'unknown' }
            else { $l = $w.Position.Location; 'at ' + $l.Latitude.ToString($c) + ' ' + $l.Longitude.ToString($c) + ' ' + $l.HorizontalAccuracy.ToString($c) }
            $w.Stop(); $w.Dispose()
        """.trimIndent()
        runCatching {
            val process = ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script)
                .redirectErrorStream(true)
                .start()
            val answer = process.inputStream.bufferedReader().readText().trim()
            process.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)
            val line = answer.lineSequence().lastOrNull { it.isNotBlank() }.orEmpty().trim()
            when {
                line == "denied" -> Locating.Denied
                line.startsWith("at ") -> {
                    val parts = line.removePrefix("at ").split(' ')
                    val latitude = parts.getOrNull(0)?.toDoubleOrNull()
                    val longitude = parts.getOrNull(1)?.toDoubleOrNull()
                    if (latitude == null || longitude == null) {
                        Locating.Unknown
                    } else {
                        Locating.Found(latitude, longitude, parts.getOrNull(2)?.toDoubleOrNull()?.takeIf { it.isFinite() })
                    }
                }
                else -> Locating.Unknown
            }
        }.getOrDefault(Locating.Unknown)
    }

    override fun openLocationSettings() {
        if (isWindows) { val _ = runCatching { ProcessBuilder("cmd", "/c", "start", "", "ms-settings:privacy-location").start() } }
    }

    /** The chats open in windows of their own, oldest first (the app shows a window for each). */
    val openChatWindows = MutableStateFlow<List<ChatTarget>>(emptyList())

    /** A chat whose window should come forward (it was asked for again). */
    val chatWindowToFront = kotlinx.coroutines.flow.MutableSharedFlow<ChatRef>(extraBufferCapacity = 4)

    override fun openChatWindow(chat: ChatTarget) {
        if (openChatWindows.value.any { it.chat == chat.chat }) {
            chatWindowToFront.tryEmit(chat.chat)
        } else {
            openChatWindows.update { it + chat }
        }
    }

    fun closeChatWindow(chat: ChatRef) = openChatWindows.update { open -> open.filterNot { it.chat == chat } }

    override fun toast(text: UiText, long: Boolean) {
        scope.launch { toasts.show(text.load(), long) }
    }

    override fun copyText(text: String, label: String, sensitive: Boolean) {
        val selection = StringSelection(text)
        Toolkit.getDefaultToolkit().systemClipboard.setContents(selection, selection)
    }

    override fun clipboardText(): String? = runCatching {
        Toolkit.getDefaultToolkit().systemClipboard.getData(java.awt.datatransfer.DataFlavor.stringFlavor) as? String
    }.getOrNull()

    override fun clipboardHasFiles(): Boolean = runCatching {
        val clipboard = Toolkit.getDefaultToolkit().systemClipboard
        clipboard.isDataFlavorAvailable(DataFlavor.javaFileListFlavor) || clipboard.holdsOnlyPicture()
    }.getOrDefault(false)

    /**
     * A picture with no text beside it (a screenshot, "Copy image"). Office and others put a
     * picture of copied text next to the text: that pastes as text.
     */
    private fun java.awt.datatransfer.Clipboard.holdsOnlyPicture() =
        isDataFlavorAvailable(DataFlavor.imageFlavor) && !isDataFlavorAvailable(DataFlavor.stringFlavor)

    override suspend fun clipboardFiles(): List<String> = withContext(Dispatchers.IO) {
        val clipboard = Toolkit.getDefaultToolkit().systemClipboard
        runCatching {
            when {
                clipboard.isDataFlavorAvailable(DataFlavor.javaFileListFlavor) -> filesIn(clipboard.getData(DataFlavor.javaFileListFlavor))
                clipboard.holdsOnlyPicture() -> {
                    // A screenshot or a picture copied from a page: sent as a PNG.
                    val image = clipboard.getData(DataFlavor.imageFlavor) as java.awt.Image
                    val file = File(tempFile("pasted", "png"))
                    javax.imageio.ImageIO.write(image.toBufferedImage(), "png", file)
                    listOf(file.toURI().toString())
                }
                else -> emptyList()
            }
        }.getOrDefault(emptyList())
    }

    override fun openInBrowser(url: String) {
        // Off the UI thread: browse() can block while the browser starts.
        scope.launch(Dispatchers.IO) {
            if (!systemOpen(url, file = false)) toast(Res.string.link_no_browser, long = true)
        }
    }

    // False shows the link to open by hand (the sign-in waits for the browser's return either way).
    override suspend fun openSignInPage(url: String): Boolean = withContext(Dispatchers.IO) { systemOpen(url, file = false) }

    /**
     * Opens [target], a link or (with [file]) a file's path, with the system's handler: Java's
     * Desktop where it can; on Linux, else xdg-open, then `gio open`. Java's Desktop needs GTK
     * there, which some setups (Fedora's among them) don't give it, while xdg-open is every
     * freedesktop desktop's own opener. False if nothing opened it. Blocks: call off the UI thread.
     */
    private fun systemOpen(target: String, file: Boolean): Boolean {
        val action = if (file) Desktop.Action.OPEN else Desktop.Action.BROWSE
        val viaJava = Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(action) && runCatching {
            if (file) Desktop.getDesktop().open(File(target)) else Desktop.getDesktop().browse(URI(target))
        }.isSuccess
        if (viaJava || isWindows) return viaJava
        return listOf(listOf("xdg-open", target), listOf("gio", "open", target)).any { command ->
            runCatching {
                val process = ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start()
                // Both return once the handler has started, or at once with an error. Some
                // handlers keep xdg-open waiting (a browser started by itself): still running is
                // opened.
                !process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS) || process.exitValue() == 0
            }.getOrDefault(false) // not installed
        }
    }

    private val signIn = LoopbackSignIn()

    /** The app's window, brought forward when the browser hands a sign-in back. */
    @Volatile
    var window: java.awt.Window? = null

    override suspend fun prepareSignInReturn(deliver: (String) -> Unit): String {
        val page = LoopbackSignIn.page(getString(Res.string.app_name), getString(Res.string.login_browser_done))
        return withContext(Dispatchers.IO) {
            signIn.start(page, deliver) {
                java.awt.EventQueue.invokeLater { window?.run { isVisible = true; toFront(); requestFocus() } }
            }
        }
    }

    override fun endSignIn() = signIn.stop()

    override fun openLink(url: String) = openInBrowser(url)

    override fun openMap(latitude: Double?, longitude: Double?, label: String?) = openInBrowser(osmUrl(latitude, longitude, label))

    // The system's handler for tel: links, if there's one (a softphone, Phone Link).
    override fun dial(number: String) {
        scope.launch(Dispatchers.IO) {
            if (!systemOpen("tel:" + number.filter { it.isDigit() || it == '+' }, file = false)) toast(Res.string.event_no_app)
        }
    }

    /** As a vCard file, which the contacts app opens to add. */
    override fun addToContacts(name: String, phones: List<String>) {
        scope.launch(Dispatchers.IO) {
            val file = File(tempFile("contacts", "vcf"))
            file.writeText(vCard(name, phones))
            if (!systemOpen(file.path, file = true)) toast(Res.string.event_no_app)
        }
    }

    /** As an iCalendar file, which the calendar app opens to add. */
    override fun addToCalendar(title: String, startMs: Long, endMs: Long?, place: String?, details: String?) {
        scope.launch(Dispatchers.IO) {
            val file = File(tempFile("events", "ics"))
            file.writeText(icsEvent(title, startMs, endMs ?: (startMs + 60 * 60 * 1000), place, details))
            if (!systemOpen(file.path, file = true)) toast(Res.string.event_no_app)
        }
    }

    override fun openFile(path: String, mimeType: String?) {
        scope.launch(Dispatchers.IO) {
            if (!systemOpen(path, file = true)) toast(Res.string.media_no_app)
        }
    }

    /** No share sheet: the file is shown in the file manager, to drag or attach from there. */
    override fun shareFile(path: String, mimeType: String?) = reveal(File(path))

    /**
     * Shows [file] picked out in the file manager: Explorer on Windows; on Linux, a file manager
     * that takes FreeDesktop's ShowItems (Files, Dolphin, Nemo and others). Else opens its folder.
     */
    private fun reveal(file: File) {
        scope.launch(Dispatchers.IO) {
            val shown = runCatching {
                if (isWindows) {
                    ProcessBuilder("explorer.exe", "/select,", file.absolutePath).start()
                    true
                } else {
                    val process = ProcessBuilder(
                        "dbus-send", "--session", "--type=method_call", "--dest=org.freedesktop.FileManager1",
                        "/org/freedesktop/FileManager1", "org.freedesktop.FileManager1.ShowItems",
                        "array:string:${file.toPath().toUri()}", "string:",
                    ).start()
                    process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS) && process.exitValue() == 0
                }
            }.getOrDefault(false)
            if (!shown) systemOpen(file.parentFile.path, file = true)
        }
    }

    /** "Save to gallery"'s copies: in Downloads/Estuary, out of the way of the user's own saves. */
    override suspend fun saveToDevice(path: String, mimeType: String?, filename: String?): Boolean = withContext(Dispatchers.IO) {
        runCatching { copyInto(File(downloads, "Estuary"), File(path), filename, ::markDownloaded) }.isSuccess
    }

    /** Into Downloads, then a toast saying so, with buttons to show the file in its folder or open it. */
    override suspend fun saveForUser(path: String, mimeType: String?, filename: String?) {
        val saved = withContext(Dispatchers.IO) { runCatching { copyInto(downloads, File(path), filename, ::markDownloaded) }.getOrNull() }
        if (saved == null) {
            toast(Res.string.media_save_failed)
            return
        }
        toasts.show(
            getString(Res.string.media_saved_to, saved.parentFile.name),
            long = true,
            actions = listOf(
                ToastQueue.Action(getString(Res.string.media_show_in_folder)) { reveal(saved) },
                ToastQueue.Action(getString(Res.string.media_open_file)) { openFile(saved.path, mimeType) },
            ),
        )
    }

    override suspend fun saveAllForUser(files: List<FileToSave>, total: Int) {
        val saved = withContext(Dispatchers.IO) {
            files.mapNotNull { file ->
                runCatching { copyInto(downloads, File(file.path), file.filename, ::markDownloaded) }.getOrNull()
            }
        }
        if (saved.isEmpty()) {
            toast(Res.string.media_save_failed)
            return
        }
        val text = if (saved.size < total) {
            getString(Res.string.media_saved_some, saved.size, total)
        } else {
            getPluralString(Res.plurals.media_saved_count_to, saved.size, saved.size, downloads.name)
        }
        toasts.show(
            text,
            long = true,
            actions = listOf(ToastQueue.Action(getString(Res.string.media_show_in_folder)) { reveal(saved.first()) }),
        )
    }

    /**
     * The user's Downloads folder, wherever they moved it: Windows' known folder, XDG's user
     * folder on Linux (named in the user's language). Else ~/Downloads.
     */
    private val downloads: File by lazy {
        val home = File(System.getProperty("user.home"))
        val found = runCatching { if (isWindows) windowsDownloads() else xdgDownloads(home) }.getOrNull()
        found?.takeIf { it.isDirectory } ?: File(home, "Downloads")
    }

    private fun windowsDownloads(): File? {
        val process = ProcessBuilder(
            "reg", "query", "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\User Shell Folders",
            "/v", "{374DE290-123F-4565-9164-39C4925E467B}",
        ).redirectErrorStream(true).start()
        val answer = process.inputStream.bufferedReader().readText()
        process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
        val value = Regex("REG_(?:EXPAND_)?SZ\\s+(.+)").find(answer)?.groupValues?.get(1)?.trim() ?: return null
        // %USERPROFILE% and the like, as the shell expands them.
        return File(Regex("%([^%]+)%").replace(value) { System.getenv(it.groupValues[1]) ?: it.value })
    }

    /** `xdg-user-dir` answers the home folder when there's no Downloads folder set. */
    private fun xdgDownloads(home: File): File? {
        val process = ProcessBuilder("xdg-user-dir", "DOWNLOAD").redirectErrorStream(true).start()
        val answer = process.inputStream.bufferedReader().readText().trim()
        process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
        return File(answer).takeIf { answer.isNotEmpty() && it.isAbsolute && it != home }
    }

    /**
     * Windows' mark for files from the internet, as browsers leave it: SmartScreen checks a
     * program before it runs, Office opens documents in Protected View.
     */
    private fun markDownloaded(file: File) {
        if (!isWindows) return
        val _ = runCatching {
            java.io.FileOutputStream(file.path + ":Zone.Identifier").use { it.write("[ZoneTransfer]\r\nZoneId=3\r\n".toByteArray()) }
        }
    }

    override suspend fun copyToUri(path: String, uri: String) = withContext(Dispatchers.IO) {
        File(path).copyTo(fileOf(uri), overwrite = true)
        Unit
    }

    override suspend fun copyFromUri(uri: String, path: String) = withContext(Dispatchers.IO) {
        fileOf(uri).copyTo(File(path), overwrite = true)
        Unit
    }

    override fun deleteFile(path: String) {
        File(path).delete()
    }

    override fun dataDir(name: String): String = File(dataDir, name).apply { mkdirs() }.path

    override fun cacheDir(name: String): String = File(cacheDir, name).apply { mkdirs() }.path

    override suspend fun tempFile(purpose: String, extension: String): String = withContext(Dispatchers.IO) {
        val dir = File(cacheDir, "core/$purpose").apply { mkdirs() }
        File.createTempFile(purpose, ".$extension", dir).path
    }

    private fun fileOf(uri: String): File = if (uri.startsWith("file:")) File(java.net.URI(uri)) else File(uri)

    /** Desktops are taken as unmetered (Wi-Fi or Ethernet). */
    override val unmeteredNetwork: StateFlow<Boolean> = MutableStateFlow(true)

    /** Desktops have no share sheet: copied, to paste where it should go. */
    override fun shareText(text: String) {
        copyText(text)
        toast(Res.string.platform_copied)
    }
}
