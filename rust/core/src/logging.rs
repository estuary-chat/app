//! Routes `tracing` output (ours and matrix-sdk's) to logcat on Android and stderr elsewhere.
//! whatsapp-rust logs through the `log` crate; `tracing-log` bridges that in, so the same filter
//! applies. Its debug logs include phone numbers and contact names: keep it at WARN.
//!
//! Filter: `adb logcat -s estuary-core`.

use std::{
    fs::{File, OpenOptions},
    io::{self, Write},
    path::PathBuf,
    sync::{Mutex, Once, PoisonError},
};

use tracing::level_filters::LevelFilter;
use tracing_subscriber::{Layer, filter::Targets, layer::SubscriberExt, util::SubscriberInitExt};

const LOGCAT_TAG: &str = "estuary-core";

/// Our own log targets: this crate and the crates it is built from (targets start with the crate
/// name).
const OUR_TARGETS: [&str; 4] = [
    "estuary_core",
    "estuary_base",
    "estuary_matrix",
    "estuary_whatsapp",
];

static INIT: Once = Once::new();

/// A small log file in the app's private storage (warnings and our own info, never message
/// content), so problems that happened while nobody watched logcat can be looked at later.
static FILE: Mutex<Option<(File, PathBuf)>> = Mutex::new(None);
const MAX_FILE_BYTES: u64 = 2 * 1024 * 1024;

/// Starts writing the log file `core.log` in `dir` (the previous one is kept as `core.log.1`).
pub(crate) fn set_log_dir(dir: PathBuf) {
    if std::fs::create_dir_all(&dir).is_err() {
        return;
    }
    let path = dir.join("core.log");
    if let Ok(file) = OpenOptions::new().create(true).append(true).open(&path) {
        *FILE.lock().unwrap_or_else(PoisonError::into_inner) = Some((file, path));
    }
}

struct FileWriter;

impl Write for FileWriter {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        let mut guard = FILE.lock().unwrap_or_else(PoisonError::into_inner);
        if let Some((file, path)) = guard.as_mut() {
            if file.metadata().map(|m| m.len()).unwrap_or(0) > MAX_FILE_BYTES {
                let old = path.with_extension("log.1");
                let _ = std::fs::rename(&*path, &old);
                if let Ok(fresh) = OpenOptions::new().create(true).append(true).open(&*path) {
                    *file = fresh;
                }
            }
            let _ = file.write_all(buf);
        }
        Ok(buf.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

/// Installs the global subscriber. Safe to call more than once.
pub(crate) fn init() {
    INIT.call_once(|| {
        // Our own details in debug builds; the gist in release ones.
        let ours = if cfg!(debug_assertions) {
            LevelFilter::DEBUG
        } else {
            LevelFilter::INFO
        };
        let filter = OUR_TARGETS
            .iter()
            .fold(Targets::new().with_default(LevelFilter::WARN), |f, t| {
                f.with_target(*t, ours)
            })
            .with_target("matrix_sdk_ui::sync_service", LevelFilter::INFO)
            .with_target("matrix_sdk::oauth", LevelFilter::INFO)
            // Its failed requests are logged with their whole URL, which can hold what the user
            // wrote (a link preview's link, with the text of a wa.me link). The errors reach us.
            .with_target("matrix_sdk::http_client", LevelFilter::OFF);
        // WhatsApp calls' media and signalling (relay, SRTP, codec checks, the group call service),
        // in debug builds only.
        let filter = if cfg!(debug_assertions) {
            filter
                .with_target("whatsapp_rust::voip", LevelFilter::DEBUG)
                .with_target("whatsapp_rust::handlers::call", LevelFilter::DEBUG)
                .with_target("wacore::voip", LevelFilter::DEBUG)
                .with_target("wacore::voip_control", LevelFilter::DEBUG)
        } else {
            filter
        };

        #[cfg(target_os = "android")]
        let output = paranoid_android::layer(LOGCAT_TAG);
        #[cfg(not(target_os = "android"))]
        let output = {
            let _ = LOGCAT_TAG;
            tracing_subscriber::fmt::layer().with_writer(std::io::stderr)
        };

        let file_filter = OUR_TARGETS
            .iter()
            .fold(Targets::new().with_default(LevelFilter::WARN), |f, t| {
                f.with_target(*t, LevelFilter::INFO)
            })
            .with_target("matrix_sdk_ui::sync_service", LevelFilter::INFO)
            .with_target("matrix_sdk::http_client", LevelFilter::OFF);
        // Debug builds also keep how WhatsApp calls' media goes (packet counts every few
        // seconds, the relay's and the codec's checks: counts and states, no sound).
        let file_filter = if cfg!(debug_assertions) {
            file_filter
                .with_target("estuary_whatsapp::calls", LevelFilter::DEBUG)
                .with_target("whatsapp_rust::voip", LevelFilter::INFO)
                .with_target("wacore::voip", LevelFilter::INFO)
        } else {
            file_filter
        };
        let file = tracing_subscriber::fmt::layer()
            .with_ansi(false)
            .with_writer(|| FileWriter)
            .with_filter(file_filter);

        // Fails only if another global subscriber exists (e.g. in tests); that one wins.
        let _ = tracing_subscriber::registry()
            .with(output.with_filter(filter))
            .with(file)
            .try_init();
    });
}
