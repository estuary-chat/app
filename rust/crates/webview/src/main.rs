//! `estuary-webview-host`: the desktop app's web views on Windows and Linux, in a process of their
//! own (see the library's docs for why). The app starts it when a widget first opens and talks to
//! it over standard input and output, one JSON object a line:
//!
//! - in, commands: `{"op":"create","id":1,"parent":…,"url":…,"host":…,"secret":…,"data_dir":…,
//!   "x":0,"y":0,"width":…,"height":…,"visible":false}`, then `bounds` (`id`, `x`, `y`, `width`,
//!   `height`), `visible` (`id`, `visible`), `eval` (`id`, `script`), `reload` and `destroy` (`id`);
//! - out, events: `{"event":"ready"}` once (or `unavailable` with a `reason`, and it ends), then
//!   `message` (`id`, `text`), `open` (`id`, `url`) and `failed` (`id`, `reason`).
//!
//! It ends when its input does (the app quit, or went). Message contents are never logged; what
//! goes to standard error says only what went wrong.

// No console window of its own (its input and output are the app's pipes all the same).
#![cfg_attr(windows, windows_subsystem = "windows")]

#[cfg(any(windows, target_os = "linux"))]
fn main() {
    host::main();
}

#[cfg(not(any(windows, target_os = "linux")))]
fn main() {
    eprintln!("estuary-webview-host: not used here (the app loads the library instead)");
    std::process::exit(2);
}

#[cfg(any(windows, target_os = "linux"))]
mod host {
    use std::{
        io::{BufRead, Write},
        sync::{Mutex, PoisonError},
    };

    use estuary_webview::view::{self, Spec};
    use serde::{Deserialize, Serialize};

    #[derive(Deserialize)]
    #[serde(tag = "op", rename_all = "snake_case")]
    enum Command {
        Create {
            id: u64,
            parent: u64,
            url: String,
            host: String,
            secret: String,
            data_dir: String,
            x: i32,
            y: i32,
            width: u32,
            height: u32,
            visible: bool,
        },
        Bounds {
            id: u64,
            x: i32,
            y: i32,
            width: u32,
            height: u32,
        },
        Visible {
            id: u64,
            visible: bool,
        },
        Eval {
            id: u64,
            script: String,
        },
        Reload {
            id: u64,
        },
        Destroy {
            id: u64,
        },
    }

    #[derive(Serialize)]
    #[serde(tag = "event", rename_all = "snake_case")]
    enum Event<'a> {
        Ready,
        Unavailable { reason: &'a str },
        Message { id: u64, text: &'a str },
        Open { id: u64, url: &'a str },
        Failed { id: u64, reason: &'a str },
    }

    static OUT: Mutex<()> = Mutex::new(());

    fn emit(event: &Event) {
        let Ok(mut line) = serde_json::to_vec(event) else {
            return;
        };
        line.push(b'\n');
        let _one_at_a_time = OUT.lock().unwrap_or_else(PoisonError::into_inner);
        let mut out = std::io::stdout().lock();
        // The app gone: nothing to tell, and the input ends too.
        let _ = out.write_all(&line).and_then(|()| out.flush());
    }

    fn tell(id: u64, kind: i32, text: &str) {
        emit(&match kind {
            view::MESSAGE => Event::Message { id, text },
            view::OPEN => Event::Open { id, url: text },
            _ => Event::Failed { id, reason: text },
        });
    }

    fn apply(command: Command) {
        match command {
            Command::Create { id, parent, url, host, secret, data_dir, x, y, width, height, visible } => {
                view::create(Spec { id, parent, url, host, secret, data_dir, place: (x, y, width, height), visible });
            }
            Command::Bounds { id, x, y, width, height } => view::set_place(id, (x, y, width, height)),
            Command::Visible { id, visible } => view::set_visible(id, visible),
            Command::Eval { id, script } => view::eval(id, &script),
            Command::Reload { id } => view::reload(id),
            Command::Destroy { id } => view::destroy(id),
        }
    }

    pub fn main() {
        view::set_tell(tell);
        if let Err(reason) = ui::init() {
            eprintln!("estuary-webview-host: can't show web views here: {reason}");
            emit(&Event::Unavailable { reason: &reason });
            std::process::exit(1);
        }
        let reading = std::thread::Builder::new().name("commands".into()).spawn(|| {
            for line in std::io::stdin().lock().lines() {
                let Ok(line) = line else {
                    break;
                };
                if line.trim().is_empty() {
                    continue;
                }
                match serde_json::from_str::<Command>(&line) {
                    Ok(command) => ui::run(move || apply(command)),
                    Err(error) => eprintln!("estuary-webview-host: a command it can't read ({})", what(&error)),
                }
            }
            // The app quit or went: so does this.
            ui::run(ui::quit);
        });
        if let Err(error) = reading {
            emit(&Event::Unavailable { reason: &error.to_string() });
            std::process::exit(1);
        }
        emit(&Event::Ready);
        ui::run_loop();
        view::destroy_all();
    }

    /// What was wrong with a command, in a word or two (not the command, which may carry a message).
    fn what(error: &serde_json::Error) -> &'static str {
        match error.classify() {
            serde_json::error::Category::Io => "input",
            serde_json::error::Category::Syntax => "not JSON",
            serde_json::error::Category::Data => "not a command",
            serde_json::error::Category::Eof => "cut short",
        }
    }

    /// Windows: the main thread, in a single-threaded COM apartment (WebView2 wants one), with a
    /// message loop; work from the commands' thread is posted to a message-only window of ours.
    #[cfg(windows)]
    mod ui {
        use std::{
            collections::VecDeque,
            panic::{AssertUnwindSafe, catch_unwind},
            sync::{
                Mutex, PoisonError,
                atomic::{AtomicIsize, Ordering},
            },
        };

        use windows::{
            Win32::{
                Foundation::{HWND, LPARAM, LRESULT, WPARAM},
                System::{
                    Com::{COINIT_APARTMENTTHREADED, CoInitializeEx},
                    LibraryLoader::GetModuleHandleW,
                },
                UI::{
                    HiDpi::{DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2, SetProcessDpiAwarenessContext},
                    WindowsAndMessaging::{
                        CreateWindowExW, DefWindowProcW, DispatchMessageW, GetMessageW, HWND_MESSAGE, MSG,
                        PostMessageW, PostQuitMessage, RegisterClassW, TranslateMessage, WINDOW_EX_STYLE,
                        WINDOW_STYLE, WM_APP, WNDCLASSW,
                    },
                },
            },
            core::w,
        };

        type Job = Box<dyn FnOnce() + Send>;

        static JOBS: Mutex<VecDeque<Job>> = Mutex::new(VecDeque::new());
        static WINDOW: AtomicIsize = AtomicIsize::new(0);
        const RUN: u32 = WM_APP + 1;

        pub fn init() -> Result<(), String> {
            unsafe {
                // Per-monitor aware (v2) for the whole process, before any window: Windows runs each
                // window procedure in its window's DPI mode, and in an unaware one it scaled every
                // move of a view by the display's scale (175%: a view put at y 120 went to 210).
                // WebView2 expects this of its host too; Java's windows are per-monitor aware.
                let _ = SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
                CoInitializeEx(None, COINIT_APARTMENTTHREADED).ok().map_err(|e| e.to_string())?;
                let module = GetModuleHandleW(None).map_err(|e| e.to_string())?;
                let class = WNDCLASSW {
                    lpfnWndProc: Some(window_proc),
                    hInstance: module.into(),
                    lpszClassName: w!("EstuaryWebViewHost"),
                    ..Default::default()
                };
                if RegisterClassW(&class) == 0 {
                    return Err("can't register its window class".into());
                }
                let window = CreateWindowExW(
                    WINDOW_EX_STYLE::default(),
                    w!("EstuaryWebViewHost"),
                    w!(""),
                    WINDOW_STYLE::default(),
                    0,
                    0,
                    0,
                    0,
                    Some(HWND_MESSAGE),
                    None,
                    Some(module.into()),
                    None,
                )
                .map_err(|e| e.to_string())?;
                WINDOW.store(window.0 as isize, Ordering::Release);
            }
            Ok(())
        }

        pub fn run(job: impl FnOnce() + Send + 'static) {
            JOBS.lock().unwrap_or_else(PoisonError::into_inner).push_back(Box::new(job));
            let window = WINDOW.load(Ordering::Acquire);
            let _ = unsafe { PostMessageW(Some(HWND(window as *mut _)), RUN, WPARAM(0), LPARAM(0)) };
        }

        pub fn quit() {
            unsafe { PostQuitMessage(0) };
        }

        pub fn run_loop() {
            let mut message = MSG::default();
            while unsafe { GetMessageW(&mut message, None, 0, 0) }.0 > 0 {
                unsafe {
                    let _ = TranslateMessage(&message);
                    DispatchMessageW(&message);
                }
            }
        }

        unsafe extern "system" fn window_proc(window: HWND, message: u32, wparam: WPARAM, lparam: LPARAM) -> LRESULT {
            if message == RUN {
                loop {
                    let job = JOBS.lock().unwrap_or_else(PoisonError::into_inner).pop_front();
                    let Some(job) = job else {
                        break;
                    };
                    // A panic stays here instead of unwinding through Windows.
                    let _ = catch_unwind(AssertUnwindSafe(job));
                }
                return LRESULT(0);
            }
            unsafe { DefWindowProcW(window, message, wparam, lparam) }
        }
    }

    /// Linux: GTK on the main thread, on X11 (Java's windows are X11 ones, under Wayland through
    /// XWayland, and wry places a view in another window only on X11).
    #[cfg(target_os = "linux")]
    mod ui {
        pub fn init() -> Result<(), String> {
            gtk::gdk::set_allowed_backends("x11");
            gtk::init().map_err(|e| e.to_string())
        }

        pub fn run(job: impl FnOnce() + Send + 'static) {
            gtk::glib::MainContext::default().invoke(move || {
                // A panic stays here instead of unwinding through GTK.
                let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(job));
            });
        }

        pub fn quit() {
            gtk::main_quit();
        }

        pub fn run_loop() {
            gtk::main();
        }
    }

    #[cfg(test)]
    mod tests {
        use super::*;

        #[test]
        fn reads_commands_and_writes_events() {
            let create = r#"{"op":"create","id":7,"parent":42,"url":"http://127.0.0.1:1/widget/host.html#url=x&s=k","host":"http://127.0.0.1:1/widget/host.html","secret":"k","data_dir":"d","x":1,"y":2,"width":3,"height":4,"visible":false}"#;
            assert!(matches!(
                serde_json::from_str::<Command>(create),
                Ok(Command::Create { id: 7, parent: 42, width: 3, visible: false, .. })
            ));
            assert!(matches!(serde_json::from_str::<Command>(r#"{"op":"destroy","id":7}"#), Ok(Command::Destroy { id: 7 })));
            assert!(serde_json::from_str::<Command>(r#"{"op":"format_disk"}"#).is_err());
            let event = serde_json::to_string(&Event::Message { id: 7, text: "{\"a\":1}\n" }).unwrap();
            assert_eq!(event, r#"{"event":"message","id":7,"text":"{\"a\":1}\n"}"#);
            assert_eq!(serde_json::to_string(&Event::Ready).unwrap(), r#"{"event":"ready"}"#);
        }
    }
}
