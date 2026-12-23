//! The web views themselves, on the one thread that makes them (the helper's or macOS's main
//! thread): what a page may do, and what the app hears of it ([`set_tell`]).
//!
//! What a page may send the app is checked here: only from the host page (its address, where the
//! system says which page sent it) and only with the view's secret, which the host page has in
//! its address's fragment and the widget's frame (another origin) can't read. Message contents
//! are never logged.

use std::{cell::RefCell, collections::HashMap, path::PathBuf, sync::OnceLock};

use wry::{
    NewWindowResponse, PermissionResponse, Rect, WebContext, WebView, WebViewBuilder,
    dpi::{PhysicalPosition, PhysicalSize},
    http::Request,
    raw_window_handle::{HandleError, HasWindowHandle, RawWindowHandle, WindowHandle},
};

/// A message from the host page (secret checked and taken off).
pub const MESSAGE: i32 = 1;
/// An address the page wants opened: for the browser.
pub const OPEN: i32 = 2;
/// The view couldn't be made: why.
pub const FAILED: i32 = 3;

/// Where views tell the app things: view id, kind ([`MESSAGE`], [`OPEN`], [`FAILED`]), text.
pub type Tell = fn(u64, i32, &str);

static TELL: OnceLock<Tell> = OnceLock::new();

/// Sets where views tell the app things; once, before the first view.
pub fn set_tell(tell: Tell) {
    let _ = TELL.set(tell);
}

fn tell(id: u64, kind: i32, text: &str) {
    if let Some(tell) = TELL.get() {
        tell(id, kind, text);
    }
}

/// A view and where it was last put (x, y, width, height in physical pixels).
struct Placed {
    view: WebView,
    place: (i32, i32, u32, u32),
}

thread_local! {
    // Only ever used on the web views' thread.
    static VIEWS: RefCell<HashMap<u64, Placed>> = RefCell::new(HashMap::new());
    static CONTEXT: RefCell<Option<WebContext>> = const { RefCell::new(None) };
}

/// The app's window, as the system knows it.
struct Parent(RawWindowHandle);

impl HasWindowHandle for Parent {
    fn window_handle(&self) -> Result<WindowHandle<'_>, HandleError> {
        // The app keeps the window open while its views live.
        Ok(unsafe { WindowHandle::borrow_raw(self.0) })
    }
}

/// Windows: the window's HWND (another process's: wry's own child window in it holds the view).
/// macOS: its NSWindow (its content view is the parent). Linux: its X11 window id.
pub fn parent_of(handle: u64) -> Option<RawWindowHandle> {
    #[cfg(windows)]
    {
        let hwnd = std::num::NonZeroIsize::new(handle as isize)?;
        Some(RawWindowHandle::Win32(wry::raw_window_handle::Win32WindowHandle::new(hwnd)))
    }
    #[cfg(target_os = "macos")]
    {
        use objc2::{msg_send, runtime::AnyObject};
        let window = std::ptr::NonNull::new(handle as *mut AnyObject)?;
        let view: *mut AnyObject = unsafe { msg_send![window.as_ref(), contentView] };
        let view = std::ptr::NonNull::new(view)?.cast();
        Some(RawWindowHandle::AppKit(wry::raw_window_handle::AppKitWindowHandle::new(view)))
    }
    #[cfg(target_os = "linux")]
    {
        if handle == 0 {
            return None;
        }
        Some(RawWindowHandle::Xlib(wry::raw_window_handle::XlibWindowHandle::new(handle as _)))
    }
}

/// Physical pixels of the window's content.
fn rect(x: i32, y: i32, width: u32, height: u32) -> Rect {
    Rect {
        position: PhysicalPosition::new(x, y).into(),
        size: PhysicalSize::new(width.max(1), height.max(1)).into(),
    }
}

/// Only web addresses: anything else a page tries to open (a `file:` path, another app's
/// scheme) goes nowhere.
pub fn is_web(url: &str) -> bool {
    let lower = url.trim_start().to_ascii_lowercase();
    lower.starts_with("https://") || lower.starts_with("http://")
}

/// A view to make.
pub struct Spec {
    pub id: u64,
    /// The app's window (see [`parent_of`]).
    pub parent: u64,
    pub url: String,
    /// The host page's address without its fragment.
    pub host: String,
    /// What the host page puts before each message.
    pub secret: String,
    /// Where the engine keeps its data.
    pub data_dir: String,
    /// Where, in physical pixels of the window's content: x, y, width, height.
    pub place: (i32, i32, u32, u32),
    pub visible: bool,
}

/// Makes a view; [`FAILED`] if it can't.
pub fn create(spec: Spec) {
    let Spec { id, parent, url, host, secret, data_dir, place, visible } = spec;
    let bounds = rect(place.0, place.1, place.2, place.3);
    let Some(handle) = parent_of(parent) else {
        tell(id, FAILED, "no window to show it in");
        return;
    };
    let parent = Parent(handle);
    let prefix = format!("{secret}\n");
    let built = CONTEXT.with(|context| {
        let mut context = context.borrow_mut();
        let context = context.get_or_insert_with(|| WebContext::new(Some(PathBuf::from(&data_dir))));
        WebViewBuilder::new_with_web_context(context)
            .with_url(url)
            .with_bounds(bounds)
            .with_visible(visible)
            .with_focused(false)
            .with_devtools(false)
            .with_clipboard(true)
            .with_hotkeys_zoom(false)
            .with_back_forward_navigation_gestures(false)
            .with_ipc_handler(move |request: Request<String>| {
                // The page that sent it, where the system says (the host page has no fragment
                // here); and the secret only the host page knows.
                if !request.uri().to_string().starts_with(&host) {
                    return;
                }
                if let Some(message) = request.body().strip_prefix(prefix.as_str()) {
                    tell(id, MESSAGE, message);
                }
            })
            .with_new_window_req_handler(move |url, _features| {
                if is_web(&url) {
                    tell(id, OPEN, &url);
                }
                NewWindowResponse::Deny
            })
            // The host page and the widget's frame load web pages only.
            .with_navigation_handler(|url| is_web(&url) || url.starts_with("about:") || url.starts_with("blob:"))
            // No camera, microphone, location or the like for widgets.
            .with_permission_handler(|_| PermissionResponse::Deny)
            .build_as_child(&parent)
    });
    match built {
        Ok(view) => VIEWS.with(|views| {
            views.borrow_mut().insert(id, Placed { view, place });
        }),
        Err(error) => tell(id, FAILED, &error.to_string()),
    }
}

fn with_view(id: u64, action: impl FnOnce(&WebView)) {
    VIEWS.with(|views| {
        if let Some(placed) = views.borrow().get(&id) {
            action(&placed.view);
        }
    });
}

/// Moves view [id] to x, y, width, height (physical pixels of the window's content).
pub fn set_place(id: u64, place: (i32, i32, u32, u32)) {
    VIEWS.with(|views| {
        if let Some(placed) = views.borrow_mut().get_mut(&id) {
            placed.place = place;
            let _ = placed.view.set_bounds(rect(place.0, place.1, place.2, place.3));
        }
    });
}

pub fn set_visible(id: u64, visible: bool) {
    VIEWS.with(|views| {
        if let Some(placed) = views.borrow().get(&id) {
            let _ = placed.view.set_visible(visible);
            // Windows: shown again, WebView2 could keep what it last drew (or nothing) until
            // resized, so it's resized by a pixel and back.
            #[cfg(windows)]
            if visible {
                let (x, y, width, height) = placed.place;
                let _ = placed.view.set_bounds(rect(x, y, width, height.saturating_sub(1).max(1)));
                let _ = placed.view.set_bounds(rect(x, y, width, height));
            }
        }
    });
}

/// Runs [script] in the host page (top frame only).
pub fn eval(id: u64, script: &str) {
    with_view(id, |view| {
        let _ = view.evaluate_script(script);
    });
}

pub fn reload(id: u64) {
    with_view(id, |view| {
        let _ = view.reload();
    });
}

/// Closes view [id] for good.
pub fn destroy(id: u64) {
    let view = VIEWS.with(|views| views.borrow_mut().remove(&id));
    drop(view);
}

/// Closes every view (the helper is ending).
pub fn destroy_all() {
    let views: Vec<Placed> = VIEWS.with(|views| views.borrow_mut().drain().map(|(_, placed)| placed).collect());
    drop(views);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_web_addresses_open() {
        assert!(is_web("https://example.org/"));
        assert!(is_web("HTTP://example.org/"));
        assert!(!is_web("file:///etc/passwd"));
        assert!(!is_web("javascript:alert(1)"));
        assert!(!is_web("ms-settings:"));
    }
}
