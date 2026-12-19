package chat.estuary.desktop

import chat.estuary.platform.FileFilter
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.UUID

/**
 * Windows' file dialogs, shown for real: each test finds its own dialog by its title and presses
 * OK (or closes it) with window messages. Opt-in (ESTUARY_UI_TESTS=1), since a dialog flashes up.
 */
class WindowsFileDialogsTest {
    @Before
    fun onlyOnWindowsWhenAsked() {
        assumeTrue(DesktopPaths.isWindows && System.getenv("ESTUARY_UI_TESTS") == "1")
    }

    private val dir: File = Files.createTempDirectory("dialogs").toFile()

    /** Sends [message] to the dialog called [title] once it shows. */
    private fun answer(title: String, message: Int, wParam: Long) = Thread {
        repeat(100) {
            val window = User32.INSTANCE.FindWindow(null, title)
            if (window != null) {
                Thread.sleep(300)
                User32.INSTANCE.PostMessage(window, message, WinDef.WPARAM(wParam), WinDef.LPARAM(0))
                return@Thread
            }
            Thread.sleep(100)
        }
    }.apply { isDaemon = true; start() }

    @Test(timeout = 20_000)
    fun openReturnsTheChosenFile() {
        val file = dir.resolve("picture.png").apply { writeBytes(byteArrayOf(1)) }
        val title = "estuary-test-${UUID.randomUUID()}"
        answer(title, WM_COMMAND, IDOK)
        val chosen = WindowsFileDialogs.open(title, multiple = true, FileFilter("Pictures", setOf("png", "jpg")), fileName = file.path)
        assertEquals(listOf(file.canonicalFile), chosen?.map { it.canonicalFile })
    }

    @Test(timeout = 20_000)
    fun saveReturnsTheNamedFile() {
        val file = dir.resolve("backup.estuary")
        val title = "estuary-test-${UUID.randomUUID()}"
        answer(title, WM_COMMAND, IDOK)
        val chosen = WindowsFileDialogs.save(title, file.path)
        assertEquals(listOf(file.canonicalFile), chosen?.map { it.canonicalFile })
    }

    @Test(timeout = 20_000)
    fun closingIsCancelling() {
        val title = "estuary-test-${UUID.randomUUID()}"
        answer(title, WM_CLOSE, 0)
        assertEquals(emptyList<File>(), WindowsFileDialogs.open(title, multiple = false, filter = null))
    }

    private companion object {
        const val WM_COMMAND = 0x0111
        const val WM_CLOSE = 0x0010
        const val IDOK = 1L
    }
}
