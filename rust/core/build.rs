//! `desktop_calls`: the desktop's call media is built in (Windows, Linux and macOS: the
//! estuary-desktop-calls dependency). The code checks this one name instead of the systems each
//! time.
//!
//! Android: the library's relocations are packed (RELR, read by Android 11 and later; the app
//! needs Android 12). There are over 100,000, about 2.7 MB unpacked, each applied at every start.
fn main() {
    println!("cargo::rustc-check-cfg=cfg(desktop_calls)");
    let os = std::env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    if matches!(os.as_str(), "windows" | "linux" | "macos") {
        println!("cargo::rustc-cfg=desktop_calls");
    }
    if os == "android" {
        println!("cargo::rustc-cdylib-link-arg=-Wl,--pack-dyn-relocs=relr");
    }
}
