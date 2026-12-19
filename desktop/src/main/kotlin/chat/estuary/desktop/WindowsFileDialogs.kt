package chat.estuary.desktop

import chat.estuary.platform.FileFilter
import chat.estuary.platform.NativeFileDialogs
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.platform.win32.Guid.GUID
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.Ole32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WTypes
import com.sun.jna.platform.win32.WinBase
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.awt.EventQueue
import java.awt.Frame
import java.awt.KeyboardFocusManager
import java.awt.Toolkit
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue

/**
 * Windows' own file dialogs, as Explorer shows them (IFileOpenDialog and IFileSaveDialog, through
 * COM): AWT's FileDialog is the old Windows 95-era one, and ignores filters there. The dialogs run
 * on one thread of their own ([DialogThread]) while the window they belong to keeps drawing;
 * anything that goes wrong gives `null`, and the app shows AWT's instead.
 */
internal object WindowsFileDialogs : NativeFileDialogs {
    override fun open(title: String, multiple: Boolean, filter: FileFilter?): List<File>? = open(title, multiple, filter, fileName = null)

    /** [open], with [fileName] in the name box to start with (the tests'). */
    internal fun open(title: String, multiple: Boolean, filter: FileFilter?, fileName: String?): List<File>? = modal { owner ->
        val dialog = create(CLSID_FILE_OPEN_DIALOG, IID_FILE_OPEN_DIALOG) ?: return@modal null
        try {
            val keep = ArrayList<Any>()
            dialog.call(SET_TITLE, WString(title))
            fileName?.let { dialog.call(SET_FILE_NAME, WString(it)) }
            filter?.let { setFileTypes(dialog, listOf(it.name to it.extensions.joinToString(";") { ext -> "*.$ext" }), keep) }
            val options = IntByReference()
            dialog.call(GET_OPTIONS, options)
            var wanted = options.value or FOS_FORCEFILESYSTEM or FOS_FILEMUSTEXIST or FOS_PATHMUSTEXIST
            if (multiple) wanted = wanted or FOS_ALLOWMULTISELECT
            dialog.call(SET_OPTIONS, wanted)
            when (val shown = dialog.call(SHOW, owner)) {
                ERROR_CANCELLED -> return@modal emptyList()
                else -> if (shown < 0) return@modal null
            }
            val results = PointerByReference()
            if (dialog.call(GET_RESULTS, results) < 0) return@modal null
            val array = ComObject(results.value)
            try {
                val count = IntByReference()
                array.call(ARRAY_GET_COUNT, count)
                (0 until count.value).mapNotNull { index ->
                    val item = PointerByReference()
                    if (array.call(ARRAY_GET_ITEM_AT, index, item) < 0) null else path(ComObject(item.value))
                }
            } finally {
                array.release()
            }
        } finally {
            dialog.release()
        }
    }

    override fun save(title: String, suggestedName: String): List<File>? = modal { owner ->
        val dialog = create(CLSID_FILE_SAVE_DIALOG, IID_FILE_SAVE_DIALOG) ?: return@modal null
        try {
            dialog.call(SET_TITLE, WString(title))
            dialog.call(SET_FILE_NAME, WString(suggestedName))
            // A name typed without its extension gets the suggested one.
            suggestedName.substringAfterLast('.', "").takeIf { it.isNotEmpty() }?.let { dialog.call(SET_DEFAULT_EXTENSION, WString(it)) }
            val options = IntByReference()
            dialog.call(GET_OPTIONS, options)
            dialog.call(SET_OPTIONS, options.value or FOS_FORCEFILESYSTEM or FOS_OVERWRITEPROMPT or FOS_PATHMUSTEXIST)
            when (val shown = dialog.call(SHOW, owner)) {
                ERROR_CANCELLED -> return@modal emptyList()
                else -> if (shown < 0) return@modal null
            }
            val result = PointerByReference()
            if (dialog.call(GET_RESULT, result) < 0) return@modal null
            listOfNotNull(path(ComObject(result.value)))
        } finally {
            dialog.release()
        }
    }

    /** A shell item's file path; releases the item. */
    private fun path(item: ComObject): File? = try {
        val name = PointerByReference()
        if (item.call(ITEM_GET_DISPLAY_NAME, SIGDN_FILESYSPATH, name) < 0) {
            null
        } else {
            try {
                File(name.value.getWideString(0))
            } finally {
                Ole32.INSTANCE.CoTaskMemFree(name.value)
            }
        }
    } finally {
        item.release()
    }

    /** The dialog's file types: (name, "*.jpg;*.png") pairs, kept alive in [keep] until it closes. */
    private fun setFileTypes(dialog: ComObject, types: List<Pair<String, String>>, keep: MutableList<Any>) {
        val specs = Memory(types.size * 2L * Native.POINTER_SIZE)
        types.forEachIndexed { index, (name, spec) ->
            val nameText = wide(name).also(keep::add)
            val specText = wide(spec).also(keep::add)
            specs.setPointer(index * 2L * Native.POINTER_SIZE, nameText)
            specs.setPointer((index * 2L + 1) * Native.POINTER_SIZE, specText)
        }
        keep += specs
        dialog.call(SET_FILE_TYPES, types.size, specs)
    }

    private fun wide(text: String): Memory = Memory((text.length + 1) * 2L).apply { setWideString(0, text) }

    private fun create(clsid: GUID, iid: GUID): ComObject? {
        val out = PointerByReference()
        val result = Ole32.INSTANCE.CoCreateInstance(clsid, null, WTypes.CLSCTX_INPROC_SERVER, iid, out)
        return if (result.toInt() < 0 || out.value == null) null else ComObject(out.value)
    }

    /**
     * Runs [show] on the [DialogThread], owned by the window in front; the caller (the UI thread,
     * usually) waits without stopping the windows from drawing.
     */
    private fun <T> modal(show: (owner: Pointer?) -> T?): T? {
        val owner = runCatching {
            val window = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
                ?: Frame.getFrames().firstOrNull { it.isVisible }
            window?.let { Native.getWindowPointer(it) }
        }.getOrNull()
        val done = CountDownLatch(1)
        var result: Result<T?> = Result.success(null)
        val loop = if (EventQueue.isDispatchThread()) Toolkit.getDefaultToolkit().systemEventQueue.createSecondaryLoop() else null
        if (!dialogThread.run {
                result = runCatching { show(owner) }
                done.countDown()
                loop?.exit()
            }
        ) {
            return null
        }
        // Returns at once if exit() came first.
        loop?.enter()
        done.await()
        return result.getOrNull()
    }

    /** Made with the first dialog. */
    private val dialogThread by lazy { DialogThread() }

    /**
     * The thread the dialogs run on: in COM's single-threaded apartment for as long as the app
     * runs, handling window messages between dialogs as a UI thread does. The shell does work of
     * its own after a dialog closes and calls back into this thread; with the apartment gone (a
     * thread per dialog), those calls fail and Windows ends the process. (A class, not an object:
     * the thread reads its fields while it's being made.)
     */
    private class DialogThread {
        private val tasks = LinkedBlockingQueue<() -> Unit>()
        private val wake: WinNT.HANDLE? = runCatching { Kernel32.INSTANCE.CreateEvent(null, false, false, null) }.getOrNull()

        @Volatile
        private var ready = false

        init {
            if (wake != null) {
                val started = CountDownLatch(1)
                Thread({
                    ready = Ole32.INSTANCE.CoInitializeEx(null, COINIT_APARTMENTTHREADED or COINIT_DISABLE_OLE1DDE).toInt() >= 0
                    started.countDown()
                    if (ready) pump()
                }, "file dialogs").apply { isDaemon = true }.start()
                started.await()
            }
        }

        /** Queues [task]; false if there's no thread to run it. */
        fun run(task: () -> Unit): Boolean {
            if (!ready) return false
            tasks.add(task)
            Kernel32.INSTANCE.SetEvent(wake)
            return true
        }

        private fun pump() {
            val message = WinUser.MSG()
            val handles = arrayOf(wake)
            while (true) {
                while (true) tasks.poll()?.invoke() ?: break
                Waits.INSTANCE.MsgWaitForMultipleObjects(1, handles, false, WinBase.INFINITE, QS_ALLINPUT)
                while (User32.INSTANCE.PeekMessage(message, null, 0, 0, PM_REMOVE)) {
                    User32.INSTANCE.TranslateMessage(message)
                    User32.INSTANCE.DispatchMessage(message)
                }
            }
        }

    }

    /** What JNA's User32 doesn't declare. */
    @Suppress("FunctionName")
    private interface Waits : StdCallLibrary {
        fun MsgWaitForMultipleObjects(count: Int, handles: Array<WinNT.HANDLE?>, waitAll: Boolean, milliseconds: Int, wakeMask: Int): Int

        companion object {
            val INSTANCE: Waits = Native.load("user32", Waits::class.java, W32APIOptions.DEFAULT_OPTIONS)
        }
    }

    private const val COINIT_APARTMENTTHREADED = 0x2
    private const val COINIT_DISABLE_OLE1DDE = 0x4
    private const val QS_ALLINPUT = 0x04FF
    private const val PM_REMOVE = 0x0001

    /** A COM interface pointer: its methods by their place in the vtable. */
    private class ComObject(val pointer: Pointer) {
        fun call(index: Int, vararg args: Any?): Int {
            val vtable = pointer.getPointer(0)
            val method = Function.getFunction(vtable.getPointer(index.toLong() * Native.POINTER_SIZE), Function.ALT_CONVENTION)
            return method.invokeInt(arrayOf(pointer, *args))
        }

        fun release() {
            call(RELEASE)
        }
    }

    private val CLSID_FILE_OPEN_DIALOG = GUID.fromString("{DC1C5A9C-E88A-4DDE-A5A1-60F82A20AEF7}")
    private val CLSID_FILE_SAVE_DIALOG = GUID.fromString("{C0B4E2F3-BA21-4773-8DBA-335EC946EB8B}")
    private val IID_FILE_OPEN_DIALOG = GUID.fromString("{D57C7288-D4AD-4768-BE02-9D969532D960}")
    private val IID_FILE_SAVE_DIALOG = GUID.fromString("{84BCCD23-5FDE-4CDB-AEA4-AF64B83D78AB}")

    // IUnknown, IModalWindow, IFileDialog, IFileOpenDialog (vtable order, shobjidl_core.h).
    private const val RELEASE = 2
    private const val SHOW = 3
    private const val SET_FILE_TYPES = 4
    private const val SET_OPTIONS = 9
    private const val GET_OPTIONS = 10
    private const val SET_FILE_NAME = 15
    private const val SET_TITLE = 17
    private const val GET_RESULT = 20
    private const val SET_DEFAULT_EXTENSION = 22
    private const val GET_RESULTS = 27

    // IShellItem and IShellItemArray.
    private const val ITEM_GET_DISPLAY_NAME = 5
    private const val ARRAY_GET_COUNT = 7
    private const val ARRAY_GET_ITEM_AT = 8

    private const val SIGDN_FILESYSPATH = 0x80058000.toInt()
    private const val FOS_OVERWRITEPROMPT = 0x2
    private const val FOS_FORCEFILESYSTEM = 0x40
    private const val FOS_ALLOWMULTISELECT = 0x200
    private const val FOS_PATHMUSTEXIST = 0x800
    private const val FOS_FILEMUSTEXIST = 0x1000

    /** HRESULT_FROM_WIN32(ERROR_CANCELLED): the user closed the dialog. */
    private const val ERROR_CANCELLED = 0x800704C7.toInt()
}
