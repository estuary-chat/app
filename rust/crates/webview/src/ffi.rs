//! macOS: the C functions the app calls (JNA). Each only queues its work on the main thread (AppKit's,
//! which Java's AWT runs its event loop on) and returns; what happens is told through the callback.

use std::{
    ffi::{CStr, CString, c_char, c_void},
    sync::OnceLock,
};

use crate::view::{self, Spec};

/// What the app hears: view id, kind ([`view::MESSAGE`], [`view::OPEN`], [`view::FAILED`]), text.
pub type Callback = extern "C" fn(id: u64, kind: i32, text: *const c_char);

static CALLBACK: OnceLock<Callback> = OnceLock::new();

fn tell(id: u64, kind: i32, text: &str) {
    if let (Some(callback), Ok(text)) = (CALLBACK.get(), CString::new(text.replace('\0', ""))) {
        callback(id, kind, text.as_ptr());
    }
}

#[repr(C)]
struct DispatchQueue {
    _opaque: [u8; 0],
}

unsafe extern "C" {
    static _dispatch_main_q: DispatchQueue;
    fn dispatch_async_f(queue: *const DispatchQueue, context: *mut c_void, work: extern "C" fn(*mut c_void));
}

type Job = Box<dyn FnOnce() + Send>;

/// Runs [job] on the main thread, between AppKit's own work.
fn run(job: impl FnOnce() + Send + 'static) {
    extern "C" fn work(context: *mut c_void) {
        let job = unsafe { Box::from_raw(context as *mut Job) };
        // A panic stays here instead of unwinding into AppKit.
        let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(job));
    }
    let job: Box<Job> = Box::new(Box::new(job));
    unsafe { dispatch_async_f(&raw const _dispatch_main_q, Box::into_raw(job) as *mut c_void, work) };
}

unsafe fn text(pointer: *const c_char) -> Option<String> {
    if pointer.is_null() {
        return None;
    }
    unsafe { CStr::from_ptr(pointer) }.to_str().ok().map(str::to_owned)
}

/// Keeps [callback] for everything the views tell the app. 0: ready.
#[unsafe(no_mangle)]
pub extern "C" fn estuary_webview_start(callback: Callback) -> i32 {
    let _ = CALLBACK.set(callback);
    view::set_tell(tell);
    0
}

/// Makes view [id] in [parent] (the NSWindow) showing [url], at the given physical pixels of the
/// window's content. See [`Spec`] for the rest.
///
/// # Safety
/// The strings must be valid NUL-terminated UTF-8 (or null, then nothing happens).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn estuary_webview_create(
    id: u64,
    parent: u64,
    url: *const c_char,
    host: *const c_char,
    secret: *const c_char,
    data_dir: *const c_char,
    x: i32,
    y: i32,
    width: u32,
    height: u32,
) {
    let (Some(url), Some(host), Some(secret), Some(data_dir)) =
        (unsafe { text(url) }, unsafe { text(host) }, unsafe { text(secret) }, unsafe { text(data_dir) })
    else {
        return;
    };
    let place = (x, y, width, height);
    run(move || view::create(Spec { id, parent, url, host, secret, data_dir, place, visible: true }));
}

/// Moves view [id] to these physical pixels of the window's content.
#[unsafe(no_mangle)]
pub extern "C" fn estuary_webview_bounds(id: u64, x: i32, y: i32, width: u32, height: u32) {
    run(move || view::set_place(id, (x, y, width, height)));
}

#[unsafe(no_mangle)]
pub extern "C" fn estuary_webview_visible(id: u64, visible: i32) {
    run(move || view::set_visible(id, visible != 0));
}

/// Runs [script] in the host page (top frame only).
///
/// # Safety
/// [script] must be valid NUL-terminated UTF-8.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn estuary_webview_eval(id: u64, script: *const c_char) {
    let Some(script) = (unsafe { text(script) }) else {
        return;
    };
    run(move || view::eval(id, &script));
}

#[unsafe(no_mangle)]
pub extern "C" fn estuary_webview_reload(id: u64) {
    run(move || view::reload(id));
}

/// Closes view [id] for good.
#[unsafe(no_mangle)]
pub extern "C" fn estuary_webview_destroy(id: u64) {
    run(move || view::destroy(id));
}
