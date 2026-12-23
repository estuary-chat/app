package chat.estuary.widgets

// The system's own web view in the app's window (EmbeddedWidgetPage); the system browser where
// that can't run here (BrowserWidgetPage).
actual fun createWidgetPage(url: String, bridge: WidgetBridge, onOpenLink: (String) -> Unit, inDialog: Boolean): WidgetPage =
    if (NativeWebViews.available) EmbeddedWidgetPage(url, bridge, onOpenLink, inDialog) else BrowserWidgetPage(url, bridge, onOpenLink)

// The host page from the app's own loopback listener (WidgetHostServer), started on first use.
actual fun widgetParentUrl(): String = WidgetHostServer.address

actual val widgetPagesCoverPopups: Boolean get() = NativeWebViews.available
