package chat.estuary.platform

import android.content.ComponentCallbacks
import android.content.res.Configuration
import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.InputDevice
import androidx.compose.runtime.mutableStateOf
import chat.estuary.resources.event_no_app
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import android.net.NetworkCapabilities
import android.net.Network
import android.net.ConnectivityManager
import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Intent
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import chat.estuary.resources.Res
import chat.estuary.resources.media_no_app
import kotlinx.coroutines.withContext
import java.io.File
import android.net.Uri
import chat.estuary.links.ExternalLinks
import android.os.Bundle
import android.os.PersistableBundle
import android.widget.Toast
import chat.estuary.ui.common.UiText
import chat.estuary.ui.common.load
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

/**
 * [Platform] on Android. Apps (share sheet, …) open over the activity in front, so they stay in
 * the app's task; toasts and the clipboard need only the application.
 */
class AndroidPlatform(private val app: Application, private val scope: CoroutineScope) : Platform {
    override val systemName: String =
        "Android ${android.os.Build.VERSION.RELEASE} (${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL})"

    private var resumed = WeakReference<Activity>(null)

    /** The activity in front, else the application (activities started from it need a new task). */
    val foreground: Context get() = resumed.get() ?: app

    // What's connected now, as snapshot state: screens read it in composition and follow it.
    private val externalPointer = mutableStateOf(false)
    private val otherPointer = mutableStateOf(false)
    private val desktopScreen = mutableStateOf(false)
    private val keyboard = mutableStateOf(false)

    /**
     * The desktop's UI: a mouse or touchpad plugged in or paired (USB, Bluetooth: DeX, desktop
     * windowing on a monitor, a mouse on the phone), or any pointer while the app is on a desktop
     * screen (Samsung DeX, or a display other than the phone's own: Smart Connect, whose pointer
     * from a PC is a virtual device). Phones carry built-in "mice" of their own (Samsung's
     * `sec_touchpad` for DeX's touchpad mode, virtual ones apps make): counted alone, they gave
     * some phones the desktop's UI, rail and all.
     */
    override val mouseAndKeyboard: Boolean
        get() = externalPointer.value || (otherPointer.value && desktopScreen.value)

    /** A hardware keyboard, as the system sees it (its configuration's keyboard, not hidden). */
    override val hardwareKeyboard: Boolean get() = keyboard.value

    override val touch: Boolean get() = true

    private fun findPointer() {
        var external = false
        var other = false
        for (id in InputDevice.getDeviceIds()) {
            val device = InputDevice.getDevice(id) ?: continue
            // A mouse or a touchpad that moves a pointer (both report SOURCE_MOUSE; a touchpad alone
            // is a gesture pad, as on game controllers); not a pen, a touch screen or a controller
            // that also reports itself as one.
            val pointing = device.isEnabled && device.supportsSource(InputDevice.SOURCE_MOUSE) &&
                !device.supportsSource(InputDevice.SOURCE_STYLUS) && !device.supportsSource(InputDevice.SOURCE_TOUCHSCREEN) &&
                !device.supportsSource(InputDevice.SOURCE_GAMEPAD) && !device.supportsSource(InputDevice.SOURCE_JOYSTICK)
            if (!pointing) continue
            if (device.isExternal) external = true else other = true
        }
        externalPointer.value = external
        otherPointer.value = other
    }

    /**
     * Whether [activity] is on a desktop screen: Samsung DeX (its own flag in the configuration),
     * or a display other than the built-in one (Smart Connect, Ready For, DeX on a monitor,
     * Android's connected displays). Called as it resumes and when its configuration changes.
     */
    fun screenChanged(activity: Activity) {
        desktopScreen.value = samsungDex(activity.resources.configuration) ||
            (activity.display?.displayId ?: Display.DEFAULT_DISPLAY) != Display.DEFAULT_DISPLAY
    }

    /** Samsung's way to tell DeX is on: fields its Configuration has, read by reflection. */
    private fun samsungDex(config: Configuration): Boolean = runCatching {
        val type = Configuration::class.java
        type.getField("semDesktopModeEnabled").getInt(config) == type.getField("SEM_DESKTOP_MODE_ENABLED").getInt(null)
    }.getOrDefault(false)

    private fun readKeyboard(config: Configuration) {
        keyboard.value = config.keyboard == Configuration.KEYBOARD_QWERTY &&
            config.hardKeyboardHidden != Configuration.HARDKEYBOARDHIDDEN_YES
    }

    /**
     * Starts following mice and keyboards. Called from [Application.onCreate], not the constructor:
     * this is made as a field of the application, before Android gives the application its
     * context, and services or resources asked for then throw (0.8.0 crashed at every start).
     */
    fun start() {
        // Mice and keyboards coming and going.
        app.getSystemService(InputManager::class.java)?.registerInputDeviceListener(
            object : InputManager.InputDeviceListener {
                override fun onInputDeviceAdded(deviceId: Int) = findPointer()
                override fun onInputDeviceRemoved(deviceId: Int) = findPointer()
                override fun onInputDeviceChanged(deviceId: Int) = findPointer()
            },
            Handler(Looper.getMainLooper()),
        )
        findPointer()
        readKeyboard(app.resources.configuration)
        app.registerComponentCallbacks(object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) = readKeyboard(newConfig)

            @Deprecated("Deprecated in Java")
            override fun onLowMemory() = Unit
        })
    }

    init {
        // Needs no context yet (see [start]).
        AndroidContext.app = app
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                resumed = WeakReference(activity)
                screenChanged(activity)
            }

            override fun onActivityPaused(activity: Activity) {
                if (resumed.get() === activity) resumed = WeakReference(null)
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    override fun toast(text: UiText, long: Boolean) {
        scope.launch(Dispatchers.Main.immediate) {
            Toast.makeText(app, text.load(), if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
        }
    }

    override fun copyText(text: String, label: String, sensitive: Boolean) {
        val clip = ClipData.newPlainText(label, text)
        if (sensitive) {
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        app.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
    }

    override fun clipboardText(): String? =
        app.getSystemService(ClipboardManager::class.java)?.primaryClip
            ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()

    /**
     * A picture or file copied (DeX's file manager, a screenshot), for Ctrl+V with a hardware
     * keyboard to send it. Only the clip's description is read here: no "pasted" notice yet.
     */
    override fun clipboardHasFiles(): Boolean {
        val description = app.getSystemService(ClipboardManager::class.java)?.primaryClipDescription ?: return false
        return (0 until description.mimeTypeCount).any { i ->
            val type = description.getMimeType(i)
            !type.startsWith("text/") && type != ClipDescription.MIMETYPE_TEXT_INTENT
        }
    }

    /** The copied files' `content:` URIs (the system lets the app that pastes read them). */
    override suspend fun clipboardFiles(): List<String> {
        val clip = app.getSystemService(ClipboardManager::class.java)?.primaryClip ?: return emptyList()
        return (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri?.toString() }
    }

    override fun shareText(text: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        startOverApp(Intent.createChooser(send, null))
    }

    override fun openInBrowser(url: String) {
        ExternalLinks.openInBrowser(resumed.get() ?: app, Uri.parse(url))
    }

    override fun openFile(path: String, mimeType: String?) {
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uriFor(path), mimeType ?: "application/octet-stream")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // Not through a chooser: Android's own picker asks "Just once" or "Always" (or opens the
        // app chosen with Always, or the only one).
        try {
            startOverApp(intent)
        } catch (_: ActivityNotFoundException) {
            toast(Res.string.media_no_app)
        }
    }

    override fun shareFile(path: String, mimeType: String?) {
        val intent = Intent(Intent.ACTION_SEND)
            .setType(mimeType ?: "application/octet-stream")
            .putExtra(Intent.EXTRA_STREAM, uriFor(path))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startOverApp(Intent.createChooser(intent, null))
    }

    override suspend fun saveToDevice(path: String, mimeType: String?, filename: String?): Boolean = withContext(Dispatchers.IO) {
        val mime = mimeType ?: "application/octet-stream"
        val (collection, folder) = when {
            mime.startsWith("image/") ->
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_PICTURES
            mime.startsWith("video/") ->
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_MOVIES
            mime.startsWith("audio/") ->
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_MUSIC
            else -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_DOWNLOADS
        }
        val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.let { ".$it" }.orEmpty()
        val name = filename?.takeIf { it.isNotBlank() } ?: "Estuary_${System.currentTimeMillis()}$extension"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/Estuary")
        }
        val resolver = app.contentResolver
        val uri = resolver.insert(collection, values) ?: return@withContext false
        resolver.openOutputStream(uri)?.use { out -> File(path).inputStream().use { it.copyTo(out) } } != null
    }

    override val unmeteredNetwork: StateFlow<Boolean> by lazy {
        val state = MutableStateFlow(false)
        app.getSystemService(ConnectivityManager::class.java)?.let { manager ->
            state.value = manager.getNetworkCapabilities(manager.activeNetwork)?.unmetered() == true
            manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    state.value = capabilities.unmetered()
                }

                override fun onLost(network: Network) {
                    state.value = false
                }
            })
        }
        state.asStateFlow()
    }

    private fun NetworkCapabilities.unmetered() =
        hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
            hasCapability(NetworkCapabilities.NET_CAPABILITY_TEMPORARILY_NOT_METERED)

    override suspend fun copyToUri(path: String, uri: String) = withContext(Dispatchers.IO) {
        val output = app.contentResolver.openOutputStream(Uri.parse(uri), "wt") ?: throw java.io.IOException("cannot write the file")
        output.use { out -> File(path).inputStream().use { it.copyTo(out) } }
        Unit
    }

    override suspend fun copyFromUri(uri: String, path: String) = withContext(Dispatchers.IO) {
        val input = app.contentResolver.openInputStream(Uri.parse(uri)) ?: throw java.io.IOException("cannot read the file")
        input.use { inp -> File(path).outputStream().use { inp.copyTo(it) } }
        Unit
    }

    override fun deleteFile(path: String) {
        File(path).delete()
    }

    override fun dataDir(name: String): String = File(app.filesDir, name).apply { mkdirs() }.path

    override fun cacheDir(name: String): String = File(app.cacheDir, name).apply { mkdirs() }.path

    override suspend fun tempFile(purpose: String, extension: String): String = withContext(Dispatchers.IO) {
        val dir = File(app.cacheDir, "core/$purpose").apply { mkdirs() }
        File.createTempFile(purpose, ".$extension", dir).path
    }

    /** A content URI other apps may read for one of the app's files (see the FileProvider paths). */
    private fun uriFor(path: String): Uri = FileProvider.getUriForFile(app, "${app.packageName}.files", File(path))

    override suspend fun openSignInPage(url: String): Boolean = try {
        val context: Context = resumed.get() ?: return false
        androidx.browser.customtabs.CustomTabsIntent.Builder().build().launchUrl(context, Uri.parse(url))
        true
    } catch (_: android.content.ActivityNotFoundException) {
        false
    }

    override fun openLink(url: String) {
        try {
            startOverApp(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: android.content.ActivityNotFoundException) {
            toast(Res.string.event_no_app)
        }
    }

    override fun openMap(latitude: Double?, longitude: Double?, label: String?) {
        val name = label?.let { "(" + Uri.encode(it) + ")" }.orEmpty()
        val geo = if (latitude != null && longitude != null) {
            "geo:$latitude,$longitude?q=$latitude,$longitude$name"
        } else {
            "geo:0,0?q=" + Uri.encode(label.orEmpty())
        }
        try {
            startOverApp(Intent.createChooser(Intent(Intent.ACTION_VIEW, Uri.parse(geo)), null))
        } catch (_: android.content.ActivityNotFoundException) {
            openInBrowser(osmUrl(latitude, longitude, label))
        }
    }

    override fun dial(number: String) {
        val _ = runCatching { startOverApp(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(number)))) }
    }

    override fun addToContacts(name: String, phones: List<String>) {
        val intent = Intent(android.provider.ContactsContract.Intents.Insert.ACTION)
            .setType(android.provider.ContactsContract.RawContacts.CONTENT_TYPE)
            .putExtra(android.provider.ContactsContract.Intents.Insert.NAME, name)
        phones.getOrNull(0)?.let { intent.putExtra(android.provider.ContactsContract.Intents.Insert.PHONE, it) }
        phones.getOrNull(1)?.let { intent.putExtra(android.provider.ContactsContract.Intents.Insert.SECONDARY_PHONE, it) }
        phones.getOrNull(2)?.let { intent.putExtra(android.provider.ContactsContract.Intents.Insert.TERTIARY_PHONE, it) }
        val _ = runCatching { startOverApp(intent) }
    }

    override fun addToCalendar(title: String, startMs: Long, endMs: Long?, place: String?, details: String?) {
        val intent = Intent(Intent.ACTION_INSERT, android.provider.CalendarContract.Events.CONTENT_URI)
            .putExtra(android.provider.CalendarContract.Events.TITLE, title)
            .putExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, startMs)
            .putExtra(android.provider.CalendarContract.EXTRA_EVENT_END_TIME, endMs ?: (startMs + 60 * 60 * 1000))
            .apply {
                place?.let { putExtra(android.provider.CalendarContract.Events.EVENT_LOCATION, it) }
                details?.let { putExtra(android.provider.CalendarContract.Events.DESCRIPTION, it) }
            }
        try {
            startOverApp(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            toast(Res.string.event_no_app)
        }
    }

    /** Starts [intent] over the activity in front, else in a task of its own. */
    private fun startOverApp(intent: Intent) {
        val context: Context = resumed.get() ?: app.also { intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        context.startActivity(intent)
    }
}
