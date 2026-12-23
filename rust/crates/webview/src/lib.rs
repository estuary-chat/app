//! The desktop app's web view for room widgets ("extensions"): the system's own engine (WebView2,
//! WKWebView, WebKitGTK, through wry) as a child of the app's window, placed over the part of the
//! window Compose keeps for it. Used only when a widget opens: on Linux it needs WebKitGTK, and a
//! computer without it must still start the app (which then opens widgets in the browser).
//!
//! - **Windows and Linux:** a helper program (`estuary-webview-host`, `main.rs`) the app runs,
//!   which puts its views in the app's window from outside (Windows allows a child window of
//!   another process's window, X11 any window's). In the app's own process, WebView2 brought the
//!   Java VM down (an exception WebView2 handles itself, raised while it's created, is fatal to
//!   the VM there), and GTK and WebKitGTK would share a process with Java's own GTK use; and if a
//!   view crashes, only the helper goes, and widgets carry on in the browser.
//! - **macOS:** a view can only be in its own process's windows, so the app loads this library
//!   (JNA) and the views run on the main thread ([`ffi`]).
//!
//! Either way, the views ([`view`]) are made and used on one thread, and what they say goes to
//! the app through [`view::set_tell`].

pub mod view;

#[cfg(target_os = "macos")]
pub mod ffi;
