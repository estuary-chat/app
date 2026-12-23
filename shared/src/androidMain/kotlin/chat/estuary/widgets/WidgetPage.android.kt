package chat.estuary.widgets

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.os.Message
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import chat.estuary.platform.AndroidContext
import chat.estuary.resources.Res
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream

/*
 * Android: the host page is served by the app itself at https://appassets.androidplatform.net
 * (WebViewAssetLoader: a real https origin, nothing leaves the device), and talks to the app
 * through a web message listener that only that origin, in the top frame, gets: the widget's own
 * frame (another origin) never sees it.
 */

private const val HOST = "appassets.androidplatform.net"
private const val HOST_ORIGIN = "https://$HOST"
private const val HOST_PATH = "/widget/host.html"
private const val LISTENER = "estuaryHost"
private const val READY = "estuary:ready"

actual fun widgetParentUrl(): String = HOST_ORIGIN + HOST_PATH

actual fun createWidgetPage(url: String, bridge: WidgetBridge, onOpenLink: (String) -> Unit, inDialog: Boolean): WidgetPage =
    AndroidWidgetPage(AndroidContext.app, url, bridge, onOpenLink)

private class AndroidWidgetPage(
    app: Context,
    url: String,
    private val bridge: WidgetBridge,
    private val onOpenLink: (String) -> Unit,
) : WidgetPage {
    private val app = app.applicationContext

    // The web view outlives the screens that show it (it's kept while the extension is open), so
    // it holds the activity only while one shows it.
    private val context = MutableContextWrapper(this.app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var proxy: JavaScriptReplyProxy? = null
    private val held = ArrayDeque<String>()

    /** Why it can't be shown, if so (no web view on the device, or one too old). */
    private var failure by mutableStateOf<String?>(null)
    private val webView: WebView? = try {
        create(url)
    } catch (e: Exception) {
        failure = e.message ?: e.toString()
        null
    }

    init {
        scope.launch {
            bridge.toWidget.collect { text ->
                val ready = proxy
                if (ready == null) held.addLast(text) else ready.postMessage(text)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun create(url: String): WebView {
        check(WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            "This device's Android System WebView is too old: update it from the Play Store"
        }
        val loader = WebViewAssetLoader.Builder()
            .setDomain(HOST)
            .addPathHandler("/widget/") { path ->
                if ("/widget/$path" != HOST_PATH) {
                    null
                } else {
                    // On the web view's own thread, not the UI's.
                    val page = runBlocking { Res.readBytes("files/widget/host.html") }
                    WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(page)).apply {
                        responseHeaders = mapOf("Cache-Control" to "no-store")
                    }
                }
            }
            .build()
        val view = WebView(context)
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = true
            setGeolocationEnabled(false)
            // New windows (target=_blank, window.open) are caught and opened outside.
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
        }
        // The widget is in a frame of another site than the host page: without these, every
        // widget that signs in (keeps a cookie) would be signed out at once.
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
        view.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)

            // The top frame stays on the host page; the widget's frame goes where it likes.
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return false
                val target = request.url.toString()
                if (target.startsWith(HOST_ORIGIN + HOST_PATH)) return false
                onOpenLink(target)
                return true
            }

            // The web view's renderer died (or was killed for memory): this page is done.
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                failure = "the page stopped"
                proxy = null
                (view.parent as? ViewGroup)?.removeView(view)
                view.destroy()
                return true
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                // A throwaway view only to learn where the new window was going.
                val catcher = WebView(view.context)
                catcher.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        onOpenLink(request.url.toString())
                        view.destroy()
                        return true
                    }
                }
                (resultMsg.obj as WebView.WebViewTransport).webView = catcher
                resultMsg.sendToTarget()
                return true
            }

            // No camera, microphone or location for extensions.
            override fun onPermissionRequest(request: PermissionRequest) = request.deny()

            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) =
                callback.invoke(origin, false, false)
        }
        WebViewCompat.addWebMessageListener(view, LISTENER, setOf(HOST_ORIGIN)) { _, message, _, isMainFrame, reply ->
            if (!isMainFrame) return@addWebMessageListener
            val text = message.data ?: return@addWebMessageListener
            if (text == READY) {
                // The host page (re)started: messages go to it from now on. Started over after
                // it had begun, the widget gets a fresh session (and none of the old one's).
                val again = proxy != null
                proxy = reply
                if (again) {
                    held.clear()
                    bridge.restarted()
                } else {
                    while (held.isNotEmpty()) reply.postMessage(held.removeFirst())
                }
            } else {
                bridge.fromWidget(text)
            }
        }
        view.loadUrl(widgetHostAddress(url))
        return view
    }

    @Composable
    override fun Show(modifier: Modifier) {
        val view = webView
        val failed = failure
        if (view == null || failed != null) {
            Box(modifier, contentAlignment = Alignment.Center) {
                Text(failed.orEmpty(), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(24.dp))
            }
            return
        }
        AndroidView(
            factory = { activity ->
                context.baseContext = activity
                // A holder of its own, so a place giving the page up never takes it from the next.
                FrameLayout(activity).also { holder ->
                    (view.parent as? ViewGroup)?.removeView(view)
                    holder.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                }
            },
            onRelease = { holder ->
                if (view.parent === holder) {
                    holder.removeView(view)
                    context.baseContext = app
                }
            },
            modifier = modifier,
        )
    }

    override fun reload() {
        webView?.reload()
    }

    override fun close() {
        scope.cancel()
        proxy = null
        held.clear()
        webView?.let { view ->
            if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                WebViewCompat.removeWebMessageListener(view, LISTENER)
            }
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
        }
        context.baseContext = app
    }
}

/** Android's web view is a view among the app's: its pop-ups (windows of their own) show over it. */
actual val widgetPagesCoverPopups: Boolean = false
