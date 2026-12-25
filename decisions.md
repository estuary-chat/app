# Estuary: how it works and why

This is Estuary's technical record, for contributors and AI agents working on the code: how the
app is put together and how each part works, the decisions behind them, pinned dependencies,
known limitations, the roadmap and troubleshooting. [readme.md](readme.md) has the basics: what
Estuary is, how to get it, the build prerequisites with a quick-start build, and the licence.

## Architecture

- **UI:** Kotlin + Compose (Material 3). The Android app is in `android/`; the desktop app
  (Windows, Linux, macOS; Compose Multiplatform on the JVM, in progress) in `desktop/`. What they
  share is in `shared/` (Kotlin Multiplatform). Code goes there by default; only what needs a
  platform's own APIs (or would be slower shared) stays in an app or behind a small
  `expect`/`actual`. Both apps run on the JVM, so `commonMain` uses JDK APIs (files, java.time,
  java.security) directly. There is no web version, for good (2026-12-16): WhatsApp can't run
  safely in a browser, and keeping shared code browser-ready cost more than it gave. Screens get
  the app through `LocalApp` (`AppServices`: the core, preferences,
  appearance, app-wide requests such as a chat to open) and the system through its `Platform`
  (toasts, clipboard, share sheet; Android's own, an in-window toast on the desktop). Shared
  strings can't be read synchronously outside composition (Compose resources load them with a
  suspend call), so text built outside a composable is a `UiText`, read with `text()` in a composable or `load()` in
  a coroutine. Texts call the device Estuary runs on "this device" (phone or computer); "phone"
  only means the phone WhatsApp itself runs on. Shared code uses the core's types by name
  (`ChatSummary`, `EstuaryCore`, …).
- **Core:** Rust, owning all networking, storage and business logic, in its own Cargo workspace,
  `rust/`: `rust/core/` (estuary-core, the library the apps load) and the crates it is built from
  in `rust/crates/` (shared base, Matrix, WhatsApp). See [Rust crates](#rust-crates).
- **Bridge:** [UniFFI](https://mozilla.github.io/uniffi-rs/) generates the Kotlin bindings from the
  Rust core at build time, in `bindings/` (Kotlin Multiplatform: Android and the desktop JVM, plus
  the core's Android glue). Each app builds the native library for its own platform. The core
  exposes its own small unified API (no `matrix-sdk-ffi`).

## Repository layout

```
rust/                   the Rust core: a Cargo workspace
  Cargo.toml            the workspace (all Rust dependency versions pinned here)
  Cargo.lock            committed; release builds use --locked
  rust-toolchain.toml   pinned Rust toolchain + Android targets (rustup installs them)
  .cargo/config.toml    host builds (check, clippy, test) link with rust-lld
  core/                 estuary-core: the UniFFI surface (cdylib libestuary_core.so)
    uniffi.toml         Kotlin binding settings (package chat.estuary.core)
    src/api/            the UniFFI surface: the only API Kotlin sees
      mod.rs            EstuaryCore, CoreConfig, accounts/inbox/spaces streams, search, start chat
      types.rs          listener traits (the unified types are re-exported from estuary-base)
      remote.rs         exports estuary-base's API types to Kotlin (see Rust crates)
      matrix_login.rs   MatrixLogin: password and OAuth sign-in
      matrix_account.rs Matrix account extras: verifying people, sessions, QR sign-in,
                        notification settings, keys file, leaving a space with its rooms
      whatsapp_link.rs  WhatsAppLink: linking by pairing code or QR code
      timeline.rs       ChatTimeline: subscribe, paginate, send, mark read
    src/inbox.rs        the unified inbox index (inbox.db) and the merged message search
    src/error.rs        exports CoreError (defined in estuary-base) and its Display
    src/platform.rs     Android JNI hook for TLS certificate verification
    src/logging.rs      tracing → logcat
  crates/base/          estuary-base: what the other crates share
    src/api/types.rs    unified types (Account, ChatSummary, TimelineItem, …)
    src/api/            other data the API returns that the networks produce
    src/error.rs        CoreError
    src/accounts.rs     the account registry: every account of every network, one directory each
    src/networks/       the Network / NetworkTimeline traits every backend implements
    src/search.rs       full-text search helpers shared by the networks' message indexes
    src/store.rs        app-owned SQLite (migrations, async access)
    src/runtime.rs      the single shared Tokio runtime
    src/secrets.rs      key derivation and sealed (encrypted) files
  crates/matrix/        estuary-matrix: matrix-sdk + matrix-sdk-ui backend (login, session, room
                        list, timeline, message index fed from the event cache)
  crates/whatsapp/      estuary-whatsapp: whatsapp-rust backend (session, events, message store,
                        history, timeline)
  crates/ffi/           estuary-ffi: derive macros that let estuary-core export estuary-base's types
  uniffi-bindgen/       host tool that generates Kotlin from the built .so (same UniFFI version)
bindings/               Gradle module :bindings (Kotlin Multiplatform), the Rust core's Kotlin API:
                        generates the bindings from a build of the core for this computer (also what
                        desktop runs and tests load); androidMain has the core's Android glue:
                        NativePlatform (its JNI entry point), rustls-platform-verifier's Kotlin half,
                        and their R8 rules (consumer-rules.pro); jvmTest starts the core on the desktop
shared/                 Gradle module :shared (Kotlin Multiplatform): what the Android and desktop
                        apps share. commonMain (both apps), androidMain / jvmMain (what
                        differs); composeResources/: shared strings and icons
                        (Res.string.…, package chat.estuary.resources) and the Quicksand font. So
                        far: CoreRuntime, the core's Flow adapters, OAuth settings, AppPrefs and
                        the appearance on a KeyValueStore, AppServices / AppRequests (what screens
                        get from the app), Platform (toasts, clipboard, share sheet, browser), the
                        theme, message and date texts (UiText), drafts, poll drafts, scheduled
                        messages (Wakeups: Android alarms, a timer on the desktop), link handling
                        (DeepLinks, Matrix/WhatsApp link parsing), chat lock (UserCheck: Android's
                        biometric prompt), calls (CallLauncher, and the call screen and its state behind
                        CallControls: Android's LiveKit and WhatsApp media, the core's on the
                        desktop), voice
                        notes (AudioPlayer / VoiceRecorder; the desktop decodes and encodes
                        through the core), MediaTools (image scaling: ImageDecoder / Skia),
                        MediaViews (video, Lottie, PDF pages, view-once: the Android players, plain
                        placeholders on the desktop for now), file and media pickers and
                        permissions (expect/actual), the emoji picker (AndroidX's emoji lists
                        bundled as data), HTML text (Android's fromHtml; a small common converter
                        elsewhere), and every screen (the chat, inbox, settings, sign-in, media
                        viewer and editor, sending media, sticker packs, …). What only a
                        platform can do sits behind small interfaces on AppServices, each with an
                        Android implementation in android/ and a plain or empty one on the
                        desktop for now: maps (MapLibre), the QR scanner (CameraX), video and
                        Lottie players, translation, backup, phone contacts, live location and
                        platform-only settings rows (battery, push, app lock)
desktop/                Gradle module :desktop, the desktop app (Compose for Desktop): its window
                        (title bar in the app's colours on Windows 11 through DWM), tray icon
                        with the system's own menu (Nucleus; closing the window keeps Estuary
                        running there; notifications muted for a while from it), message
                        notifications as the system's own (Nucleus; from the shared
                        MessageNotifier), the unread count on the taskbar icon, one instance per
                        data folder (a lock file; a second launch shows the first's window), data
                        folders and store key (DPAPI on Windows, the keyring on Linux, the
                        Keychain on macOS), chats in
                        windows of their own (a chat's top bar), the call window, starting with
                        the computer in the tray (installed app only: the per-user Run key on
                        Windows, an XDG autostart entry on Linux; `--background`), installers
buildSrc/               Gradle task classes that run cargo-ndk and uniffi-bindgen, and bundle
                        this version's release notes
changelog/              release notes, one file per version (0.3.0.md, …): the GitHub release's
                        text and the app's "what's new"
ci/                     the release build (release-build.sh) and its image (Dockerfile, build-image.sh)
android/                Gradle module :android, the Android app (version, signing, R8 rules,
                        Firebase settings)
  src/main/java/chat/estuary/
    core/               CoreHolder (creates/starts the core), Flow adapters, Keystore key, OAuth config
    notifications/      conversation notifications, direct reply, shortcuts and bubbles
    BubbleActivity.kt   one chat inside an Android bubble
    EstuaryActivity.kt  base of both activities: theme, app lock, link handling, FLAG_SECURE
    prefs/              app preferences (Settings), handed to the core where needed
    privacy/            app lock (BiometricPrompt) and its lock screen (the desktop's passcode lock
                        is shared: shared/…/privacy/PasscodeLock.kt)
    updates/            this version's "what's new", once after updating
    calls/              calls: Matrix (MatrixRTC with LiveKit: call screen, ringing, service)
                        and WhatsApp (in Estuary with Android's Opus and H.264 codecs, or
                        handed to WhatsApp or the phone app)
    links/              links Estuary opens (matrix.to, wa.me, invites), opening in the browser
    ui/accounts/        welcome / add account (choose a network)
    ui/login/           Matrix: server → OAuth (Custom Tab) and/or password
    ui/matrix/          Matrix account screens: verify a person, sessions, QR sign-in,
                        notification settings, keys file, leave a space with its rooms
    ui/whatsapp/        WhatsApp linking: pairing code (default) or QR code
    ui/home/            the list pane: Chats / Spaces / Search tabs and the floating tab bar
    ui/inbox/           the Chats tab: paged inbox, invitations, filters, "New chat"
    ui/spaces/          spaces and the chats in them
    ui/search/          chat and message search
    ui/timeline/        chat bubbles, composer, "open as bubble"
    ui/settings/        accounts (add, relink, sign out), preferences, appearance, diagnostics
    ui/updates/         the "what's new" sheet (after updating, and in Settings › About)
    ui/links/           WhatsApp link sheets: which account, a group invite before joining
    ui/navigation/      Navigation 3 back stacks (onboarding, main), adaptive list-detail layout
```

Estuary's site (estuary.devs.surf: what it is and its privacy policy, static SvelteKit served by
Caddy) lives in its own repository, [estuary-chat/site](https://github.com/estuary-chat/site).

## Building

The tools to install (with their versions) and the debug build are in readme.md's
[Building](readme.md#building) section. This section has the rest.

Release (shared as an APK):

```sh
python tools/gen_licenses.py           # refresh the open-source notices (assets/licenses.json)
python tools/gen_licenses.py desktop   # the desktop app's (desktop/src/main/resources/licenses.json)
./gradlew :android:assembleRelease   # signed APK → android/build/outputs/apk/release/android-release.apk
./gradlew :android:bundleRelease     # signed app bundle for Google Play → android/build/outputs/bundle/release/
```

The release Rust build uses fat LTO with one codegen unit: expect 20–40 minutes on a laptop. Bump
`versionCode` (and `versionName`) in `android/build.gradle.kts` for every APK you hand out; Android
only installs an update with a higher `versionCode` and the same signing key.

Release builds are signed when `keystore.properties` exists at the repo root (copy
`keystore.properties.example`; the real file is git-ignored). Without it, they are unsigned. The
project's release key lives in `keys/estuary-release.jks` (git-ignored too): back it up with
`keystore.properties`, since updates to an installed release build must be signed with the same
key.

To test a build on a phone that has the release app installed, without losing its data, sign a
debug build with the release key: `./gradlew assembleDebug -Pestuary.releaseKeyForDebug`. It
installs over the release app (same key) and is debuggable (`run-as` works for the logs); never
hand such an APK out.

**Releases from CI (GitHub Actions).** `.github/workflows/release.yml` runs when a tag like `v0.5.1` is pushed. It:

1. builds the signed APK and app bundle (`ci/release-build.sh`, in the build image);
2. tries the APK on an emulator (`ci/try-android.sh`, the `android-try` job, from 0.8.1): installed
   and opened as people would, it must still be running a minute later with nothing of it in the
   crash log. The runner's x86_64 system image runs the arm64-only app through Google's ARM
   translation, R8's output and the Rust core included. 0.3.0 and 0.8.0 crashed at every start,
   which no build step had noticed;
3. attaches `Estuary-0.5.1.apk`, `Estuary-0.5.1.aab` and their `SHA256SUMS` to the GitHub release for the tag, with `changelog/0.5.1.md` as the release notes, if the APK passed its try.

The `.aab` is what goes to Google Play (uploaded by hand); Play App Signing uses the release key,
so Play's builds and the APK can update each other. Nothing is built if the tag doesn't match `versionName` or `changelog/<version>.md` is
missing (the `plan` job checks both, from 0.8.1). The Android build stops if:

- the build image doesn't have the NDK, Rust and Gradle versions the repository pins;
- the APK or the app bundle isn't signed with the release certificate;
- Android couldn't load one of the APK's classes (`ci/check-apk.py`): a class whose superclass or
  interface is package-private in another package, which R8 can produce (0.3.0 crashed at start
  because of one; `android/src/main/keepRules/app.keep` keeps Kotlin's packages whole since).

**The build image.** The build runs in `ghcr.io/estuary-chat/app/estuary-build:<date>`
(`ci/Dockerfile`; `BUILD_IMAGE` in `release.yml` names the tag; images made before the repository
was renamed from `estuary-chat/android` keep that package name). It holds the JDK, the Android
SDK and NDK, Rust with the Android targets, cargo-ndk and Gradle, plus the crates and Gradle
libraries the repository needed when it was built. A release therefore downloads little besides
the image; only the build itself takes time. To make a new one, when a pinned version changes or
many dependencies did: run the **Build CI image** workflow (Actions › Build CI image › Run
workflow, with today's date as the tag), then set `BUILD_IMAGE` in `release.yml` to the image it
reports and commit that. `ci/build-image.sh` does the same from your machine (after
`docker login ghcr.io` with a token that has write:packages) and updates the line itself.

The release needs these secrets in the repository's `release` environment (Settings ›
Environments; limit its deployments to tags matching `v*`):

- `ESTUARY_KEYSTORE_BASE64`: the `.jks`, base64-encoded;
- `ESTUARY_KEYSTORE_PASSWORD`, `ESTUARY_KEY_ALIAS` and `ESTUARY_KEY_PASSWORD`, from `keystore.properties`.

The release itself is made with the workflow's own token.

**Before tagging:**

- write `changelog/<version>.md` (Markdown, for users: `##` headings and `-` bullets);
- bump `versionCode` and `versionName`;
- run `tools/gen_licenses.py` (and `tools/gen_licenses.py desktop`);
- commit all of it.

The same changelog file is bundled into the APK, which shows it once after updating.

### How the Rust build is wired into Gradle

Cargo runs in `rust/` (so `rust-toolchain.toml` and `.cargo/config.toml` apply), with target
directories of Gradle's own: `rust/target/android` for the Android builds, `rust/target/host` for
this computer's. Being separate, the two run side by side. The task classes live in `buildSrc/`:

1. **`:android:cargoNdkBuild<Variant>`** (`android/build.gradle.kts`, for the app's debug and
   release builds) runs
   `cargo ndk -t <abi>… -P <minSdk> -o <dir> build -p estuary-core --profile <dev|release>`
   and registers `<dir>` as a generated `jniLibs` source.
2. **`:bindings:cargoHostBuild`** builds the core for this computer (dev profile, `--locked`):
   `estuary_core.dll` / `libestuary_core.so` / `libestuary_core.dylib`, with the desktop's call
   media (`rust/crates/desktop-calls`; the code checks the `desktop_calls` cfg that
   `rust/core/build.rs` sets for Windows, Linux and macOS).
3. **`:bindings:uniffiBindgen`** runs the workspace's own `uniffi-bindgen` in library mode against
   that library (or, in releases, the core they ship: `-Pestuary.desktopCore=release` reads the
   release core, `-Pestuary.bindingsLibrary=<file>` any built one, such as the Android release
   library; the same Kotlin, checked byte for byte on 2026-12-16), and the generated `estuary_core.kt` becomes `:bindings`' common code, for Android
   and the desktop alike. The core's API is the same on every platform (nothing exported depends on
   `target_os`), and UniFFI checks at load time that the bindings fit the library ("API checksum
   mismatch" otherwise). `rust/core/uniffi.toml` leaves out `android = true`, which would use
   Android's `SystemCleaner`; the bindings use `java.lang.ref.Cleaner` (Android 13+, the desktop),
   else JNA's.

`:bindings:jvmTest` loads the library from step 2 in a plain JVM and starts a core, and
`./gradlew :desktop:run` starts the desktop app with it.

The cargo task gives cargo the same environment however Gradle was started: it removes the
`MSYSTEM`/`CYGWIN` variables of Git Bash, which otherwise make cargo-ndk rewrite paths and force a
full rebuild of the C libraries whenever you switch between the terminal and Android Studio.
For the same reason, **build the core through Gradle** (e.g. `./gradlew :android:cargoNdkBuildDebug`)
rather than running `cargo ndk` by hand from Git Bash. Run cargo's own commands (`check`,
`clippy`, `test`) from `rust/`, so the pinned toolchain is used.

| Variant | Cargo profile | Notes |
|---|---|---|
| debug | `dev` | Our crates are unoptimised for debugging. Dependencies are built at `opt-level=2`, so crypto and sync stay usable on a phone |
| release | `release` | Fat LTO, `codegen-units=1`, `--locked` |

AGP strips debug symbols from the `.so` files before packaging, using the NDK set in `ndkVersion`.

### Rust crates

Stable Rust type-checks a crate on one thread, so the core is split into crates that are checked
in parallel, and an edit to one network doesn't recheck the other:

| Crate | Directory | Contents |
|---|---|---|
| `estuary-base` | `rust/crates/base` | unified API types, `CoreError`, accounts, the `Network` traits, store, search, runtime, secrets |
| `estuary-matrix` | `rust/crates/matrix` | the Matrix backend |
| `estuary-whatsapp` | `rust/crates/whatsapp` | the WhatsApp backend |
| `estuary-core` | `rust/core` | the UniFFI API (`EstuaryCore`, objects, listeners), the inbox, logging; the `.so` |
| `estuary-ffi` | `rust/crates/ffi` | derive macros (below) |

UniFFI generates one Kotlin package per crate, so only estuary-core declares UniFFI items, and
everything stays in `chat.estuary.core`. The API types the networks build live in estuary-base
with `#[derive(estuary_ffi::Record)]` (or `Enum`, `Error`) instead of `uniffi::Record`; the derive
defines a macro that re-declares the type as `#[uniffi::remote(Record)]`, and
`rust/core/src/api/remote.rs` invokes it. A new API type in estuary-base needs a line there; one that
only estuary-core uses can stay in `rust/core/src/api/` with the plain UniFFI derives. Listener traits
and objects stay in estuary-core: the network crates get plain Rust types (e.g. `estuary-whatsapp`'s
own `WhatsAppLinkListener`, adapted in `api/whatsapp_link.rs`).

### Audio in the core (desktop voice notes)

Android plays and records voice notes with its own media stack (ExoPlayer, MediaRecorder). The
desktop has none that reads Ogg/Opus, so the core does the codec work and the app only moves
samples (`rust/core/src/api/audio.rs`):

- `AudioDecoder` reads a file (Ogg, Matroska/WebM, MP4, WAV) with symphonia (MPL-2.0, used
  unmodified) and decodes AAC, MP3, FLAC, Vorbis and PCM with it; Opus, which symphonia can't
  decode, goes to libopus (the `opus` crate WhatsApp calls already build). Out comes 16-bit PCM,
  a chunk at a time, with the encoder delay and padding trimmed; it seeks.
- `VoiceNoteWriter` takes 48 kHz mono PCM and writes what Android records: Opus at 32 kbit/s, 20 ms
  frames, in Ogg (RFC 7845 headers, the `ogg` crate, BSD-3-Clause).
- The desktop app plays through Java's sound output and records from its input
  (`shared/src/jvmMain/…/media/DesktopAudioPlayer.kt`, `DesktopVoiceRecorder.kt`); 1.5× and 2× keep
  the pitch with `TimeStretch` (common Kotlin, the pitch-period method Sonic uses).
- libopus checks the CPU on Windows on ARM by running 32-bit ARM instructions and catching the fault;
  in the JVM that fault ends the app, so `opusic-sys`'s `no-runtime-feature-detection` is on for that
  target only (64-bit ARM always has NEON).

### Build knobs (Gradle properties)

| Property | Effect |
|---|---|
| `-Pestuary.abis=arm64-v8a` | Build only these ABIs (comma-separated; see `RUST_ANDROID_ABIS` in `buildSrc`) |
| `estuary.cargo=/path/to/cargo` | Use this cargo. By default the build looks in `$CARGO_HOME/bin`, then `~/.cargo/bin`, then `PATH` |
| `-Pestuary.rustProfile=dev` | Release builds only: build the Rust core with this Cargo profile instead of `release`. `dev` reuses the debug build's core, so a local release APK (to check R8 and other release-only behaviour) takes minutes instead of a fat-LTO build. Never for APKs that ship: CI always builds `release` |
| `-Pestuary.desktopCore=release` | Desktop installers: bundle the core built in the `release` profile (`:bindings:cargoHostReleaseBuild`, fat LTO, slow) instead of the dev one, and read the bindings from it (no dev core is built). Installers that ship always use it |
| `-Pestuary.bindingsFrom=android` | For working on the Android app alone: read the bindings from its debug core (`:android:cargoNdkBuildDebug`), so a Rust change builds the core once instead of also for this computer. Not for desktop builds, which would then build both |
| `-Pestuary.bindingsLibrary=<file>` | Read the bindings from this built core (from the repository's root, or absolute; any platform's) instead of building one for this computer. CI's Android release passes its own release `libestuary_core.so`, copied out of the build first (a task can't read another's output without depending on it) |

By default only `arm64-v8a` is built (every current phone); add `armeabi-v7a` (32-bit phones) or
`x86_64` (emulators) to `RUST_ANDROID_ABIS` if needed. When Android Studio deploys to a device, it
tells Gradle the device's ABI, and only that one is compiled.

Put persistent settings in `~/.gradle/gradle.properties`, not in the repo.

### Desktop installers

Compose's native distributions, made with the JDK's jpackage on the system they're for (no cross
builds): `./gradlew :desktop:packageMsi` / `packageExe` / `packageMsix` on Windows (WiX 3.11, which
the Compose plugin downloads into `build/wix311`; MSIX below), `packageDeb` / `packageRpm` /
`packageAppImageFile` on Linux (AppImage below);
`createDistributable` makes the app's folder alone (`desktop/build/compose/binaries/main/`). Each
carries a trimmed Java runtime (the modules listed in `desktop/build.gradle.kts`) and the Rust core
among the app's resources (`app/resources/`, where `Main.kt` points JNA). The version is the
Android app's `versionName`; the icons are rendered from `desktop/src/main/resources/estuary.svg` at
build time (`desktopIcons`, Skia; nothing binary committed). Windows installs per user (no
administrator); its upgrade UUID in `desktop/build.gradle.kts` must never change. The CPU is the
build machine's: x64 installers come from an x64 machine.
Since 0.7.2 the MSI (and the EXE, which wraps it) installs into `%LOCALAPPDATA%\Estuary App`,
apart from the app's data in `%LOCALAPPDATA%\Estuary`, and asks no folder. jpackage's MSI deletes
the install folder whole on uninstall (WiX's RemoveFolderEx on INSTALLDIR), and an update
uninstalls the old version first (RemoveExistingProducts runs before anything is installed);
until 0.7.1 the two folders were one, so every update and uninstall deleted the data, and a chosen
folder would have been deleted with all else in it. Updating from 0.7.1 or earlier still runs the
old version's uninstall, so it deletes the data once more: 0.7.2's notes say to back up first.
`%LOCALAPPDATA%\Programs\Estuary` (Windows' place for per-user apps) can't be had: WiX refuses a
per-user install folder deeper than one level (ICE64) and jpackage passes no way to waive it; and
`installationPath` reaches jpackage through an argument file that drops backslashes (write `/`).
An update between the x64 and arm64 builds fails in jpackage's own upgrade check
(`JpFindRelatedProducts`, Error 1723, seen both ways on Windows on Arm); same-CPU updates work.
Start at login keeps the launcher's path, so the app re-points it when that launcher is gone
(`StartAtLogin.refresh`). macOS (since 0.7.1): `createDistributable` on a Mac, then the app signed as a whole (`codesign --deep`: Apple
silicon runs only signed code) and put in a DMG with `hdiutil`, by the release workflow (Apple
silicon only) and by `macos.yml` for tries. Releases are signed with Estuary's own self-signed
certificate (the `MAC_SIGNING_P12` secret): macOS matches an app's Keychain access and its
microphone, camera and Screen Recording permissions by its signature, so one identity in every
release keeps them across updates, which an ad-hoc signature (a new one in every build; `macos.yml`'s
tries) doesn't. It isn't notarised (that needs a paid Apple developer account), so macOS still
asks once to allow each new download (System Settings › Privacy & Security › Open Anyway). The
certificate, made once (Git Bash; keep the .p12 and its password, they're the identity):
`MSYS_NO_PATHCONV=1 openssl req -x509 -newkey rsa:3072 -sha256 -days 7300 -nodes -subj
"/CN=Estuary" -addext "keyUsage=critical,digitalSignature" -addext
"extendedKeyUsage=critical,codeSigning" -addext "basicConstraints=critical,CA:false" -keyout
estuary-mac.key -out estuary-mac.crt`, then `openssl pkcs12 -export -name Estuary -keypbe
PBE-SHA1-3DES -certpbe PBE-SHA1-3DES -macalg sha1 -inkey estuary-mac.key -in estuary-mac.crt -out
estuary-mac.p12` (the older algorithms macOS's `security import` reads); the secret is the
.p12 in base64. A new certificate is a new identity: Mac users would grant the permissions once
more. jpackage refuses a Mac app version starting with 0, so until 1.0 the
bundle's version is `1.0.<versionCode>`. Its Info.plist carries the microphone's and camera's
usage text (`desktop/build.gradle.kts`): macOS ends an app that opens either without it.
Building on Linux needs ALSA's headers (`libasound2-dev`, for the core's call audio),
`pkg-config`, CMake, libclang (`libclang-dev`: the camera's V4L2 bindings are generated with
bindgen), clang 21 or later and GLib's headers (`libglib2.0-dev`: LiveKit's WebRTC is built
against Chromium's own libc++, which only clang compiles correctly against, and which states
clang 21 as its floor; webrtc-sys takes `CXX` or else `clang++`). Ubuntu 24.04 has clang 18, so
CI adds LLVM's own packages (apt.llvm.org, `clang-21`, their key checked by fingerprint) and
sets `CXX=clang++-21`; Ubuntu 26.04 has 21. The first build of the core
downloads LiveKit's prebuilt WebRTC (about 110 MB). The Linux core links GLib, GObject and GIO
itself (`crates/desktop-calls/build.rs`): webrtc-sys compiles WebRTC's screen capture (the desktop
portal, over GLib's D-Bus) against GLib's headers but leaves the linking to whatever loaded GLib
first, and the core, bound in full when it loads (Rust's default), wouldn't load without it.
Compose's packaging tasks don't count the app's resources as an input (`appResourcesDir` is
`@Internal` in Compose 1.12), so `desktop/build.gradle.kts` names the bundled core as one: before,
a rebuilt core alone left the old one in the installers.
`.github/workflows/release.yml` builds the Windows and Linux installers, x64 and arm64, and the
Mac DMG (arm64), with the release core, next to the Android release, from a version tag (pushed, or chosen by hand: the
release environment gives its secrets only to tags matching v*). The MSI, EXE, DEB, RPM,
AppImage and DMG files go into the GitHub release; the MSIX (Store identity) stays in the run's
`desktop-windows-*` artifacts for the Microsoft Store. From 0.8.1 each package is tried before it's
uploaded, installed and started as people would get it, with its MCP server turned on in a fresh
data folder: the server must answer (initialize, the tools, and `list_accounts`, which goes through
the Rust core) and the app must still be running a minute later (`ci/try-desktop.sh`, `.ps1`).
The MSI is installed silently and uninstalled again, which must keep the data folder; the DEB with
apt in a bare Ubuntu container and the RPM with dnf in a Fedora one, each removed again
(`ci/try-linux.sh`); the AppImage and the Mac app on the runner. A package that fails stays out
and the job shows red; the MSIX and the EXE go with the MSI's try. The logs are in the run's
`*-try` artifacts. Publishing doesn't wait for anything but the plan: the release gets whatever
was built and passed its try, so a failed build (Android's too) holds back nothing else, and a
re-run or the tag moved to a fix adds its files later. The site offers each file from the newest
release that has it (estuary-chat/site, `src/lib/release.js`), labelled with that release's
version when it's an older one. Each job builds one core, the release one, and reads the bindings from it;
that build runs on its own before the rest (the runners have 16 GB; the first Android run, with
two Rust builds at once, was killed). A run by hand from a branch (Run workflow › Use workflow
from › the branch) is a dry run: everything built as for a release, without the release environment's
secrets (Android signed with a key made for the run, the desktop unsigned) and nothing published. A run for a release that exists builds only what it lacks
(the `plan` job; Run workflow › builds chooses by hand), and publish keeps the files the release
has: moving the tag to a fix rebuilds just the failed installers.
jpackage makes the launcher and the EXE installer from template executables in the JDK and
rewrites their resources. Microsoft's JDK 25.0.5 (CI's) ships those templates signed, 25.0.3
doesn't, and the rewrite keeps the header's certificate table pointing at a signature that is no
longer there. signtool refuses such a file ("bad EXE format", 0x800700C1), and so did the
Microsoft Store, which signs the MSIX's launcher. `WindowsPe.dropStaleCertificateTable`
(buildSrc) clears that table on the app folder's launcher and on the EXE after jpackage, before
signing; a real signature is left alone. The launcher inside the MSI and the EXE can't be reached
after jpackage and keeps the stale table (Windows doesn't read it to run the file).
With `ESTUARY_SIGN_CERT` set, the launcher, the core, the MSI and the EXE must sign. The desktop's
open-source notices are `desktop/src/main/resources/licenses.json` (`python tools/gen_licenses.py
desktop`: the core's crates for the desktop targets, the JVM libraries the installers carry and the
Java runtime).

**DEB scripts** (from 0.8.1; `buildSrc/…/DebPackage.kt`): jpackage's DEB adds and removes the
app-menu entry with `xdg-desktop-menu` under `set -e`, which fails ("No writable system menu
directory found") where the menu folders desktop environments bring are missing
(`/etc/xdg/menus`, `/usr/share/desktop-directories`: WSL, minimal installs, Sway or i3). The
install then stopped half-configured, and removing or updating failed the same way. After
`packageDeb` the package is unpacked with `dpkg-deb`, those two lines get `|| true` and it's
packed again (xz, owned by root); the release's try installs and removes it in a bare Ubuntu
container. jpackage's scripts aren't copied into the repository (they're the JDK's, GPL). The RPM's scripts run the same commands
(an install only warns; an uninstall fails, `sudo rpm -e --noscripts estuary` gets around it);
nothing on the Ubuntu runners edits an RPM after the fact, so that waits for a rebuild of it.

**The icon and menu entry on Linux** (from 0.10.0; `buildSrc/…/LinuxMenuTask.kt`): Compose 1.13
has jpackage pack a ready-made app folder, and then jpackage ignores `--icon`: up to 0.9.0 the DEB
and RPM put Java's own icon in the app menu. jpackage takes `<launcher>.png` and
`<launcher>.desktop` from its resource folder, but Compose keeps that option for itself and the
last one given wins, so the packaging tasks are given a folder with a small `bin/jpackage` that
adds ours last (as their Java home, in `afterEvaluate`: Compose sets its own while making the tasks,
which silently replaced one set earlier). The menu entry also names the window's class (`StartupWMClass`, AWT's main class
with dashes), so docks show the app's icon for its window; the AppImage's entry does too. AWT takes
that name from the thread that starts its toolkit (0.9.0's windows were all `java-lang-Thread`), so
`main` starts it itself. The
release's try compares the installed icon with ours. Entries for starting at login name the icon,
AWT's file dialogs open over the app's window (one without an owner shows Java's icon), and a run
from Gradle on a Mac gets the Dock icon.

**RPM requirements** (from 0.8.1; `buildSrc/…/RpmPackage.kt`): jpackage looks up the packages
that provide the libraries the app links against only for the build system's own kind of package.
On the Ubuntu runners it does that for the DEB but leaves the RPM requiring only `xdg-utils`, so
in a bare Fedora Estuary installed and exited at once (the release's try caught it). `packageRpm`
now passes `--linux-package-deps` with every library the folder's ELF files need (`DT_NEEDED`) and
don't bring themselves, as RPM capabilities (`libasound.so.2()(64bit)`), which any RPM system's
packages provide whatever they're called. Only files on disk are read, as jpackage does for the
DEB; native libraries inside jars (MapLibre's, JNA's) load only when used. The list is read
through a Gradle `ValueSource` when the task runs: a `map` on the app folder's provider runs when
the configuration cache is stored, before `createDistributable` has built the folder.

**AppImage** (`./gradlew :desktop:packageAppImageFile`, on Linux; `buildSrc/…/AppImageTask.kt`):
it packs a copy of `createDistributable`'s folder, which every installer is made from since Compose
1.13. Compose's own AppImage target is left out: its `packageAppImage` rewrites that folder without
the app's resources, and 0.7.1's DEB, RPM and AppImage shipped without the core (the build now
stops if the folder lacks it). The task adds AppRun, the .desktop entry and
the icon and packs it with appimagetool 1.9.1 and AppImage's type-2 runtime 20251108, both
downloaded from their GitHub releases into `.gradle/appimage-tools` and refused unless their
SHA-256 matches the pinned one (x86_64 and aarch64). appimagetool (MIT) only packs; the runtime
(MIT, with musl, libfuse (LGPL-2.1), squashfuse, zstd and zlib linked in, all unmodified, source at
github.com/AppImage/type2-runtime) is the start of every AppImage, so its licence goes in as
`usr/share/doc/appimage-runtime/LICENSE` (from `desktop/linux/appimage-runtime-license.txt`). The
runtime brings its own FUSE: nothing to install on the user's side. Inside an AppImage the app
names the AppImage file (`$APPIMAGE`) for start at login and restarts, not its launcher, which
sits in a mount that goes away when the app ends (`DesktopPaths.launcher`).

**Release settings** come from environment variables, on GitHub the release environment's, or
locally the same names in a `.env` file at the repository root (git-ignored; `.env.example`
lists them). None is a secret: the MSIX's identity (`ESTUARY_MSIX_NAME`, `ESTUARY_MSIX_PUBLISHER`,
`ESTUARY_MSIX_PUBLISHER_NAME`), the signing certificate's thumbprint (`ESTUARY_SIGN_CERT`), a
timestamp server (`ESTUARY_SIGN_TIMESTAMP_URL`) and the Windows SDK's folder
(`ESTUARY_WINDOWS_SDK_BIN`, else the newest installed).

**Signing on Windows** (`buildSrc/…/WindowsSigning.kt`): with `ESTUARY_SIGN_CERT` set, signtool
signs the launcher and the core in the app folder after `createDistributable` (the MSIX is made
from it) and the MSI and EXE files after packaging, with the certificate of that thumbprint in
`Cert:\CurrentUser\My`, so no password passes through the build. Compose's MSI and EXE tasks run
jpackage on their own copy of the app with no step between, so the launcher inside them stays
unsigned (Windows checks the downloaded installer, not the installed launcher). The certificate is self-signed
(`New-SelfSignedCertificate -Type CodeSigningCert -Subject "CN=Estuary"`, made and kept by the
maintainer): it shows who made the files and that they're unchanged, but SmartScreen still warns
as for unsigned files until a certificate from a trusted authority is used. On GitHub the
certificate comes from the secrets `WINDOWS_SIGNING_PFX` (its .pfx exported with the private key,
base64) and `WINDOWS_SIGNING_PFX_PASSWORD` (the release environment's), imported into the runner's
store for the build.

**MSIX** (`./gradlew :desktop:packageMsix`, on Windows; `buildSrc/…/MsixTask.kt`): Compose's app
folder packed with the Windows SDK's makepri (the logos' index: Start, taskbar and Store sizes,
rendered by `desktopIcons` into `icons/msix/`) and makeappx. Unsigned:
- **Microsoft Store:** the Store signs what it's given; build with Partner Center's identity (the
  `ESTUARY_MSIX_*` settings). One package per CPU (x64 and arm64, from the CI's runners), both
  uploaded to the same submission: Windows on Arm then runs it natively instead of emulating x64.
- **Direct install:** with no identity set, the publisher carries Windows' "unsigned" OID
  (`OID.2.25.311729368913984317654407730594956997722=1`), which Windows 11 installs with
  `Add-AppxPackage -Path Estuary-….msix -AllowUnsigned` in an administrator PowerShell.

Full trust (`runFullTrust`), with the microphone, camera and location declared (packaged apps
must). File-system write virtualization is off (`desktop6:FileSystemWriteVirtualization`, the
restricted capability `unvirtualizedResources`, which the Store asks a reason for: the data lives
where the MSI's does, `%LOCALAPPDATA%\Estuary`; 0.7.2 moved only the MSI's program files, so the
reason given in Partner Center still holds). With it on, Windows edits AppData files that are
there already in place but keeps new ones in a private copy, which would split one account's data
(a database here, its journal there) and the single-instance lock between an MSI and an MSIX.
Start at login is the package's startup task (a packaged app's Run key is its own copy, which
Windows doesn't read): `EstuaryAtLogin.exe`, a copy of the launcher whose `app/EstuaryAtLogin.cfg`
adds `--background`. Only Windows' WinRT API can switch a startup task, so Settings shows its state
(read from `HKCU\Software\Classes\Local Settings\…\SystemAppData\<package family>\EstuaryAtLogin`,
`State` 2 or 4) and opens Windows' Settings › Apps › Startup to change it (`StartAtLogin.byWindows`).
Windows 10 2004 (19041) or later.

The store key on the desktop: Windows seals it with DPAPI (`store-key.dpapi`); Linux keeps it in
the desktop's keyring through the Secret Service (libsecret; `store-key.secret-service` records
that it's there), or, with no keyring on the session bus, in an owner-only file
(`store-key.plain`), as browsers do. A key is made only on the first run: a keyring that's locked,
gone or lost the key stops the start with a message instead, since a new key would leave the
stored data unreadable (`desktop/…/LinuxStoreKey.kt`; `LinuxStoreKeyTest` runs on Linux, tried in
WSL with and without gnome-keyring). macOS keeps it in the login Keychain as a generic password
(service "Estuary store key", the data folder as the account; `store-key.keychain` records it;
`desktop/…/MacStoreKey.kt`, the Security framework's SecKeychain calls through JNA), with the
same rule: once there, a locked Keychain or a missing item is an error. Each newly signed (ad-hoc)
build asks once for access to it.

### 16 KB page size

Google Play requires 16 KB-aligned native libraries for apps targeting Android 15+. With NDK r27,
cargo-ndk adds `-Wl,-z,max-page-size=16384` for 64-bit targets. To verify:

```sh
$NDK/toolchains/llvm/prebuilt/<host>/bin/llvm-readelf -lW libestuary_core.so | grep LOAD   # Align 0x4000
```

### Size and resource use

What keeps Estuary small and light (a pass made for 0.8.0):

- **R8 (Android):** the app's code is shrunk, optimised and obfuscated (renamed). Play asks for
  at least 25% of each in apps with 10 MB of DEX or more, and reads it from
  `BUNDLE-METADATA/com.android.tools/r8.json` in the bundle. 0.7.2 still had `-dontobfuscate`
  (from 0.3.0), so nothing was renamed. Without it, a local release build measured about 94%
  obfuscated, 93% optimised and 93% shrunk, and the DEX went from 35.6 MB to 28.8 MB. R8 works on
  `androidx`, `kotlin`, `kotlinx` and `chat.estuary` (`optimization.packageScope`); other libraries
  stay as they come. The core's bindings are kept whole (`bindings/consumer-rules.pro`), and file
  names and line numbers stay in stack traces. The bundle carries R8's mapping, so Play shows crash
  reports readably. For the GitHub APK, keep the release build's
  `android/build/outputs/mapping/release/mapping.txt` to decode them (`retrace`). Only English
  resources are packed (`localeFilters`): the app has no other language.
- **The Rust core:** release builds log at info at most (`release_max_level_info` for `tracing`
  and `log`: debug and trace calls compile away). Android links with RELR relocations (a smaller
  library that loads faster; minSdk 31 has them). The desktop's core uses the `desktop-release`
  profile: release without debug info (`strip = "debuginfo"`). Symbols stay, because UniFFI reads
  them from Linux libraries.
- **Databases:** the Matrix store keeps 4 connections, a 1 MB page cache and a 2 MB journal; the
  core's own stores cap their journal at 4 MiB and keep temporary tables in memory. Disappearing
  WhatsApp messages are found through an index (`messages_by_expiry`), not by reading every message.
- **Work done less often:**
  - The WhatsApp chat list is updated chat by chat (a full reload only after a lag or an error).
  - Group and channel details are fetched again at most every 12 hours after connecting.
  - Matrix calls are noticed from room events, not by polling.
  - Read receipts wait for something to send instead of waking every 30 seconds.
  - Typing goes unprocessed when no screen listens.
  - Link previews read at most 512 KB.
- **The UI:**
  - GIFs, round videos, Lottie stickers and the desktop's animated pictures play only while
    on screen.
  - The voice player lets go of its decoder after a while idle.
  - The sending clock ticks in steps.
  - Recompositions were trimmed: account looks, the timeline's callbacks, the typing timer.
  - The desktop keeps 96 MB of decoded pictures, emptied while the window is in the tray.
  - Messages' formatting is parsed once and kept for the last 300 (`RichText.kt`).
  - The desktop's voice player sleeps while paused and lets its thread, decoder and sound output go
    after a while (5 s ended, 2 min paused); its animated pictures reuse their frames' memory; the
    unread badge follows chats only while the window shows; the settings files are written in the
    background.
- **The desktop's JVM:** compact object headers, a periodic G1 collection every minute that
  hands unused heap back to the system (`MinHeapFreeRatio` 10, `MaxHeapFreeRatio` 30), string
  deduplication, no perf-data file. Very large methods (the biggest screens) are compiled too
  (`-XX:-DontCompileHugeMethods`), which the JVM otherwise leaves interpreted.

## How it works

### Accounts

Every account (any network) has a random local id and its own directory,
`noBackupFilesDir/core/accounts/<id>/`, with an `account.json` naming the network. A directory
without it is an abandoned sign-in and is deleted at startup. Chats carry their account id
(`ChatRef.account_id`), so the same room joined from two accounts is two chats. Signing in to an
account that is already present replaces the older session. Adding a network means implementing
`accounts::Backend` (restore) and `networks::Network` (a live account).

### Inbox index

All chats of all accounts live in one SQLite table, `core/inbox.db` (account, chat, network, name,
last activity, unread and mention counts, the latest message as JSON, invitation), next to the
accounts' spaces and which chats they contain. Networks don't write it themselves: `inbox.rs`
follows each account's chat-list stream and writes only rows that changed, in one transaction per
update, and deletes the rows of accounts that are gone. The UI reads only from the index:

- `subscribe_inbox(query, limit)` streams the first `limit` chats matching a query (network,
  unread only, space, name or phone number), invitations first, then by last activity, with the
  total count. Kotlin asks for 60 at a time and raises the limit as the list scrolls.
- Because the index persists, the inbox shows the last known chats right away at startup and keeps
  the chats of an account that can't connect (e.g. an unlinked WhatsApp).
- Spaces come from the index too; their chat count is the number of joined chats.
- **Marking a chat read** (`EstuaryCore.mark_chat_read`: opening it, a swipe, a notification's
  button, an assistant) clears its count in the index at once, before the network hears of it. The
  receipt is queued on disk and sent in the background, again after a failure or a restart
  (`rust/crates/matrix/src/reads.rs`, and the WhatsApp crate's own queue).
- **Matrix chats that were quiet when the app wasn't looking** (`rust/crates/matrix/src/catch_up.rs`):
  sliding sync can list a room without a message to show for it, such as a chat started on another
  device days ago with nothing since. Those get their newest event's time and one page of history,
  and joined rooms the list doesn't have yet are looked up.

### Message search

Each account keeps the searchable text of its messages in an SQLite FTS5 index next to its other
data, and `search_messages` queries all of them and merges the results newest first, a page at a
time (with the matching words marked). Matching is by word prefix, ignoring case and accents
("cafe sto" finds "Café Stories").

- **WhatsApp:** `messages.db` gains an FTS5 table over each message's text, caption or poll
  question, kept in step by triggers (edits, deletions for everyone, identity merges, relinking a
  different number). Existing messages are indexed when the app updates.
- **Matrix:** `search.db` in the account directory holds a plaintext copy of message text, media
  captions and file names, fed from matrix-sdk's event cache: new messages from sync, messages
  decrypted once their keys arrive, older ones loaded by scrolling back, edits (the latest text is
  indexed) and redactions (removed). At first start it indexes what every room has cached. History
  that never reached the device isn't searchable until it is loaded.

### Matrix verification and recovery

Settings › a Matrix account › Verification opens `ui/security/SecurityScreen.kt`, backed by
`api/security.rs` (`MatrixSecurity`, `MatrixVerification`):

- **Verify this device** with the recovery key or passphrase (restores the cross-signing keys and
  turns on the key backup; older messages then decrypt as they are shown), or with another
  session by comparing emojis. Requests started on another session ("verify this session") pop up
  a prompt.
- **Recovery:** once verified, set up recovery (creates a key backup and a recovery key, shown
  once) or change the recovery key. Not offered on an unverified device, where it would store
  incomplete secrets.
- **Reset identity** ("Can't verify?"), for when every session and the recovery key are lost, or
  **Set up encryption** for an account that never had a cross-signing identity: new keys, with
  the account password or an approval in the browser (MAS). The old key backup is deleted, and a
  new recovery key is made and shown straight away. Nothing is set up without asking (matrix-sdk
  would do it by itself). Whether an account has an identity is only said once the server
  answered: offline, a new sign-in doesn't look like an account without encryption.
- **After signing in** (from 0.10.0; `Route.VerifyAfterSignIn`): the same screen as the last step,
  with only what makes this device ready, and "Not now". `AppRequests.matrixAccountsBefore` says
  which account is the new one. Until the device is verified, a notice over the chat list says so
  (`ui/notices/InboxNotices.kt`), again a week after "Later".
- **Was this you?** The same place names a session that signed in since the last look, on a
  verified device: "No" goes to signing it out, "Yes" to verifying it. What was said is in
  `security/DeviceNotices.kt`. Sessions can also be verified from the Sessions screen.
- **Messages that can't be read** say why (`UndecryptableReason`, from matrix-sdk's cause): sent
  before joining, this device isn't verified (a tap leads there), no key backup, and so on.
- **Sessions** (`ui/matrix/SessionsScreen.kt`, `networks/matrix/sessions.rs`): every device of the
  account with its name, verification, and when and where (IP) the server last saw it, this one
  first. Any session can be renamed. Other sessions are signed out with the account password
  (user-interactive auth) on password accounts; OAuth (MAS) accounts open the server's account
  page for that session (`account_management_uri`, action `org.matrix.session_end`) in the browser.
- **Keys file** (`networks/matrix/keys.rs`): export this device's message keys to a file the user
  picks (passphrase typed twice), or import such a file from any Matrix app. The core reads and
  writes paths, so the file passes through the app's cache directory and is deleted at once.

Verifying **other people** (`networks/matrix/trust.rs`): their profile sheet and a direct chat's
info show whether they are verified, not verified or their identity changed (asked from the
server each time). Verify starts an emoji comparison in the direct chat with them (made if there
is none), on the same screen code as for the user's own sessions (`ui/matrix/VerifyUserScreen.kt`);
the chat stays subscribed in sliding sync meanwhile so no step is missed. A changed identity can
also be accepted without verifying. Requests from other people pop up like those from the user's
own sessions.

### Messages

- **Formatting:** Matrix messages render their HTML body after the core sanitizes it to the
  spec's tag list (ruma-html `SanitizerConfig::strict`: no scripts, styles, event handlers or
  unknown tags; links limited to safe schemes; nothing runs in a WebView). WhatsApp's
  `*bold*` / `_italic_` / `~strike~` / `` `code` `` / ```` ``` ```` / `> quote` markup becomes the
  same safe subset (`networks/whatsapp/markup.rs`, everything else escaped). Plain-text links are
  clickable. A line break written in an HTML body's text shows as one (`softBreaksToBr` in
  `RichText.kt`): many apps, bridges and bots send Markdown's single line break ("soft break") as it
  is, which HTML would show as a space, though the sender typed a new line and the plain body has
  one. Breaks that only lay out the HTML (next to a block's tag) and those in `<pre>` are left
  alone. Estuary's own messages already send `<br>` (ruma turns soft breaks into hard ones). An
  **empty line** shows as one: between two paragraphs (`spaceParagraphs`), and HTML that only
  breaks lines gives way to the plain body, which has every line as typed (`onlyLines`). Sending,
  Markdown would fold several empty lines into one paragraph break, so they're kept
  (`keep_blank_lines` in `outgoing.rs`). `<name>` typed in a message is sent as text unless it's a tag
  the spec lets messages have (`mark_text_tags`): Markdown would pass it on as HTML, and the
  reader's app would drop it. The composer is a rich-text (WYSIWYG) editor (compose-rich-editor): bold, italic,
  strikethrough, code, code blocks, quotes, lists and links show as they're typed (from the
  formatting bar, the selection menu, or typed Markdown / WhatsApp markers such as `**bold**`,
  `> `, ```` ``` ````). Formatted messages go to Matrix as HTML with a plain body, unformatted ones
  as Markdown as before (pulldown-cmark); to WhatsApp as its markers. Drafts keep their
  formatting. Chat list previews show the formatting too, plus a thumbnail for photos and videos.
- **Slash commands** (a list appears on "/"; `/help` shows them all): Element's and FluffyChat's,
  e.g. `/me`, `/shrug`, `/plain`, `/html`, `/spoiler`, `/send`, `/react`, `/invite`, `/kick`,
  `/ban`, `/op`, `/topic`, `/roomname`, `/nick`, `/myroomnick`, `/join`, `/part`, `/msg`, `/dm`,
  `/create`, `/ignore`, `/whois`, `/markasdm`, `/hug`, `/discardsession`, `/roomupgrade`,
  `/clearcache`, `/logout`. WhatsApp has those it can do (groups, people, reactions). Other
  "/words" are sent as typed.
- **Reactions** (long-press a message, or tap a reaction to add / take back yours), **reply,
  copy, edit** (own text messages; WhatsApp allows 15 minutes) and **delete for everyone**.
- **Typing** shows above the composer and is sent while typing. WhatsApp only sends typing to
  people who are online, so Estuary shows as online while a WhatsApp chat is open on screen (like
  WhatsApp Web), and offline again when it closes. WhatsApp also says "recording audio…"
  (`NetworkTimeline::typing_activity`, `TypingActivity.recording`), sent every few seconds while
  the user records a voice note (`set_recording`). A WhatsApp direct chat's header is meant to show
  the other person online or last seen (`NetworkTimeline::presence`, from the presence updates
  whatsapp-rust passes on once the chat subscribed), but in 0.8.1 nothing arrives: the debug
  build's "following a WhatsApp contact's presence" line never shows, so `chat_opened` returns
  before subscribing (suspect: the chat id not parsing as a `Jid`). To fix in a later build.
- **Media:** pictures, stickers, videos, voice notes, audio and files in the timeline, fetched on
  demand into the app's cache (`EstuaryCore::load_media`; pictures under 8 MB load by
  themselves). A full-screen viewer zooms pictures and plays videos (media3), with share and
  save to the device's Pictures / Movies / Download folders. Selected messages (an album, say)
  save together ("Save all"). Avatars for chats, spaces and group senders (`load_avatar`):
  fetched only as they're shown (WhatsApp: at most three lookups at a time, never a sweep of
  every contact), kept on disk for three days, and fetched again when WhatsApp says a picture
  changed (its `PictureUpdate`, through `subscribe_avatar_changes`, which drops the cached copies
  and tells the app) or when the picture is opened full size. Matrix needs none of that: a new
  picture is a new URL. The app asks the core again every six hours (from its disk copy, mostly),
  and keys avatar images by a version bumped once a re-asked file may hold a new picture (Coil
  keys files by their change time, but only loads again for a new request). A WhatsApp file its
  servers no longer have (404/410) is asked of the phone again (0.8.1, whatsapp-rust 0.9's
  `media_reupload()`, `rust/crates/whatsapp/src/reupload.rs`): the phone uploads it anew and
  answers with a new direct path, kept in the `reuploads` table so later downloads start there.
  Such a download skips the encrypted-file hash check (`DownloadParams::reupload`): the new upload
  is encrypted again, under the old media key; the plaintext hash is still checked.
- **Sending:** the attach button picks photos and videos (several at once), takes a picture, or
  any file; each gets its own caption, pictures can be cropped, rotated and drawn on. Pictures are
  re-encoded to 1600 px (4096 px with HD), which also strips their location metadata; videos over
  720p are re-encoded to 720p H.264 unless HD is on. Hold the mic button to record a voice note
  (Opus in Ogg, with a waveform), slide left to cancel. Voice notes and audio play through
  `media/PlaybackService.kt`, a `mediaPlayback` foreground service that runs only while something
  plays.
- **Polls:** create (2 to 12 answers, one or several choices; on Matrix also whether votes show
  before the end), vote or change a vote, see results; end your own Matrix polls. WhatsApp votes
  are encrypted with the poll's secret; Estuary decrypts and stores them as they arrive (polls
  received before this version show without votes). WhatsApp polls can also let everyone add
  answers (`rust/crates/whatsapp/src/poll_answers.rs` builds those, and the added answers, which carry the stanza label
  phones expect), close at a set time, hide voters, or be a quiz. Unsent polls are kept as drafts.
  Results show before the user votes (a quiz's once answered). A Matrix poll that hides results
  until it ends shows them early only when the user asks, after a warning (every vote is in the
  room). The creator of a WhatsApp poll may add answers even when others may not. whatsapp-rust
  0.8 stores the secret inside the first added answer it opens as the poll's own, so it can't
  open later ones; Estuary opens those itself with the poll's secret
  (`poll_answers::open_added_answer`).
- **Scheduled messages** (hold Send): kept on the device (`scheduled/Scheduled.kt`) and sent by
  an alarm (exact if the user allows it) through the core, like a notification reply; failed ones
  are retried a few times, then wait for the user. That stays the default ("From Estuary"). Since
  0.8.1 WhatsApp chats can also have **WhatsApp keep it** ("On WhatsApp";
  `rust/crates/whatsapp/src/scheduled.rs`): whatsapp-rust 0.9's `scheduled().prepare(…)`
  seals the message under a fresh reveal key, sends the sealed envelope to the chat at once and
  gives WhatsApp's server the key with the time, and the server hands everyone the key then
  (`ScheduledMessageRevealed`). It works with Estuary closed, but only for text (and mentions), not
  replies, and only where WhatsApp's `SCHEDULED_MESSAGES_SENDER_ENABLED` flag is on for the
  account (else a clear error and the text stays in the composer). The user's held messages
  (made here, or on the phone: their copy comes with the key) are kept in `scheduled_out`, shown
  in the scheduled bar with Estuary's own and called off with `unschedule`; once WhatsApp posts
  one, it's stored as sent. **Others' scheduled messages** can't be read before their time by
  anyone (the key isn't on any device); their envelope waits in `sealed` and is opened on the
  reveal. Meanwhile a placeholder (`StoredBody::Scheduled`, "Scheduled message · arrives …")
  shows where it came, always: the user decided against a setting for it. WhatsApp itself shows
  nothing, so tapping it explains. The placeholder doesn't notify, count as unread, move the chat
  up or become its preview; the revealed message replaces it, dated then, and does all of those
  (`Inserted::Revealed`).
- **WhatsApp events:** phones now send invites to events WhatsApp keeps outside the chat, whose
  answers aren't messages; Estuary shows them as read-only cards (Add to calendar, Answer in
  WhatsApp) and lists upcoming ones across chats (Settings › Upcoming events).
- **Voice messages as text:** decoded to 16 kHz PCM on the phone and given to Android's
  on-device speech recognizer (`media/Transcriber.kt`, Android 13+); no audio or text leaves the
  phone.

### Other features

- **Chat list filters** like Element X (Unread, People, Rooms, Favourites, Low priority, Invites,
  network); favourites and low priority are Matrix tags and WhatsApp pins / archive, set with a
  long press.
- **Timeline:** swipe the space between messages left to see every message's time; swipe a
  message to reply (both networks). Settings › Gestures: which way that swipe goes (left, right or
  off) and how far, how far a chat in the list is swiped for its action (at most half the row), the
  vibration, and what a double tap on a message does (nothing, reply, or react with the first quick
  reaction). A left swipe is taken only from the message, so the times stay on the space beside it.
- **Settings:** one row per subject on the main page (Appearance, Messages, Chat list, Gestures, Emoji
  and reactions, Media, Notifications, Privacy, Calls, Links, and WhatsApp with such an account),
  each a page of its own (`PreferenceSection`), instead of one long Preferences page. The wallpaper
  is under Appearance.
- **Spaces** show their rooms and sub-spaces from the server's hierarchy, joined or not, with
  Join; WhatsApp communities appear as spaces.
- **New:** chat (people search in Matrix user directories and WhatsApp contacts), room or group,
  space or community, room directory, QR code scanner (matrix.to, wa.me and WhatsApp group invite
  links), and an invite link with its QR code.
- **Appearance:** theme, pure black, font, text size, density, preview lines, avatar shape,
  network badges, bubble color and corners, where message times show, tab labels. Colors: Estuary
  orange, a color of the user's ("fidelity", which keeps it as chosen), or the system's: Material
  You from the wallpaper on Android; on the desktop its accent color (Windows' DWM accent; on
  Linux the settings portal's, then GNOME's or KDE's setting), made as Android makes Material You
  ("tonal spot"). The system's are the default everywhere (orange where it has none) until the
  user chooses, and only a choice is stored (`color_chosen`). Before 0.10.0 Android started orange
  and stored that with any other change to the looks, so an orange stored back then doesn't count
  as a choice there.
- **The desktop:** pop-ups are centred dialogs; long lists of options in them scroll
  (`AppPopup(scrollable = true)`, only for content that doesn't scroll itself). The Spaces tab's
  filters are a menu behind a filter button at the right of the title bar, marked while any are on
  (phones keep the chips); the chat list's button is in two: the filter shows only unread chats at
  a click, the arrow beside it opens the menu of the others. Settings is on the rail, whose names
  follow the Tab labels setting. A message's hover bar sits beside it on its open side when the row
  has room, else over its far top corner; it goes once one of its actions is used, until the mouse
  comes back (focus shows it only from the keyboard). A double click on a message replies to it.
  A chat opened from the Search tab brings the chat list back beside it. **Hide the tab bar**
  (Settings › Appearance, or the button above Settings on the rail): the rail takes no room, and
  slides in over the chat list when the pointer reaches the window's left edge (or F6 moves into
  it), going once the pointer has moved off it (focus keeps it out until the pointer has been away
  since: a clicked tab takes focus too); a menu opened from it keeps it out
  (`ui/home/HidingRail.kt`). Only the rail: a first version hid the chat list too, in a navigation
  scene of its own, and Compose's layout failed when the list moved between scenes. File dialogs on Windows
  are Explorer's own (IFileOpenDialog/IFileSaveDialog through JNA, `WindowsFileDialogs.kt`), AWT's
  FileDialog elsewhere and as the fallback. Keyboard: Ctrl+K / Ctrl+F search (Ctrl+K also from the
  message box while the Search tab shows), Ctrl+1/2/3 the tabs, Alt+↑/↓ (and
  Ctrl+Tab, Ctrl+Page Up/Down) the previous or next chat, Alt+Shift+↑/↓ the previous or next
  unread one, Ctrl+N a new chat, Ctrl+, Settings, F6 / Shift+F6 between the rail, the chat list
  and the message box (`FocusRegions`), Ctrl+/ or F1 the list of them all (`ShortcutsSheet`). In
  search, ↑/↓ move through the results and Enter opens one; an opened chat has the cursor in its
  message box. Links and files open with Java's Desktop, else (Linux, where it needs GTK)
  `xdg-open`, then `gio open`; with no browser at all, the sign-in shows its link to copy, and the
  browser's return still arrives.
- **Keyboard first (the message box):**
  - **Choosing a message:** ↑ past the start of the text (in an empty box at once; otherwise the
    first ↑ takes the caret to the start) highlights the newest message, and ↑/↓ go through them
    (`TimelineUiState.keyboardTarget`, `ChatLooks.composerKeys`). A gallery counts as one message.
    Older messages load as the highlight nears the oldest loaded. ↓ past the newest, Esc, or sending
    lets go.
  - **Replying:** the highlighted message is the reply too (the reply bar shows it; one that can't be
    replied to shows as "Selected"), so text sent answers it, as in Telegram Desktop.
  - **Acting on it:** Enter in an empty box, Shift+F10 or the Menu key opens its menu, with its
    first row highlighted: ↑/↓ go through the rows (↑ from the first: the reactions, ←/→ among
    them) and Enter does the highlighted one. The menu keeps that highlight itself
    (`MessageActionsSheet`), rather than moving focus from button to button, so it always shows.
  - **Message commands:** `/edit [text]`, `/delete`, `/forward`, `/copy`, `/pin` / `/unpin`,
    `/star` / `/unstar`, `/link`, `/thread`, `/info`, `/select`, `/translate`, `/save`, `/retry`,
    `/history`, `/source`, and `/react` (without an emoji, the picker). Each acts on the chosen
    message and runs the same row of its menu, so it's there only where the menu has it
    (`messageActions` in `MessageActions.kt`, `CommandSpec.message`). Typing `/` with a message
    chosen suggests them first. `/edit` with none chosen edits the user's last message (the old
    ↑ shortcut).
  - **Chat commands:** `/attach`, `/search`, `/mute` / `/unmute`, `/unread` (marks it and closes
    it), `/call` / `/video`.
  - **No new Ctrl or Alt combinations:** the user asked for as little clash with the system's
    shortcuts as possible; emoji stay on `:`.
  - **Pop-ups and focus:**
    - Pop-ups take focus on their first control when opened.
    - Menus, the chat list and the emoji grid move focus with the arrow keys.
    - The emoji search picks the first result on Enter and goes into the grid on ↓.
    - The media viewer pages with ←/→, zooms with + / − / 0 and closes on Esc.
- **Android with a mouse or keyboard (DeX, Smart Connect, desktop windowing):** built for the
  input that's there, not for a device.
  - **A mouse or touchpad** (an `InputManager` listener) makes `Platform.mouseAndKeyboard` true. It's
    snapshot state, so screens follow it: the hover bar, right-click menus, text selection by
    dragging, centred dialogs, the rail, other screens beside the list. A pointer is a device with
    `SOURCE_MOUSE` that isn't also a pen, a touch screen or a game controller. A plugged-in or
    paired one (`InputDevice.isExternal`: USB, Bluetooth) always counts; a built-in or virtual one
    only on a desktop screen: Samsung DeX on (its `semDesktopModeEnabled` configuration field) or
    the app on a display other than the built-in one (Smart Connect, whose pointer from a PC is
    virtual; Ready For; DeX on a monitor), read as an activity resumes or its configuration
    changes. Phones carry built-in "mice" (Samsung's `sec_touchpad` for DeX's touchpad mode,
    virtual ones apps make): counted alone, as at first, they gave some phones the desktop's UI.
  - **Long presses** stay on (`Platform.touch`), for touch screens in DeX.
  - **A hardware keyboard** (the system's configuration) makes `Platform.hardwareKeyboard` true:
    the window's shortcuts (`EstuaryActivity.dispatchKeyEvent`, before the focused field, with an
    unclaimed Esc going back), the message box taking the cursor when a chat opens, and "Enter
    sends: Automatic". "Enter sends" is Automatic / Always / Never; the old switch's on became
    Always, its off Automatic on Android and Never on the desktop. The app's shortcuts are in
    Android's own list (Meta+/).
  - **The window:** MainActivity handles size, density, uiMode and keyboard changes itself
    (resizing a window doesn't start it again), has a minimum size, and keeps its process across
    entering and leaving DeX (Samsung's `keepalive.density`).
  - **Files:** files dragged from other apps attach (`FileDrop.android.kt`, with the drag's
    permission), and Ctrl+V pastes copied pictures and files.
  - **Not yet:** chats in windows of their own on Android.
- **WhatsApp names:** people known only by LID are linked to their phone numbers from group member
  lists and whatsapp-rust's LID map, so their address-book names show in history.

### Chats, groups and more

- **Chat info** for every chat, space and community, one layout for both networks: name, topic or
  description, photo, members by role with requests to join, invite (with suggestions as you
  type), invite links, notifications, leave, block and report. Matrix rooms also get every
  permission (power levels) and access setting (join rule, history visibility, guests, directory,
  addresses, server ACL, room version and upgrade); WhatsApp groups get WhatsApp's group settings
  (who may edit info, send and add people, approvals, disappearing messages). Members' roles are a
  choice (Admin, Moderator, Member or a custom power level), changeable only where allowed.
  Since 0.8.1 WhatsApp groups also have WhatsApp's newer settings: reports to admins, limiting
  frequently forwarded messages, recent history for new members, and only admins sharing the
  invite link (`ChatChange::AdminReports`, `RestrictForwarded`, `HistoryForNewMembers`,
  `OnlyAdminsShareLink`); WhatsApp chats mute for 8 hours, a week or always
  (`ChatChange::MuteUntil`, shown as "Muted until …"), and can be cleared or deleted here and on
  the phone (`Network::clear_chat`, app-state `clearChat` / `deleteChat` with the chat's last
  message as the range; media deleted too). The phone's clears, deletes and "delete for me" apply
  here as they sync (`rust/crates/whatsapp/src/sync_actions.rs`). Both directions wait for
  Settings › WhatsApp › "Clear and delete WhatsApp chats with your phone" (`whatsAppSyncDeletes`,
  `set_whatsapp_sync_deletes`), off by default while Estuary is in testing, at the user's call: a
  bug there deletes messages. While it's off, the rows don't show, the core refuses, and the
  phone's deletions are logged and skipped (not applied later). Stars sync either way.
  A picture set on a chat can be removed (`ChatDetails.has_own_avatar`: Matrix's `m.room.avatar`,
  a WhatsApp group's photo); in a Matrix direct chat that's "Use their own photo", since the room's
  picture hides the other person's.
- **Spaces and communities:** add and remove rooms (groups), create rooms in them, suggested rooms.
  Leaving a Matrix space offers to leave the rooms in it (and its sub-spaces) too, preselecting
  those in no other space of the user's.
- **Room events** between the messages (Settings › Messages › Room events): Matrix joins, leaves,
  name and topic changes; WhatsApp group events from its group notifications, kept as messages of
  their own (`rust/crates/whatsapp/src/group_events.rs`: people added, joining, leaving or removed,
  made admins or no longer, new subjects and descriptions). They aren't unread, don't notify, don't
  move the chat up and aren't its preview. Only events that arrive live (since 0.3.1) show:
  those in the history WhatsApp syncs aren't read yet.
- **Messages:** threads (and a room's list of threads; files and voice messages sent from one go
  into it), mentions, forwarding and multi-select,
  drafts, pinned messages, retrying failed sends, edit history and (Matrix) view source, stars,
  delete for me, reply privately (a reply bar in the person's chat and a quoted box with the group
  and sender on both networks; WhatsApp quotes natively, Matrix sends a quote and link that other
  clients show plus a `chat.estuary.private_reply` key Estuary reads; a file sent as the reply,
  a photo, voice note, GIF or sticker, carries it too: `MediaUpload.reply_from_chat`, the quote
  in its caption on Matrix), link
  previews (WhatsApp: the sender's; Matrix: the homeserver's, not in encrypted rooms unless
  allowed), search in a chat, a "new messages" divider, a gallery of media, docs and links,
  matrix.to links opened in the app. "Forwarded" labels (WhatsApp's own flag; on Matrix MSC4553,
  as Extera sends it: the original message inside, with a "Forwarded from … view original message"
  line for other clients that Estuary hides; tapping the label opens the original), with a switch
  in the forward dialog. **Message info** shows who it was delivered to (WhatsApp) and read by,
  with times. Messages of only a few emoji show large. Quotes (`>` in Markdown and WhatsApp,
  Matrix `<blockquote>`) show indented with a bar. A message's touch area includes the room beside
  it (swipe to reply, long-press, select), and long-pressing a photo or video acts on its message.
  Polls show who voted for what ("View votes"); "Seen by", who reacted, message info and voters
  open people's profiles. Scrolled up, a button jumps back to the newest message (with how many
  came in meanwhile).
- **Matrix references:** matrix.to links, `matrix:` links and written-out `@user:server` /
  `#room:server` show as pills with the person's or room's name and picture (looked up in the
  background; a plain clickable reference if they can't be found). People the server hasn't sent
  (lazy-loaded members, older senders) are looked up by name once per session, so senders,
  readers and reactors show names instead of IDs, and notifications show IDs in the text as
  `@Name`. WhatsApp mentions of people and groups show as pills the same way (names from the
  phone's contacts, the address book or push names), and as `@Name` in previews and
  notifications. Typing `#` suggests the
  account's rooms and spaces. Custom emoji from image packs show inline and can be sent from the
  emoji panel's Custom tab (searchable) or by typing `:`. People tagged with `@` are notified
  through `m.mentions` and linked the way Element, Element X and FluffyChat send them
  (`<a href="https://matrix.to/#/@alice:example.org">Alice</a>` in the formatted body, the name as
  typed in the plain body), so those apps show pills; captions and private replies too. "@room"
  (Matrix) and "@all" (WhatsApp groups, `nonJidMentions`) are offered first in the `@` suggestions
  of group chats and notify everyone: Matrix through `m.mentions.room`, which the server honours
  only for people the room's "notify everyone" power level allows; Estuary offers it either way.
  An incoming "@all" counts as a mention of you.
- **Composer:** an emoji panel in the keyboard's place (emoji drawn with the phone's own font from
  androidx emoji2's lists, Recent, search by name (Android's Unicode names, word endings ignored
  so "smile" finds "smiling", a few everyday words like "lol" or "thanks"; flags by country; it
  runs once typing pauses, off the main thread),
  skin tones by long-press and a default tone in Settings › Emoji and reactions;
  stickers: Matrix image packs, WhatsApp recent stickers; Matrix custom emoji); Bold, Italic,
  Strikethrough and Monospace in the menu over selected text; a formatting bar (also code
  blocks, quotes, lists and Matrix links) under the field, shown from the attach sheet. In
  WhatsApp groups "@" also suggests contacts who aren't in the group (an admin can add them). Optional: Enter sends;
  incognito keyboard (asks keyboards not to learn).
- **Sending:** share from other apps (and Direct Share; opened for a share, the app starts on the
  chat picker), Gboard GIFs and stickers (GIFs to WhatsApp are converted to looping MP4 on the
  device; a keyboard picture over 1024 px on its long side, such as Gboard's screenshot
  suggestion, opens the photo composer instead of going as a sticker), Matrix image-pack stickers, locations (Matrix: live, from a foreground service), contact
  cards, photos and videos from the camera app. Matrix stickers of your own go to your account's
  image pack (`im.ponies.user_emotes`, like Extera Next and FluffyChat): "Add" in the sticker panel
  (a picture, made at most 512 px PNG) or "Save as sticker" on a photo or sticker. Pack images
  without a usage count as emoji up to 128 px and as stickers above, so they don't show twice.
- **Albums:** four or more photos or videos in a row from one person (without captions or
  replies, each within a minute of the one before) show as one grid; WhatsApp's album headers
  aren't shown on their own.
- **WhatsApp payments** (UPI requests, payments sent, split bills, declines) show as text with the
  amount and note; Estuary can't pay.
- **Stickers and custom emoji:** WhatsApp's animated (Lottie) stickers play (`LottieSticker.kt`,
  read from the sticker's zip in memory); make a WhatsApp sticker from a photo; favourite
  stickers (kept on the phone) come first. Matrix image packs (`rust/crates/matrix/src/packs.rs`): the
  user's own pack and rooms' packs can be managed (Settings › Emoji and sticker packs, chat info),
  and custom emoji work as reactions (MSC4027, with the shortcode for other clients).
  Animated GIF and WebP pictures play (coil-gif).
- **Media:** auto-download per kind (photos, videos, files: never / Wi-Fi only / always), HD by
  default or not, received media copied to the gallery once (optional), first-page previews of
  PDFs, WhatsApp round video notes and looping GIFs, view-once media (opened once where WhatsApp
  delivers it to linked devices; else "open on your phone"). The viewer swipes through the chat's
  photos and videos (newer to the right), with sender and date.
- **Chat list:** favourites (Matrix tag, WhatsApp pin) stay at the top, after invitations
  (Settings › Chat list › Favourites at the top, on by default); swipe a chat right or left for an
  action of your choice, like mail (read/unread,
  archive, pin, mute; Settings › Gestures); a crossed-out bell and a quiet count on muted chats; an
  @ badge for unread mentions (WhatsApp counts them too: messages that mention you or answer you);
  chats in a Matrix space or WhatsApp community show its picture on their avatar and its name next
  to theirs, like WhatsApp (Settings › Chat list › Show spaces in the chat list). A space's or
  community's chats can also be grouped under one row for it, which opens the space: for every
  space (Settings › Chat list › Group chats by space), or one by one (the space screen's menu, a
  long press on one of its chats; long-pressing the group row shows its chats separately again).
  Grouping applies to the full list, not when a filter is on. A small clock with turning hands
  shows while your last message is still sending (also on the message in the chat). Tapping a
  chat's picture opens its info. The Search tab starts with an empty box each time it's opened.
- **Opening a chat** with unread messages starts at the first of them, under the "new messages"
  divider (Settings › Messages › Open at first unread message; on by default). "Open as bubble"
  is in the chat's info, under Notifications. Android opens a bubble by itself only for a chat the
  user has bubbled before; for others its bubble settings open and the chat's notification, posted
  without sound or pop-up, says which button does it, and stays for two minutes even when the chat
  is opened. (The messages channel's own `canBubble()` is no use for deciding this: it's false
  until the user touches that switch.) A bubble (and a desktop chat window) opens the
  chat's threads and their list in its place (`StandaloneChat`). Read elsewhere, a bubbled chat's
  notification is hidden rather than cancelled, which would close the bubble.
- **Locked chats:** lock a chat from its long-press menu: it leaves the list and search for a
  "Locked chats" row, opens only after fingerprint, face or the screen lock (the app lock's
  prompt; unlocked until the app goes to the background), and notifies as "Locked chat · New
  message". Opened from a notification, shortcut, link or bubble, it asks first.
- **Quick reactions:** the six offered first are yours to pick, or the ones you use most (each use
  adds to an emoji's score while all scores fade a little; Settings › Emoji and reactions).
- **Links into the app:** `matrix:` URIs, `https://matrix.to/#/…`, WhatsApp links (see
  [WhatsApp links](#whatsapp-links)), and `estuary://` followed by any of those
  (`estuary://matrix.to/#/@alice:example.org`, `estuary://wa.me/91…`,
  `estuary://matrix/u/alice:example.org`) open the person, room, message or chat. The web links
  aren't verified app links (we don't own the domains): allow them under the app's "Open by
  default" settings. The same links tapped inside Estuary open the same way.
- **Chat looks:** a wallpaper (colour or picture, dimmed), Matrix room events shown or hidden.
- **Unsupported messages** (Settings › Messages): kinds Estuary can't show as a line in the chat,
  per network: on for WhatsApp, off for Matrix, where they're mostly other apps' bookkeeping.
  Always shown, whatever the settings: messages that can't be decrypted, and WhatsApp's that only
  the phone can open. On Matrix, the kinds a room's widgets were allowed to use are left out
  (their data), and a list of kinds the user can edit (`hiddenEventTypes`; a trailing dot hides
  everything under it). The core keeps the listed kinds off timelines, unread counts and previews
  (`matrix_set_hidden_event_types`, with the app's preferences before it starts); an untouched list
  isn't stored, so a later version's own list replaces it.
- **Read more** (`ui/timeline/ReadMore.kt`): texts and captions over 24 lines show their first 18,
  fading out, with a button for the rest; ones a little longer than 18 show whole, as hiding a few
  lines saves nothing. The chat's list is anchored at the bottom, so opening one asks the list to
  make room below it first (`LocalMakeRoomBelow`): what's being read stays where it is. Texts too
  short to be cut skip all of this.
- **Links in messages, topics, descriptions and profiles** (`ui/timeline/LinkMenu.kt`): holding one
  (or a right click) offers Open and Copy, and what else fits: a WhatsApp number or an e-mail
  address is copied by itself, and a WhatsApp link opens in Estuary or the browser. Links are
  composables of their own that take the press, so the hold is noticed on its way down to them.
- **Matrix moderators** delete others' messages where the room's power levels allow it (`redact`),
  as WhatsApp group admins could.
- **People:** tap a name for their profile (About / status, role, Message, Block). Long-press any
  profile picture to see it full size (pinch or double-tap to zoom). WhatsApp profiles (0.8.1) add
  a business's details (category, description, address, email, website), Save / Rename contact
  (whatsapp-rust 0.9's `save_contact`, which reaches the phone's WhatsApp contacts) and the
  security code (the 60-digit Signal fingerprint, the phone-number form when the number is known,
  as WhatsApp's apps show it).
- **WhatsApp groups, more (0.8.1):** an admin deletes others' messages for everyone (revoke as
  admin, naming the original sender); where a group allows it, members report a message to the
  admins (`report_messages_to_admins`); pins last 24 hours, 7 days or 30 days, as WhatsApp asks;
  group invitations sent as messages show as a card with Join; changes to WhatsApp's shared chat
  theme show as a line ("… changed the chat theme", `StateChange::ChatThemeChanged`), but the
  theme isn't applied: its colour schemes and wallpapers are IDs into WhatsApp's own catalogue,
  which Estuary doesn't have, and Estuary's chat looks are its own.
- **Groups the user has left** (0.10.0; `chats.left_ms`, `ChatDetails.has_left`): the chat stays, with a
  line in the composer's place, and sends to it are refused before they go out. Being added again
  clears it.
- **Answers to a community's announcements** (0.10.0, `rust/crates/whatsapp/src/comments.rs`): only
  admins write in an announcement group, but anyone may answer a post, which WhatsApp sends as a
  "comment": a message encrypted once more with the post's own secret. They're kept with their post
  (`messages.thread_root`) and show as its thread, on the same screen as Matrix threads
  (`ChatDetails.answers_in_threads`), not in the chat, its preview or its unread count. They notify
  only if they mention the user, answer them or are on the user's own post. Estuary builds the
  envelope itself, as whatsapp-rust's own call picks the message id, which our stored copy, retry
  and receipts need to know first. Text only for now: whether phones show media sent as one is
  untested. A post can be answered while whatsapp-rust has its secret (30 days, and only posts
  received since linking).
- **Get history again** (0.8.1, Settings, on a WhatsApp account): asks the phone for the full
  history sync again (`request_full_history_sync`); it arrives and is imported like the one at
  linking.
- **Accounts:** profile (name, photo, About / status), privacy (read receipts, typing; WhatsApp's
  who-can-see settings; blocked people), one account per tab via a long press on Chats or Spaces.
- **Chat lists** (0.6.0): filter chips after the fixed filters in the Chats tab; long-press a chat ›
  Add to list. WhatsApp: its own lists, i.e. labels of list type `CUSTOM` in the `regular`
  app-state collection, which whatsapp-rust keeps (`Client::labels()`); a new list gets the next
  numeric label id, the next order and colour, written whole with whatsapp-rust 0.9's
  `labels().guard()?.write_label` (a rename keeps the label's colour and order;
  `rust/crates/whatsapp/src/lists.rs`). Stores linked before whatsapp-rust kept labels are rebuilt
  once per run. Matrix (`rust/crates/matrix/src/lists.rs`): a list is a private, unencrypted space
  only the user is in, created with a `chat.estuary.list` state event (content `{}`); its chats are
  `m.space.child` events with `{"via":[own server]}` (removed with `{}`). Sliding sync's required
  state (matrix-sdk-ui's fixed `DEFAULT_REQUIRED_STATE`) never brings that marker, so which
  spaces are lists is remembered in the SDK store (`estuary.chat_list_marks`): lists made here at
  once, and each other space the user created checked once with `GET /state/chat.estuary.list/`
  (404: not a list), in the background; until checked, such a space stays hidden. Lists are left
  out of the spaces stream (and of spaces' children, chat rows' space labels, grouping, "#"
  suggestions, the leave-space dialog) and of the chats. Other clients show them as spaces.
  Changes here wait (up to 5 s) until sync has them, so the lists read right after are current.
- **Usernames** (WhatsApp, 0.6.0): others' usernames come with the usync lookup Estuary already
  makes for their About; the user's own and its key from MEX `get_username` (linked devices can't
  set them). "@handle [key]" in New chat goes through whatsapp-rust's `find_by_username`, which
  whatsapp-rust marks experimental (built from WhatsApp Web, never seen answered).
- **Translation** (0.6.0): only what the phone has, nothing bundled. Android's on-device
  `TranslationManager` (only some phones, e.g. Pixels, have a translation service) with the
  language from the text classifier; otherwise `ACTION_TRANSLATE` to an app (Google Translate's
  pop-up when it's installed). `ui/timeline/Translation.kt`.
- **Encrypted history for people invited** (Matrix, MSC4268): matrix-sdk 0.21 shares a room's keys
  with people invited (when the history is visible to members and the user is cross-signed) and
  takes them when joining after an invite. Estuary only says so on the invite screen and in
  Message info (the timeline's `forwarder`).
- **Sticker packs by link** (WhatsApp, 0.6.0): `wa.me/stickerpack/<id>` is the pack id; the pack's
  JSON comes from `static.whatsapp.net/sticker?lottie=1&cat=sticker_pack_data&id=<id>`
  (whatsapp-rust `fetch_sticker_pack`, no account needed), each sticker downloads as WhatsApp media,
  and the icon is `static.whatsapp.net/sticker?img=<tray-image-id>`. Lottie stickers (`.was`: a zip
  of `animation/animation.json` and a WhatsApp-signed `trust_token` over it) are kept and sent byte
  for byte, as `lottieStickerMessage{stickerMessage{isLottie}}` like phones send them; re-made
  Lottie files would fail that signature. Beeper's bridge (mautrix-whatsapp) imports the same way.

### Background sync and notifications

`service/SyncService.kt`, a `specialUse` foreground service, keeps the connections open while
they're needed: whenever there is a WhatsApp account (WhatsApp has no push for linked devices),
and for Matrix when push isn't working or isn't wanted. It is started when the app opens (or right
after the first sign-in), by `BootReceiver` after a reboot or app update, and by Android after it
kills the process (`START_STICKY`).

**Matrix push** (`push/Push.kt`; Settings › Notifications › Matrix messages arrive by): each Matrix
account registers a pusher (`set_push`, format `event_id_only`, appended so accounts sharing the
device don't replace each other). With **Firebase** (the default) the homeserver calls Estuary's
gateway, Sygnal on estuary.devs.surf (`deploy/push/` in
[estuary-chat/site](https://github.com/estuary-chat/site)), which hands the room and event ids to
Firebase Cloud Messaging; with **UnifiedPush** the distributor's own Matrix gateway (found at its
endpoint's host, else UnifiedPush's public one) does it. A push starts the app (and with it the
core and `MessageNotifier`), whose sync brings the message and notifies it as usual; the push
service waits up to 15 s for that, not at all for a message that came already (the last 100 event
ids are remembered), and 2 s for a push without a message while the core runs. Each push that
arrives leaves a line in the system's log (`Push`: through what, no ids), since a sync could have
brought the same message.

The homeserver lists the pushers of all the account's devices without saying whose is whose, so
the app remembers the addresses this phone registered (`registered_addresses`) and `set_push`
removes only those when a new one takes their place. (Up to 0.9.0 it removed every other pusher of
Estuary's, so the last phone opened was the only one with push.) A pusher left behind by a
reinstall goes when the gateway reports its address as gone.

Firebase sends to the installation's id (`firebase_messaging_installation_id_enabled`,
`FirebaseMessaging.register`, `onRegistered`), which replaced the registration tokens used up to
0.9.0. Sygnal needs no change while Google accepts an id in the message's `token` field; once that
field goes, Sygnal has to send `fid` instead
([Google's guide](https://firebase.google.com/docs/cloud-messaging/migrate/tokens-to-fids)).
Firebase's settings come from `android/google-services.json` (read by `android/build.gradle.kts`,
no Google plugin); without it the build has no Firebase push. Firebase auto-init is off in the
manifest and turned on with Firebase push: nothing is registered unless that is chosen.

Onboarding asks for the notification permission and the
battery optimisation exemption (without it Android may not restart the service); Settings ›
Background shows both. When the default network changes, every account reconnects at once
(`EstuaryCore.reconnect`) instead of waiting for timeouts.

Notifications come from per-message events of the core (`subscribe_incoming`):

- **Matrix** (`networks/matrix/notify.rs`) reads the event cache: new messages and stickers from
  others, including ones that become readable once their keys arrive, filtered by the account's
  push rules (muted rooms, mentions-only) and the user's read receipts (read on another device:
  no notification). Messages that arrived while the app wasn't running are notified on the next
  start, back to the last one notified (at most a day). Reactions to your messages notify too
  ("Reacted 👍 to: …"; Settings › Notifications › Reactions: all chats, direct chats only by
  default, or off).
- **WhatsApp** reports live messages (also those delivered after reconnecting), except in chats
  muted on the phone (`mutes` table; on the first connect after updating, the chat settings are
  downloaded once more so earlier mutes are known too), and live reactions to your messages.

Chats can be muted from their long-press menu: Matrix stores it in the account's notification
rules (other Matrix apps follow), WhatsApp syncs it to the phone. Settings › a Matrix account ›
Notifications edits the account's push rules (`networks/matrix/notification_settings.rs`): all
notifications on or off (the master rule), the default for one-to-one and group chats (all
messages, or mentions and keywords; encrypted and unencrypted alike), @room mentions and keywords. Tapping a message search result
opens the chat scrolled to that message (loading older messages as needed) and highlights it.

`notifications/MessageNotifier.kt` keeps each chat's latest unread messages in one MessagingStyle
notification with **Reply** (sent through the core) and **Mark as read**, and removes it when the
chat is read anywhere or opened. Notifications, conversation shortcuts and bubbles show profile
pictures (from the core's avatar cache; initials if a picture isn't there within 3 seconds), and
messages keep bold, italic, strikethrough and code, with spoilers hidden and everything else as
plain text (`notifications/NotificationContent.kt`). `MessageNotifier` itself is shared
(`shared/…/notifications/`): what to notify, when to take it away and how often to alert are the
same everywhere, and each platform posts through `ChatNotifications` (Android's conversation
notifications; on the desktop the system's own, through Nucleus: Windows toasts, Freedesktop
notifications on Linux, User Notifications on macOS. One per chat with its latest message, plain
text, taken away when the chat is read; clicking one opens its chat, clicking the tray icon the
latest unread chat notified). Windows shows toasts only from an app with an identity: the MSIX's
package, or the installed app's Start menu shortcut (Estuary › Estuary, which the installers make
since 0.7.1) carrying the app's id `chat.estuary.desktop`, which Nucleus puts on it at start-up
(`desktop/…/SystemNotifications.kt`). Runs from Gradle find it only once an installed Estuary
has run; until then their notifications show in the window. The tray menu mutes them for 1 hour,
8 hours or until 8 tomorrow morning (calls still ring). The taskbar icon (Windows: an overlay on
the button; macOS: the Dock; Linux: launchers that read Unity's count) shows unread chats,
unread messages or a dot (Settings › Notifications), muted and archived chats left out.

### Privacy and updates

Estuary sends nothing to its developers by itself: no analytics, no ads, no tracking. Its own site, `estuary.devs.surf`
([estuary-chat/site](https://github.com/estuary-chat/site)), is static: what Estuary is, and the privacy policy (`/privacy`), which the Play listing and
Settings › About link to. 0.4.0 also clears what 0.3's update checks kept on the phone (their
usage-numbers choice and random ID, downloaded updates, their notification channel;
`updates/WhatsNew.kt`); the server's update API and the usage numbers it held were deleted on
2026-12-07.

- **What's new:** shown once after updating, from `changelog/<version>.md`, which the build bundles as the asset `whats_new.md`. It is also in Settings › About.
- **Checking for updates** (from 0.10.0; `updates/UpdateChecks.kt`, `rust/crates/base/src/site.rs`):
  asked once, also of people who update to it, and off until they agree. Then, while the app is in
  front, at most once a day the core asks GitHub for the project's releases and takes the newest
  that has a file for this system. A newer one is a notice over the chat list with a link to the
  download page; downloading and installing stay the user's. Settings › About has the switch and
  "Check now". Not in the app from Google Play (`getInstallSourceInfo`) or the Microsoft Store:
  they update it, and Play allows no other way.
- **Reporting a problem** (from 0.10.0; `reports/`, `ui/reports/ReportScreen.kt`): Settings › About ›
  Report a problem. Nothing is sent by the app: problems and ideas open GitHub's "New issue" page
  filled in, security problems an email or a Matrix chat with the text in the message box. The log
  is a file the user saves, reads and attaches. In it names, numbers, addresses and IDs are
  replaced with labels (`rust/crates/base/src/redact.rs`: the names the core knows, and anything that
  looks like an address or a number), and it never held messages.
- **After a crash** the next start offers a report, once. The app notes what failed and where,
  without the exceptions' messages, which may quote a chat (`reports/Crashes.kt`): uncaught
  exceptions on Android, window failures on the desktop, and from Android's own record failures in
  native code and "app isn't responding" while it was in front (`diagnostics/LastExits.kt`).

### MCP server (desktop)

Settings › AI assistants › MCP server lets AI apps on the same computer (Claude Code, Claude
Desktop, anything that speaks the [Model Context Protocol](https://modelcontextprotocol.io)) use
Estuary. It is **off by default**; what assistants may do is chosen under Advanced.

- **Where:** `shared/…/mcp/` holds what every platform could share: the settings and permissions
  (`McpSettings.kt`, the device-only `mcp` store, not in backups), the tools (`McpTools.kt`: the
  same core calls the screens make) and the protocol (`McpProtocol.kt`). The desktop runs it:
  `desktop/…/DesktopMcp.kt` (host, token, HTTP server), `McpBridge.kt` (stdio), `McpApprovalWindow.kt`.
- **Transport:** Streamable HTTP, JSON answers only (no event streams, nothing server-initiated),
  on `127.0.0.1:47823/mcp` (the port can be changed). Both protocol eras are served: the stateless
  2026-07-28 protocol (`_meta` on every request, `server/discover`, headers that must match the
  body, `resultType`, and `ttlMs` with `cacheScope: private` on `server/discover` and `tools/list`,
  which Claude's Cowork and Code sessions insist on) and the `initialize` ones (2025-03-26,
  2025-06-18, 2025-11-25; the session id only names the client). GET and DELETE get 405.
- **Who may connect:** a 256-bit token sent as `Authorization: Bearer`, compared in constant time.
  It is kept in the data folder outside the settings (`mcp-token.dpapi`, DPAPI-sealed on Windows;
  `mcp-token`, mode 600, elsewhere), so it is in no backup; New token replaces it. Requests whose
  `Host` isn't the loopback name or whose `Origin` is a web page get 403 (DNS rebinding, browsers).
  Other programs run by the same user can read the data folder anyway, so the token keeps out
  other users, web pages and sandboxed apps, not the user's own programs.
- **Claude Desktop extension:** Settings › MCP server › "Show the extension file" writes an MCP
  Bundle (`estuary.mcpb`, `ClaudeDesktopBundle.kt`; spec: github.com/modelcontextprotocol/mcpb,
  manifest 0.3) and picks it out in the file manager, to drag onto Claude Desktop's Settings ›
  Desktop app › Extensions (Manage) page; "Save a copy…" keeps one elsewhere. It isn't opened
  directly: Claude Desktop from the Microsoft Store registers no `.mcpb` file type, so opening the
  file reaches nothing there. The bundle is a `node` server
  (Claude Desktop has Node built in) whose script only runs the installed Estuary with `--mcp`,
  this install's path first, then where the installers put it. The spec documents only servers
  inside the bundle, hence the script rather than pointing at the app. It holds no secret: the
  token, the permissions and starting the app stay Estuary's. Not found, it answers every request
  with how to fix that. The script gives Estuary pipes of its own rather than handing on Claude
  Desktop's (from its packaged, built-in Node they didn't always work, and the server ended at
  once), and says on stderr, which Claude Desktop logs, which Estuary it started and how it ended.
  The web and phone apps can't use it: claude.ai reaches only servers on the internet (connectors
  by URL), and Estuary's stays on this computer.
- **Cowork and Claude Code plugin:** "Show the plugin file" writes `estuary-plugin.zip`
  (`ClaudePlugin.kt`: `.claude-plugin/plugin.json` and `.mcp.json`, claude.com/docs/plugins), to
  upload in Claude (your plugins › Add › Upload plugin). Its server runs this install's Estuary
  with `--mcp`. A plugin's local server runs only in Claude Code and in Cowork sessions on the
  computer, not in chats (the extension is for those). It holds no token, but the program's path
  (with the user's name in it on Windows) goes to Claude with it.
- **Inside another app's container:** started by a Microsoft Store app (Claude Desktop from the
  Store), `--mcp` runs in that app's MSIX container, where writes to AppData can land in that
  app's own folder. So it never starts Estuary from there (`WindowsPackage.foreign`): it asks for
  Estuary to be opened first. If an Estuary it starts ends at once (an older one without the MCP
  server has the data), it says so rather than waiting.
- **Claude Desktop** starts its servers itself over stdio: `Estuary --mcp` passes
  each line to the running app's server with the token it reads itself, adding the headers the
  stateless protocol wants, and starts Estuary in the tray if it isn't running (or has no token
  yet: the app makes it when its server starts). It opens no window
  and no core, and writes nothing but messages to stdout. The MSIX gets an execution alias
  (`estuary.exe`, in the user's PATH) for this: a packaged app's own path can't be run by others.
- **What assistants get:** tools behind eight permissions (see chats, read messages, find people,
  send, react, mark read, organise chats, edit and delete own messages); only reading by default.
  `tools/list` shows only the allowed tools; a tool turned off since is refused with a readable
  error (clients see list changes when they reconnect: no `listChanged`). Locked chats and
  accounts the user left out don't exist for assistants. While the app lock is engaged, every
  call is refused. Calls are limited to 120 a minute, 20 of them changes.
- **Asking first** (on by default): every message an assistant sends, edits or deletes waits for
  the user's OK in a small window over the others (two minutes, then no).
- **Activity:** what assistants did (tool, chat name, client name, outcome) is listed while the
  app runs, never stored. Nothing of the requests or messages is logged.
- **Mobile:** not yet. Options weighed: the desktop app as the bridge (assistants use the phone's
  accounts through the desktop's; nothing new on the phone), a server on the phone over the local
  network (a foreground service and an open port: battery and exposure), Android's AppFunctions
  (on-device assistants; the API is still young), and a tunnel the user runs (Tailscale). A relay
  of ours is out: chats would pass a server.

### Calls

The call button in a chat's top bar (and "Call" as a chat-list swipe) works per network:

- **Matrix: MatrixRTC calls, compatible with Element X and Element Call** (on by default;
  Settings › Calls). Voice, video and screen sharing; rooms with a call
  going on (from their call memberships, looked at after every sync) show a join button in the
  chat list. Estuary doesn't use Element Call (AGPL-3.0, and it would mean loading
  someone's web app): the Rust core does the Matrix side (`rust/crates/matrix/src/calls.rs`) and the app
  plays the media with LiveKit's Android SDK (`calls/ActiveCall.kt`).
  - **Joining** needs the room's "Start or join calls" permission (power level for
    `org.matrix.msc3401.call.member`; rooms Element made for calls allow everyone, others often
    only moderators). Then a `org.matrix.msc3401.call.member` state event per device (state key
    `_@user:server_DEVICE_m.call`, 4-hour expiry, renewed hourly). Where the homeserver supports
    delayed events (MSC4140), an empty one is scheduled 20 s ahead and kept back every 5 s, so a
    device that dies leaves by itself; leaving sends it at once. If it went out anyway (the app was
    paused, the network dropped), a new one is scheduled and the membership sent again.
  - **Media server:** the LiveKit server the oldest member prefers; the first one in uses the
    homeserver's (MSC4143 transports, else the well-known `rtc_foci`). The token comes from its
    `/sfu/get` service for an OpenID token from the homeserver. No LiveKit server named: no calls.
  - **Ringing:** starting a call sends an `org.matrix.msc4075.rtc.notification`: "ring" in direct
    chats and rooms of two, a notification elsewhere. Others' notifications are read from the event
    cache (decrypted, like messages; `notify.rs`). In direct chats and rooms of two they ring
    (whatever the caller asked for): a call-style notification with Answer and Decline, full screen
    over the lock screen, until answered, declined (an `m.rtc.decline` goes back), given up by the
    caller, or 30 s pass (then "Missed call"). Android 14+ rings full screen only with "full screen
    notifications" allowed; Settings › Calls offers the switch while it isn't. Elsewhere a quiet
    "started a call" notification has Join. A direct call nobody answers ends after 40 s, and ends
    when the other side leaves.
  - **Encryption** (encrypted rooms): each device encrypts its media with its own random 16-byte key
    (HKDF, as Element Call does) and sends it to the call's other devices as an Olm-encrypted
    `io.element.call.encryption_keys` to-device event; new devices get it when they join. Keys are
    taken from Olm-encrypted events only, with or without the `session` field. Keys aren't rotated
    when someone leaves (they're off the media server by then).
  - **Servers:** only the homeserver, the call's LiveKit server and the homeserver's TURN servers.
    The media connection is given those TURN servers and a STUN entry on the LiveKit server's own
    host, which makes LiveKit skip both its built-in fallback (Google's STUN servers) and any STUN
    servers the LiveKit server lists (some list Google's or Twilio's).
  - **The call screen** shows everyone's video (a shared screen first) or picture, who's
    speaking and who's muted, with microphone, camera, switch camera, screen sharing (Android's
    screen capture prompt, then LiveKit's media-projection service), sound output (speaker, phone,
    headphones, Bluetooth) and hang up. Held to the ear in a voice call, the screen goes off.
  - **Layouts** (shared, `calls/CallLayout.kt` and `CallTiles.kt`; both apps): Auto, Spotlight or
    Grid, picked in the call and kept (`callLayout`), with the self view's corner
    (`callSelfCorner`). Auto: one other person large with the user's own tile floating (dragged
    anywhere, it snaps to the nearest corner; a tap swaps it with the large one), three or more in
    a grid sized to fill the space, a screen share large. Spotlight: one person large (pinned,
    else the newest screen share, else the active speaker or the first with video), the rest in a
    filmstrip beside it when wide and below when tall. Grid: everyone the same size. For the call
    only (`CallArrangement`): a pin (tap, double-click or the tile's menu), full view (only that
    tile, the controls hiding after 3 s), the grid's order after dragging tiles (long-press first
    on touch), a hidden self view, and on the desktop tiles in windows of their own
    (`CallTileWindow`, optionally kept on top; they close when that person leaves). The desktop's
    call window also goes full screen (F11). Android's picture-in-picture shows the pinned tile.
    Layout choices are plain functions, tested in `CallLayoutTest`.
  - **In the background** a foreground service (microphone, camera) keeps the call going, with an
    ongoing-call notification (the system's call pill) to return or hang up. Leaving the call
    screen with video on (any side) shows it picture-in-picture; a voice call just goes to the pill.
  - **On the desktop** the core plays the media: `rust/crates/desktop-calls` (LiveKit's Rust SDK
    with LiveKit's prebuilt WebRTC, desktop targets only) behind `MatrixCall.connect_media`
    (`rust/core/src/api/call_media.rs`). Joining, keys (into LiveKit's key provider inside the
    core), servers and encryption are as above. The microphone goes through WebRTC's own audio
    device module (its echo cancelling and noise suppression); the others play on the default
    output. The camera (nokhwa: Media Foundation on Windows, V4L2 on Linux; uncompressed formats
    only, so no JPEG decoder) opens with any usable format and then takes the best it offers:
    15 fps or more, then the size nearest 640×480, then nearest 30 fps, NV12 before YUYV
    (`best_camera_format`). nokhwa's own "closest" only considers the one format it's given at
    exactly that size, and Linux webcams rarely have NV12, so it failed there ("Failed to
    Fufill"). It feeds a LiveKit video source published as the
    camera; everyone's latest picture is kept in the core, and the call screen asks for it each
    time a tile draws (`CallMedia.video_frame`: RGBA, upright, scaled down to the tile, a serial to
    skip pictures already shown). The shared call screen opens in a window of its own
    (`calls/CoreCalls.kt`, `desktop/…/CallWindow.kt`); closing it hangs up, and quitting leaves
    the call first. Sharing the screen asks which screen or window (WebRTC's desktop capturer,
    up to 1920 pixels at 15 fps, published as a shared screen; not shown back to us). No camera
    choice yet. Calls ring in a small window over the
    others with a generated ring tone (`calls/CallRinger.kt`, `desktop/…/RingingWindow.kt`);
    closing it stops ringing here without declining, and a missed call is a notification. The
    bindings are the same everywhere, so Android's core has these too, answering "unsupported". Windows builds link the C runtime statically (`+crt-static` in
    `rust/.cargo/config.toml`, as the prebuilt WebRTC is built), and the prebuilt's headers want
    Windows SDK 10.0.26100: with an older SDK, `CL=-DNTDDI_WIN11_GE=0x0A000010` (set there too)
    stands in. Its licence notices (FFmpeg's LGPL-2.1 among them, for H.264) are in the desktop
    app's licence list.
- **WhatsApp in Estuary (the default):** Settings › Calls › WhatsApp calls (In
  Estuary; switching back to it from another choice shows a warning: these calls don't look exactly
  like the official apps', Opus instead of WhatsApp's own MLOW codec, which WhatsApp could notice).
  Voice and video calls with one person, made and answered on the same call screen as Matrix
  calls (tiles, our camera small in the corner, picture-in-picture, screen sharing).
  - **The core** (`rust/crates/whatsapp/src/calls.rs`) uses whatsapp-rust 0.9's `voip-encoded` and
    `voip-relay-native` features: its signalling, relays and SRTP, with WhatsApp's native-Opus
    profile (16 kHz, one packet per 60 ms, PT 120), and `voip-libopus` to encode the microphone
    the way WhatsApp's apps do: one 60 ms SILK frame per packet, 24 kbit/s (libopus, BSD-3-Clause,
    built with CMake; Windows builds use the SDK's Ninja). Android's own encoder can't make that
    shape (20 ms frames), and WhatsApp receives but doesn't play other shapes. Not `voip-mlow` (a
    reimplementation of Meta's codec). The relay's DTLS certificate takes a P-256 key, which
    whatsapp-rust 0.9 asks rcgen for itself (0.8 took rcgen's default, P-384 from 0.14.11, which
    the relay refused, so 0.8.0 pinned rcgen 0.14.10). Answering a call with one person, the core also sends the answering
    side's `<relaylatency>` (the relay its media dials) and `<transport>` (round 1), each in a
    `<call>` with an `id` (`announce_callee_relay` in `calls.rs`): whatsapp-rust sends these only
    as the caller (its #1098, #1794), and without them the relay carried nothing to or from the
    answering device, so answered calls were silent both ways while calls we made worked (found
    2026-12-13; the same fix as an upstream fork's commit 424a868, nothing merged upstream yet).
    Video is H.264 both ways (Annex-B access units with capture times,
    `TimedVideoFrame`). The camera goes on and off mid-call: on in a voice call asks the other side
    to switch (`start_video`; unanswered within the library's 5 s, it's off again and the user is
    told), on again in a video call `resume_video`, off `stop_video`. The other side asking is
    accepted at once, as WhatsApp's apps do, with our camera left off until the user turns it on.
  - **The app** (`calls/WhatsAppAudio.kt`) records the voice-call microphone (the phone's echo
    cancelling and noise suppression) and hands the core 16 kHz PCM; the other side's packets go
    through Android's Opus decoder to a voice-call output. AudioSwitch picks earpiece, speaker or
    headset (the speaker once there's video, unless the user picked). Mute sends silence.
    `calls/WhatsAppVideo.kt` captures the camera with WebRTC's Camera2 capturer (640×480, 15 fps),
    draws each picture upright into a MediaCodec H.264 encoder's input surface (Constrained
    Baseline, 600 kbit/s, SPS/PPS before each keyframe; its own encoder because WebRTC's factory
    only takes Qualcomm and Exynos H.264 encoders) and decodes the other side's with WebRTC's
    MediaCodec decoder, turned by the picture's rotation. Both feeds draw in the call screen's
    LiveKit renderers (`CallVideo`), sharing one EGL context; the other side's tile shows their
    camera while pictures come. Sharing the screen (WebRTC's MediaProjection capturer, started
    from LiveKit's media-projection service) sends it in place of the camera, up to 1280 pixels
    on the long side at 1.2 Mbit/s, its last picture repeated while it's still; whatsapp-rust
    marks a shared screen only in group calls, so the other side sees it as video. Pictures come
    from the other side turned by WhatsApp's rotation, which counts the other way to WebRTC's
    (a phone held upright sends 1: a quarter turn left).
  - **On the desktop** (voice, with one person or a group) the core plays the sound itself
    (`rust/core/src/api/whatsapp_sound.rs`, `WhatsAppCall.start_device_audio`): cpal opens the
    default microphone and speakers, WebRTC's audio processing (from LiveKit's WebRTC build)
    cancels echo against what plays, suppresses noise and controls gain on 10 ms frames, and
    WebRTC's resampler goes between the devices' rates and the call's 16 kHz mono. The other
    side's Opus packets are decoded in the core (libopus); a group call's mixed sound plays as it
    comes; about 100 ms is kept back against uneven packets. Nothing passes through the app.
    Video too (`rust/crates/desktop-calls/src/encoded_video.rs`, `WhatsAppCall.start_device_video`):
    the camera (15 fps, 600 kbit/s) or a shared screen or window (up to 1280 pixels, 10 fps,
    1.2 Mbit/s) is encoded to H.264 Constrained Baseline, one slice, a keyframe every 2 s and
    when asked; the others' pictures are decoded per participant on a thread of their own, a
    keyframe asked for when one doesn't decode, and shown like a Matrix call's. The codecs are the
    ones LiveKit's WebRTC build already carries (OpenH264's encoder, FFmpeg's H.264 decoder),
    reached through two small shims compiled against its own headers (`h264_encoder.cpp`,
    `h264_decoder.c`, built by `build.rs` with `webrtc-sys-build` finding the headers): no second
    codec library, so nothing new to license and no clashing symbols. LiveKit's Linux builds
    rename every symbol of that FFmpeg `LK_<name>` (llvm-objcopy in its
    `webrtc-sys/libwebrtc/build_linux.sh`, against a system FFmpeg), so on Linux the decoder shim
    calls the renamed ones (`EST_FFMPEG_LK_PREFIX`); Windows' are plain. On macOS that FFmpeg is
    built without its H.264 decoder (the Mac build keeps FFmpeg's default "Chromium" branding),
    so `h264_decoder_mac.c` decodes with the system's VideoToolbox instead (the same three
    functions; Annex-B in, NV12 out, split to I420). macOS's camera is AVFoundation through
    `camera_mac.m` (NV12 at 640×480, asking for permission the first time) instead of nokhwa,
    whose macOS backend labels every frame grey; sharing the screen goes through ScreenCaptureKit,
    with macOS's own picker, and macOS asks for Screen Recording itself.
  - **0.8.1:** the other side's mute shows on their tile (`PeerMuteChanged`; in group calls each
    participant's), and "Poor connection" while their sound stalls (`AudioReceptionStalled` /
    `AudioSilent`, cleared by the next packet); muting in a one-to-one call is announced too.
    **Call links** (`call.whatsapp.com/voice/<token>`, `/video/`): tapping one asks, then joins
    with whatsapp-rust 0.9's `voip().call_link(…)`, which runs as a group call (its waiting room
    included: the call connects once its maker lets the user in); "Call link" in a WhatsApp chat's
    attach menu makes one (`create_call_link`) into the composer. A link's call has no chat, so the
    call screens get the link as its chat id and carry it where a ringing call's id goes
    (`calls/CallLinks.kt`: `callLinkAnswer`), through Android's call activity unchanged. With
    WhatsApp calls in Estuary off, the link opens in WhatsApp.
  - **Ringing:** offers ring like Matrix calls (full screen, Answer/Decline, missed call), only
    when the WhatsApp app isn't installed unless "Ring here too" is on. Ringing stops when the
    caller gives up or another of your devices answers or declines. Estuary asks once at start to
    allow full-screen notifications (Android 14+).
- **Calls in chats:** one entry per call (`StateChange::CallLog`: voice or video, how it went, how
  long), drawn as a chip with the time; tap to call back (Matrix: join). WhatsApp's come from the
  calls this device saw and from WhatsApp's call history (calls taken on the phone, synced through
  app state, and the history from linking; `rust/crates/whatsapp/src/call_log.rs`), in chats that exist;
  they move the chat up and can be its preview, never unread. Matrix's from call notifications.
  - **Not yet:** calls during another call (they don't ring here), push (calls only ring while
    Estuary is connected), and a peer that insists on MLOW can't be heard.
- **WhatsApp: handed to WhatsApp or the phone app** (Settings › Calls). One call
  button, no voice/video choice: WhatsApp has no public way to start a call, so it decides. With the contacts permission, Estuary opens WhatsApp's own "Voice call" row
  of the contact (`vnd.com.whatsapp.voip.call`); otherwise the chat opens in WhatsApp. Intents name
  WhatsApp's package, so they never come back to Estuary's own wa.me handling. "Phone call" opens
  the dialer with the number. Group chats have no call button (WhatsApp offers no way in for group
  calls).

### Widgets (Matrix room widgets)

Web pages added to a Matrix room (`im.vector.modular.widgets` state, or `m.widget`), with the
widget API (called "extensions" in 0.9.0; what they stored keeps that name, `preferences("extensions")`): a page can read and send events in the room as far as the user
lets it. On by default, no setting (the user's call: tested and shipped directly).

- **Listing** (`rust/crates/matrix/src/widgets.rs`): sliding sync doesn't fetch widget state
  (matrix-sdk-ui's required state leaves it out, and there's no way to add to it), so the room's
  whole state is fetched when its chat opens (`/state`; at most every half hour, as the sync can
  miss a closed room's widget events; not in rooms of more than 2,000 members, where it's mostly
  members), and the widget events the sync does bring, in any room, are kept in memory. Element
  Call widgets are left out (calls are native); Jitsi ones open the meeting's own page outside the
  app (Jitsi Meet or the browser), not in a web view.
- **Adding and removing** (chat info › Widgets, the attach sheet's Widgets, the chat's
  list of them), for those whose power level allows `im.vector.modular.widgets` state: a web
  address and an optional name (the site's if left out) becomes a custom widget, as Element's
  `/addwidget` makes; removing empties its state.
- **The list to pick from** (from 0.10.0; `widgets/AddWidget.kt`, `rust/crates/base/src/site.rs`): Add
  widget shows the widgets of Estuary's own site, in groups, as a grid that has room for many, with
  a search. Picking one says what it is, with a page to try it on. The list is
  `https://estuary.devs.surf/widgets.json`, fetched when Add widget opens, so new ones need no new
  app; if it can't be fetched, adding by address still works.
- **In the chat** (`shared/…/widgets/WidgetsUi.kt`, `WidgetsViewModel.kt`):
  - a one-line chip above the messages lists them until it's closed; it comes back when the room's
    widgets change, or from Widgets in the attach sheet or chat info;
  - a widget opens over the bottom of the chat (a wide window: in a pane beside it, its width
    dragged by the handle between them and remembered per widget), can move up
    above the messages (the chat stays usable; height adjustable) or to full screen under a short
    bar;
  - above the messages it can take the chat's top bar's place (its menu; remembered per widget),
    with a back arrow in its own bar;
  - while the chat's keyboard is up, one above the messages gets shorter with the space there is. It
    used to fold to its bar, which took its page off the screen: pages that refresh when they're
    shown again (the ludo game) started over after each message sent;
  - each opens where it was last; the page never reloads when it moves (`WidgetPage`), and stays
    open on a trip to the chat's info (the view model is the chat entry's);
  - its bar always shows its site next to its name, so a page passing itself off as something else
    is easier to spot.
- **Asking the user** (remembered per widget and address, on the device; `WidgetPrefs`):
  - before the first open: whose it is and what its address gives it (Matrix ID, name, picture,
    room ID);
  - the capabilities it asks for, in plain words (`Capabilities.kt`), reading messages flagged as
    decrypted ones; only those granted and asked for are given;
  - OpenID tokens: matrix-sdk hands them out without asking, so the widget's requests are held in
    the core until the user answers, and refused ones get a "blocked" reply from there.
  - all the capabilities a widget names: the driver parses them into what it models and drops the
    rest (an upload of a file), so it would neither ask about those nor report them approved, and
    widgets checking for them (Nordeck's) stayed "missing capabilities". The core takes the
    widget's own list from its answer, the user is asked about all of it, and the driver's
    `notify_capabilities` is completed with everything granted.
  - more capabilities asked for while it runs (MSC2974, which matrix-sdk's driver lacks and
    doesn't advertise): the core answers the request, adds the version to the driver's list, and
    the app asks for just the new ones. Allowed, those the driver doesn't model are given at once
    (a `notify_capabilities` of the core's own); if any it does are among them, the widget
    starts again and is granted them with the rest (the driver can't add any to a running widget;
    Element Web adds them live). What was allowed midway is given at every start, though the
    widget doesn't ask for it again.
  - Menu › Ask for permissions again forgets the answers.
- **Reading "everything":** widgets built on Nordeck's toolkit (Neoboard, Neochoice) read events
  with a limit of `Number.MAX_SAFE_INTEGER`, which the driver parses as a 32-bit count and refuses
  the whole request, so whiteboards wouldn't load and polls showed no create button. The core
  fits the limit to 1,000 (a page of `/messages`; state reads don't use it) before the driver
  reads it; Element Web reads what it holds for such requests. Requests sent without `data`
  (`content_loaded`) get an empty one, as the driver refuses them otherwise.
- **History the driver can't read** (`widgets/history.rs`), answered in the core with only what
  the widget may receive:
  - relations (MSC3869 `read_relations`, advertised in `supported_api_versions`): Neoboard loads
    a board's snapshot and its pieces as events related to it, and the widget library refuses to
    ask a client that doesn't advertise the version, so boards showed "Unable to display the
    board";
  - events (not state) in encrypted rooms: the driver asks the server for events of the type,
    which there sees only `m.room.encrypted`, so it found none. The core reads the newest page of
    encrypted events (1,000) and keeps those of the type once decrypted (relations alike), as
    Element Web's client does.
- **Dialogs** (MSC2790 modal widgets): a widget can ask to show a page of its own in a dialog
  (Neochoice's "Create new poll" form). The app shows it over the chat, dimmed, with its title,
  site, page and up to three buttons it asked for (the first at the end, as in Element). It runs
  as a widget of its own (`modal_<opener's id>`): it asks its own questions, and once it has its
  capabilities it's sent what it was opened with (`widget_config`). Its buttons tell it they were
  pressed (`button_clicked`), and it turns them on and off (`set_button_enabled`). When it closes
  (`close_modal`) the opener gets its data; closed by the user (Back, the close button, a tap
  beside it, `m.close`), `{"m.exited": true}`. One at a time; it closes with its opener. On the
  desktop the pages under it step aside while it's open, and every page while a widget's
  question is up (they would draw over the question where they meet).
- **Their data in the timeline:** Nordeck's widgets keep their data as room events (a board's
  pieces, poll votes), which showed as "Unsupported message", one bubble each. `net.nordeck.` is
  among the types kept off timelines with the senders' other bookkeeping, as are
  `chat.estuary.widget.` and what the user adds (see "Unsupported messages"); the kinds an allowed
  widget asked to send are hidden in its room without being listed (`dataTypes`).
- **The page:** a host page (`composeResources/files/widget/host.html`) holds the widget in a
  sandboxed frame of its own origin and passes the widget API's messages between it and the app,
  as Element Web's page does: the URL's placeholders are filled in as Element Web fills them, and
  `widgetId` and `parentUrl` are added. One is ours, `$chat.estuary.client_colors`: 29 colours of
  the app's scheme as shown (`ColorScheme.forWidgets`; RRGGBB joined with dots, in a fixed order
  our widgets rely on: they take all or none). When the looks change, the open widget and its
  dialog get the widget API's `theme_change` with the theme's `name` and, under
  `chat.estuary.client_colors`, the colours; one that starts over at its old address is told
  again. Messages are taken only from the frame's own window and
  origin and sent only to it. New windows and top-level navigation go to the browser; no camera,
  microphone or location. A widget that starts over after it has begun (its page reloaded, or
  moved to the browser) gets a fresh widget driver in the core, as a driver goes through the
  widget API's opening steps once; the page stays (`WidgetBridge.restarted`).
- **The room's state for widgets** (`widgets/full_state.rs`): the SDK's driver reads state from
  the store, which with sliding sync holds only a few types (members lazily): a widget's own state
  (a whiteboard's) never reached it and widgets waiting for it never started. When a widget opens,
  the room's state is fetched (not in rooms of more than 2,000 members) and kept current from the
  live sync while it runs, and the driver's first `update_state` and its replies to state reads are
  completed from it, only with events the widget's granted capabilities cover.
- **Element's integration manager** (`widgets/integrations.rs`): its widgets (scalar.vector.im
  under `/api/` or `/_matrix/integrations/v1/`, as Element decides) work only with the user's
  token there in their address (`scalar_token`). Before one opens, the app asks once per account
  (again if the manager's policies change), showing its policies; agreed, an OpenID token is
  exchanged for one there (`account/register`, terms accepted if it asks), kept in memory for the
  session. Declined, the widget opens without it.
- **Sites that refuse frames** (`widgets/framing.rs`): many web pages forbid being shown inside
  another page (`X-Frame-Options`, CSP `frame-ancestors`), and a widget that's an ordinary site
  may be one; the web view would only show its error page. Alongside the page's start, the core
  reads the site's response headers (a GET with no cookies, the body not read; once a session per
  address) and decides as browsers do, for the host page's origin; a refusal closes the page for a
  card offering the browser, and "Show here anyway" in case the check is wrong. Unreachable or
  unclear counts as allowed.
  - Android: the host page comes from the app itself at `https://appassets.androidplatform.net`
    (WebViewAssetLoader), and a web message listener offered only to that origin's top frame carries
    the messages (the widget's frame never gets it). Third-party cookies are on for the web view, or
    widgets that sign in would be signed out at once.
  - Desktop: the host page comes from a listener inside the app (`WidgetHostServer`:
    127.0.0.1, a random port, that one page), so `parentUrl` is a real http origin. The page shows
    in the system's own web view (WebView2, WKWebView, WebKitGTK) through wry
    (`rust/crates/webview`), laid over the part of the window Compose keeps for it
    (`EmbeddedWidgetPage`): moving the widget moves the view, nothing reloads. On Windows and
    Linux the views run in a helper program, `estuary-webview-host`, started when a widget
    first opens and ending with the app's pipe to it (JSON lines over its standard input and
    output; `main.rs` has the protocol), which places them in the app's window from outside. In
    the app's own process WebView2 took the Java VM down while being created (an exception it
    raises and handles itself is fatal to the VM there; a plain Win32 program with the same code
    is fine), and on Linux GTK and WebKitGTK would share the process with Java's own GTK use. If
    the helper ends, its widgets carry on in the browser. On macOS a view can only be in its
    own process's windows, so the app loads the crate as a library (JNA) and the views run on the
    main thread. The helper is per-monitor DPI aware (v2) as a whole process: Windows runs each
    window procedure in its window's DPI mode, and while the helper's own window was unaware,
    every move of a view was scaled by the display's scale (the page drawn off to the side, black
    and white around it). The view draws over anything Compose draws there,
    so it hides while a menu covers it (`CoversWidgets`); the widget's own menu is a row
    over its bar instead, which never covers the page. Created shown (unless covered) and resized
    a pixel whenever shown again: WebView2 made hidden or shown without a resize could stay blank. Messages from
    the page count only from the host page and with its secret (in its fragment, which the
    widget's frame can't read), since wry's message handler is open to every frame on macOS and
    Linux. Where the view can't run (no WebKitGTK, Java's own Wayland windows, the helper or
    library missing, or the view failing), the same page opens in the system browser instead
    (`BrowserWidgetPage`), talking to the app through that listener (an event stream one way,
    posts the other, each with the session's secret, the listener's Host and the page's Origin
    checked). Nucleus's web view was the first choice but works only in Nucleus's own windows,
    not Compose's AWT ones; bundled Chromium (JCEF) was ruled out for its size.
    - Linux: the helper runs GTK on X11 (Java's windows are X11, under Wayland through XWayland);
      the DEB and RPM depend on WebKitGTK 4.1 (found in the helper's ELF needs), the AppImage
      uses the system's, or the helper can't start and widgets open in the browser.
- **Not yet:** camera and microphone for widgets, "always on screen" widgets, and Element's
  widget layout (`io.element.widgets.layout`, which pins widgets to the top of a room).

### WhatsApp links

Links clicked anywhere in Estuary (and links from other apps, once allowed in Android's "Open by
default") open in Estuary (`links/WhatsAppLink.kt`, `links/DeepLinks.kt`):

- `wa.me/<number>`, `wa.me/send?phone=`, `api.whatsapp.com/send?phone=…&text=…`,
  `web.whatsapp.com/send`, `whatsapp://send`: the chat with that number (started if new), with
  `text` in the composer; a business's catalog (`wa.me/c/<number>`) and product links open its chat;
- `wa.me/?text=…`: the share sheet, to pick a chat;
- `wa.me/qr/<code>` (contact QR) and `wa.me/message/<code>` (business link, with its message): the
  core asks WhatsApp who they lead to (the `w:qr` query);
- `chat.whatsapp.com/<code>`: a sheet with the group's name, description and size, then Join, Ask
  to join (approval needed) or Open;
- with several WhatsApp accounts, a sheet asks which one; with none, the browser.

Call links (`call.whatsapp.com/voice|video/<token>`, also `web.whatsapp.com/call/…`) ask, then
join the call in Estuary (see Calls). The website opens like other links; channel links (`whatsapp.com/channel/…`) open
a sheet with the channel and Follow (see below). Settings › Links › "Open
WhatsApp links in the browser" sends them to the browser instead, naming the browser so neither
Estuary nor WhatsApp catches them.

### WhatsApp Status and Channels

Both are **off until turned on** (Settings › WhatsApp;
the app hands them to the core before it starts, `set_whatsapp_updates`). Off, status updates
that arrive are dropped and nothing about channels is fetched; channels already kept stay out of
the chat list. They live in the **Chats tab**, not a tab of their own. Only what whatsapp-rust
offers is used (no hand-built requests): `client.status()` and `client.newsletter()`.

- **Status** (`crates/whatsapp/src/status.rs`, tables `statuses` and `status_views`): updates
  come like messages in `status@broadcast` and are kept 24 hours. A strip of circles tops the
  chat list (the user's own first with a +, then unseen ones ringed); the viewer goes through
  them (tap or ←/→, hold or Space to pause), marks them seen (WhatsApp's receipt goes only with
  read receipts on, which the library leaves to us), and answers them (a reply in the author's
  chat quoting the update, as WhatsApp does) or reacts. The user's own show who saw them (and
  their reactions) and can be deleted for everyone they went to. Posting (text on a colour with a
  font, or a photo or video with a caption) goes to whoever the phone's status privacy names:
  "My contacts" (the contacts the phone synced), "…except", or "Only share with"; close friends
  and custom lists, or a setting the phone hasn't synced yet, can't be posted to from here.
  Updates from before Estuary was linked aren't shown (history sync carries them; whatsapp-rust
  doesn't read them).
- **Channels** (`crates/whatsapp/src/channels.rs`, tables `channels` and `channel_posts`,
  `chats.is_channel`): followed channels are chats of their own kind (`ChatSummary::is_channel`,
  the Channels filter), read-only (a bar with Mute instead of the composer). Their newest posts
  are fetched when followed or opened, older ones as the chat scrolls back; reactions and poll
  votes go by a post's server id, and WhatsApp's counts (not who) show on posts, kept live while
  the channel is open (its live updates, renewed as they run out). View counts come with fetched
  posts only. Seeing posts isn't reported (no receipt for it in whatsapp-rust); channel posts
  don't notify. Following is by link only: whatsapp-rust can't search WhatsApp's channel
  directory. Channel info shows the description, followers, link, Mute and Unfollow.

### Storage and secrets

- All core data lives in the app's `noBackupFilesDir`: end-to-end encryption state must never be
  restored onto another device from a backup. Backups are off altogether (`allowBackup="false"`,
  and the extraction rules exclude everything): drafts and settings stay on the device too.
- **Backup file** (`backup/Backup.kt`, Settings › Backup; also offered on the first screen): the
  user's own way to move to a new phone. The core copies its data consistently while running
  (`snapshot_data`: SQLite's `VACUUM INTO` per database, logs left out); that copy, the store key
  (unwrapped from the Keystore, which never leaves the phone), the shared preferences (not Google's
  or push registrations) and the app's files go into a zip, sealed in 64 KiB AES-256-GCM chunks
  (STREAM: each nonce holds the chunk's number and whether it's the last) under a key PBKDF2-SHA256
  (600,000 rounds) makes of the user's passphrase. A restore is unpacked beside the current data,
  then put in place at the next start, before anything opens it, and the store key is wrapped
  with the new phone's Keystore. The format is shared (`shared/src/commonMain/…/backup/
  BackupFile.kt`), so a backup moves between Android and the desktop both ways: the desktop
  (`desktop/…/DesktopBackup.kt`) seals the store key again with DPAPI or the keyring, keeps its
  settings as properties files under Android's store names (`app_prefs`, `appearance`, …), and
  turns an Android backup's SharedPreferences into them; Android takes a desktop backup's data and
  accounts but not its settings (yet). The passcode and the tray hint stay with their computer.
- **Maps on the desktop** (`desktop/…/DesktopMapViews.kt`): MapLibre Compose with OpenFreeMap's
  tiles, like Android's MapLibre. Its map draws with Vulkan into the window's GPU surface, so it's
  used only when Skia draws the window with Direct3D (Windows) or OpenGL (Linux); in a window drawn
  in software (virtual machines, old drivers) maps are plain (coordinates, the place opens on
  OpenStreetMap's site). Previews are pictures from its snapshotter, kept in the cache. The viewer's
  card, markers and buttons are shared with Android (`shared/…/timeline/MapParts.kt`); the picker
  starts on the world map (there's no location on the desktop) and sends the place under its pin.
  Since 0.8.1 it's MapLibre Compose 0.22, built for Compose 1.13: 0.20's snapshotter called a
  Compose 1.12 internal (`SkiaGraphicsContext`'s constructor) that 1.13 changed, so every preview
  failed with `NoSuchMethodError` and fell back to the plain card. Its runtime carries every
  graphics API for the platform (Vulkan by default on Windows and Linux) and the window host is
  `ProvideDesktopMapPresentationHost(rememberDesktopAwtMapPresentationHost(window))`. An opt-in
  test draws one preview the app's way (`ESTUARY_MAP_CHECK=1 ./gradlew :desktop:test --tests
  '*MapSnapshotCheck*'`; network and GPU needed), and fails on a blank picture.
- **Videos on the desktop** (`desktop/…/DesktopMediaViews.kt`): ComposeMediaPlayer, one player
  per video on screen. Its Windows player (0.11.4) frees its native instance in `dispose()`
  without taking the `mediaOperationMutex` its `openUri` holds around Media Foundation's open, so
  a video leaving the screen just after it began opening crashed the whole app (an access
  violation in NativeVideoPlayer.dll, seen twice on 2026-12-21; upstream PR #256, never merged:
  the library now lives in Nucleus). Estuary releases players off the UI thread holding that
  mutex (read by reflection; the desktop build isn't obfuscated), so a release waits for an open
  in progress or cancels one that hasn't started; one that doesn't finish in 5 s is left
  unreleased rather than crash. A video in a message opens only after 300 ms on screen, so
  scrolling past opens nothing.
- **The desktop's app lock and chat lock** (`shared/…/privacy/PasscodeLock.kt`): there's no system
  prompt the app can use on every desktop (Windows Hello is WinRT-only, Linux has none), so both
  use a passcode of Estuary's own, kept only as a salted PBKDF2-SHA256 hash (600,000 rounds); wrong
  tries make the next wait (5 s doubling to 5 min). It guards the screens; the data is the store
  key's job. The lock comes back after the window was hidden in the tray or minimised for longer
  than "Lock after"; the tray menu also locks it.
- **When a window of the desktop app fails** while drawing or resizing (`WindowErrors.kt`), Compose
  shows a box ("Unknown error" when the exception has no message) and closes the window. Instead
  the main window opens anew, and the failure is noted in `core/logs/window-errors.log`: the
  exceptions' classes and stack, never their messages. Failing again within 10 s shows the box.
- `no_backup/core/logs/core.log` (rotated at 2 MB) keeps warnings and the core's own info lines,
  never message content, keys or tokens, for looking into problems after the fact.
- Database schemas start fresh at 0.1; from there, migrations are append-only (0.1.1 adds the
  WhatsApp `phonebook` and `deliveries` tables and `messages.forwarded`). Fixes to data written by an older version run once, at startup,
  marked done in the store's `meta` table.
- Names and numbers from the phone's contacts (only with the contacts permission) are stored in
  each WhatsApp account's `messages.db` and never leave the device; turning the setting off
  deletes them.
- Kotlin generates a random 256-bit master key once and stores it wrapped by a non-exportable
  Android Keystore key (`core/StorePassphrase.kt`). The core derives separate keys from it with
  HKDF-SHA256:
  - matrix-sdk's SQLite stores (state, crypto, event cache) are encrypted with one;
  - the saved session (access/refresh tokens) is sealed with XChaCha20-Poly1305 using another,
    because matrix-sdk keeps custom store values unencrypted.
- If the Keystore key is lost, the stores can't be opened; the core discards them and the user
  signs in again.
- **WhatsApp's stores are not encrypted by the app**, only by Android's file-based encryption and
  the app sandbox: whatsapp-rust's session store (`whatsapp.db`, Signal keys) has no encryption
  option without SQLCipher, and our message store (`messages.db`) follows suit. This matches
  WhatsApp itself, whose on-device databases (`msgstore.db`, `axolotl.db`) are plain SQLite in its
  private storage; only its backups are encrypted.
- **Searchable text is stored unencrypted** by design, so it can be searched: the inbox index
  (`inbox.db`: chat names and latest messages), WhatsApp's `messages.db` and each Matrix account's
  `search.db` (message text). Like the WhatsApp stores they rely on Android's file-based encryption
  and the app sandbox, and live in `noBackupFilesDir`. matrix-sdk's own stores (keys, state, event
  cache) stay encrypted.

### TLS

matrix-sdk 0.21 uses rustls (aws-lc-rs) only. Certificates are checked against Android's own trust
store through `rustls-platform-verifier`, which calls into the JVM:

- `NativePlatform.initialize(context)` (Kotlin) → `platform.rs` (Rust, via JNI) runs once before the
  core is created.
- Its Kotlin half is a copy of the library's own (`bindings/src/androidMain/kotlin/org/rustls/platformverifier/`,
  MIT OR Apache-2.0) with one change: revocation is checked only against an OCSP response the server
  staples, never over the network. Upstream lets Android fetch OCSP and else the CA's whole CRL;
  Let's Encrypt certificates have had no OCSP address since 2025, so every Matrix connection to such
  a server parsed a CRL of a few hundred thousand entries in the Java heap (about 150 MB), and a few
  at once ran the app out of memory. Chrome and Android's own HTTPS stack don't check revocation
  online either. The copy must come from the `rustls-platform-verifier-android` version in
  `rust/Cargo.lock` (`rustlsPlatformVerifier` in `gradle/libs.versions.toml`); the build fails with a
  clear message if they differ.

### Matrix sign-in

- **Discovery:** the server name or URL is resolved via `.well-known`; native sliding sync and the
  available sign-in methods (password, OAuth) are detected.
- **OAuth (Matrix Authentication Service):** Estuary registers dynamically and opens the server's
  sign-in page in a Custom Tab. The browser redirects to `surf.devs.estuary:/oauth/callback`,
  which `MainActivity` (`singleTask`) hands to the waiting login flow. The client identity is in
  `core/OAuthClient.kt`: `client_uri` `https://estuary.devs.surf` (since 0.5.0), with the privacy
  policy and logo on the same host, as MAS requires; MAS also requires the redirect scheme to be
  the reverse-DNS of `client_uri`'s host. The redirect URI is given per sign-in
  (`MatrixLogin.start_oauth(redirect_uri)`, from `Platform.prepareSignInReturn`): the desktop opens
  the page in the default browser and listens once on a free loopback port
  (`http://127.0.0.1:<port>/oauth/callback`, RFC 8252 §7.3), then shows "you can close this tab".
  The client is registered with the loopback URI without its port, and the sign-in names the port:
  Tuwunel's built-in OAuth server refuses a registered port, and it and MAS take any port at
  sign-in (`shared/src/jvmMain/…/LoopbackSignIn.kt`;
  packaging must keep the `jdk.httpserver` module).
- **QR code** (`networks/matrix/qr_login.rs`, MSC4108 and MSC4388 codes, matrix-sdk feature
  `unstable-msc4388`): another signed-in session (Element X: Link new device) shows a QR code,
  Estuary scans it (raw bytes from ZXing's byte segments), shows the two-digit check code to type
  there, and the other session approves the sign-in and hands over the account's keys, so this
  device starts out verified. The code names the homeserver; it must offer OAuth with the device
  authorization grant (checked after scanning, with a clear message if not).
- **Sessions** are saved (encrypted) after sign-in and every token refresh, restored at startup
  without network access, and deleted on sign-out or when the server revokes them.

### Matrix sending

- **Encrypted rooms get ready while the user types.** Before an encrypted send, matrix-sdk syncs
  the room's members, queries device lists it doesn't know or that changed, claims one-time keys
  and makes Olm sessions, and shares the room key with every device. In a big room (a 1,000-member
  group) that is most of a send's time whenever it has work: after the room key rotates (every
  100 messages or a week by default, and when someone leaves) or devices change. So the timeline
  does it in the background when the composer reports typing (`MatrixTimeline::prepare_encryption`
  from `set_typing(true)`, `rust/crates/matrix/src/timeline.rs`): one run at a time, at most every
  30 s per room, whether or not the user sends typing notices (nothing goes to the room), and the
  send finds it done (matrix-sdk dedupes a send against a sharing in progress). It logs the time
  only when it took over a second.
- **Patched library:** matrix-sdk keeps that step private (`preshare_room_key`, with an upstream
  TODO to expose it for this), so it comes from our fork,
  [estuary-chat/matrix-rust-sdk](https://github.com/estuary-chat/matrix-rust-sdk), branch
  `estuary-0.21`: upstream's matrix-sdk-0.21.0 release commit (4ce4c51) plus one commit of ours
  (031b674; first 18f9f99 on `estuary-0.20`) adding `Room::prepare_encryption`, which runs what a
  send runs first. Not sent upstream; 0.21 still keeps that step private.
  `rust/Cargo.toml`'s `[patch.crates-io]` points every matrix-sdk crate at that commit. Once a
  release exposes an equivalent, drop the fork.

### WhatsApp

- **Linking:** whatsapp-rust connects as a linked device ("Chrome (Android)" in the phone's list).
  The default is a pairing code: the user types their number, Estuary shows an 8-character code,
  and they enter it in WhatsApp (it also shows a notification). A QR code is offered for linking
  from a second device.
- **Messages are ours to keep.** whatsapp-rust stores only session and crypto state, so chats,
  messages and names live in `messages.db`. Messages are unique by chat, sender and id. Media
  messages keep the encoded message (media key, direct path, hashes) for downloading later;
  WhatsApp's download URLs expire, these don't.
- **One person, one chat.** WhatsApp addresses people by phone number (`@s.whatsapp.net`) or by
  LID (`@lid`). Every form we see maps to one stable identity id (the phone number when known), and
  identities found to be the same person are merged. A link that would make two people one (two
  LIDs under one id, or two ids that each have a number) is left out (`would_join_two_people`):
  0.8.0 paired a group call's creator with the number of whoever rang, and so merged people. On
  start, 0.8.1 splits people merged that way again by whatsapp-rust's LID↔number map
  (`split_merged_people`; a form it can't place stays with the id) and syncs the address book
  again, as the merge kept only one person's name.
- **Names:** a person shows under the name in the phone's contacts (with the contacts permission,
  Settings › Names from phone contacts; `phonebook` table, re-read when contacts change), else the
  name in the WhatsApp address book (app state sync), else the name they chose (push name), else
  their number. History sync's names for a person only fill gaps: its `displayName` is often a
  partly hidden number and is ignored then. Lookups accept any form of a person (phone number,
  LID or identity id). 0.1 stored that `displayName` as the address-book name, so on its first
  connect 0.1.1 forgets number-only names once and downloads the address book again
  (`names_repaired`).
- **History sync** after linking arrives in chunks over minutes. It is imported on its own task
  (decoded on the blocking pool, one transaction per chunk), so live messages never wait, and the
  chat list is rebuilt once per burst of writes.
- **Undecryptable messages** are stored as "Waiting for this message" and replaced when WhatsApp's
  retry delivers them.
- **Unlinking:** if the phone removes the device (or WhatsApp logs it out), the session's keys are
  deleted, nothing is retried, and the account shows as unlinked with a Relink action; its chats are
  kept. Relinking a different number starts with an empty store.
- **Presence:** Estuary sets itself unavailable after connecting, so running in the background
  neither shows the user online nor silences notifications on the phone.
- **Post-quantum (0.8.1):** one-to-one sessions use PQXDH (ML-KEM, through libcrux) when
  WhatsApp's server says to (`ClientOptions.pq_signal_policy = FollowServer`); whatsapp-rust notes
  it isn't verified against WhatsApp's apps yet. Group messages (sender keys) aren't post-quantum,
  and 0.9's post-quantum Noise handshake isn't used by its connection code, so the connection to
  WhatsApp isn't either.
- **Patched library:** whatsapp-rust comes from our fork,
  [estuary-chat/whatsapp-rust](https://github.com/estuary-chat/whatsapp-rust). Since 0.8.1, branch
  `estuary-0.9`: the v0.9.0 tag plus one fix of ours, not sent upstream by choice (7b23022:
  answers a poll's creator added to their own poll were dropped, because the add-answer's
  key was read as ours; first 0432a35 on `estuary-0.8`). Every upstream fix `estuary-0.8` carried
  is in 0.9.0. Until 0.8.0 it was branch `estuary-0.8`:
  the v0.8.0 tag plus upstream fixes that aren't released yet, cherry-picked (`git cherry-pick -x`).
  The workspace's `rust/Cargo.toml` has a `[patch.crates-io]` that points every crate of that repository at one commit
  of it and lists the fixes. The first: since WhatsApp's server change of 2026-12-07, 0.8.0's
  lookup of a group member it hadn't seen before is refused ("400 bad-request"), which failed the
  whole group send (upstream #2233, fixed by #2234: WhatsApp Web's identity request, and a member
  the server still refuses is left out instead of failing the send). The next two (#2239, #2251,
  for 0.5.0): that fix looked members up one request each (eight at a time) and never remembered
  the ones refused, so every message to a big group repeated those lookups, and the refused
  members' phones asked for retries that slowed the next send again. Now their phone stays on the
  send list with a pre-key fetch (as WhatsApp Web does), so they get the message the first time
  (upstream #2248 measured 6–45 s sends drop to under 2 s). Four more for group calls in 0.5.0
  (#2220, #2221, #2222, #2229: relay tokens in group updates, starting video in a group call,
  rekey receipts). To add a fix: cherry-pick it onto
  `estuary-0.9`, push, and move the `rev`s. Once a release has the fixes, drop the section.
- **TLS:** WhatsApp's WebSocket uses rustls with the compiled-in Mozilla roots (webpki-roots); its
  HTTP (version check, media) goes through reqwest with the Android trust store, like Matrix.
  Both rustls crypto backends are linked, so the core installs aws-lc-rs as the process default.

### API conventions

Keep new APIs consistent with these.

- **One object, one runtime.** Kotlin creates a single `EstuaryCore`. All async work runs on the
  one Tokio runtime in `rust/crates/base/src/runtime.rs`; exported `async fn`s wrap their body in `runtime::run(...)`,
  so cancelling the Kotlin coroutine aborts the Rust task. (UniFFI's `async_runtime = "tokio"` is
  deliberately not used: it would run futures on a second, private runtime.)
- **Networks behind traits.** `networks::Network` (chat list and spaces streams, message search,
  open timeline, start chat, invites) and `NetworkTimeline` (subscribe, paginate, send, mark read).
  The API layer routes by network and only ever exposes the unified types from `api/types.rs`
  (in estuary-base, so the network crates can build them).
- **Streams are push-based.** Kotlin passes a listener (a `#[uniffi::export(foreign)]` trait) and
  gets back a `TaskHandle`. `core/CoreFlows.kt` wraps that pair in a `callbackFlow`. Inbox pages
  arrive as snapshots of the requested window; timelines as diffs (`TimelineDiff`) applied in
  Kotlin.
- **Data, not text.** State changes, media kinds etc. cross the FFI as enums; Kotlin turns them
  into localised strings.
- **Errors** are variants of `CoreError` (thiserror) carrying context strings. Kotlin sees a sealed
  `CoreException`; `userMessage()` gives a presentable string.
- **Bounded resources.** The runtime is capped at 4 worker threads; the UI gets the inbox in
  pages; SQLite page caches are 2 MB. Android 17 enforces per-app memory limits.
- **Logs.** No message content, keys or tokens are logged. whatsapp-rust logs through `log`
  (bridged into tracing) and stays at WARN: its debug output contains phone numbers and names.

## Working on the Rust core

```sh
cargo test --workspace                           # unit tests on the host (all crates)
cargo clippy --workspace --all-targets -- -D warnings
cargo fmt --all
adb logcat -s estuary-core                       # the core's logs on a device
```

## Open-source licences

The app lists every library it is built from, with its licence text (Settings › About Estuary ›
Open-source licences). The list is generated by `tools/gen_licenses.py` from `cargo metadata` (the
core's crates, and on the desktop the widgets' web view helper's too; each crate's own licence
files, or the standard text of the licence it names) plus the Android libraries; run it again
when dependencies change. All Rust dependencies are under permissive licences (MIT, Apache-2.0,
BSD, ISC, Zlib, Unicode) or MPL-2.0 (uniffi, eyeball, imbl, readlock, symphonia; option-ext
through wry), which only asks for the notice and, for changed files, their source. The Android libraries are
Apache-2.0, BSD-3-Clause (WebRTC, protobuf), MIT (semver4j, JWTDecode) or public domain (JAIN-SIP),
each listed with its own text. No AGPL code: Element Call isn't used (see [Calls](#calls)).

## Pinned dependencies

Rust (exact versions in `rust/Cargo.toml`; supporting crates are pinned to the versions matrix-sdk
already resolves, so nothing is compiled twice):

| Crate | Version | License |
|---|---|---|
| matrix-sdk, matrix-sdk-ui, matrix-sdk-base (identity states) | 0.21.0 (our fork's `estuary-0.21` branch, see `rust/Cargo.toml`) | Apache-2.0 |
| whatsapp-rust, whatsapp-rust-sqlite-storage (+ wacore, waproto, tokio transport) | 0.9.0 (our fork's `estuary-0.9` branch, see `rust/Cargo.toml`) | MIT |
| libcrux-ml-kem (+ libcrux-intrinsics, -platform, -secrets, -sha3, -traits; WhatsApp's post-quantum sessions, transitive) | 0.0.12 | Apache-2.0 |
| sha1_smol (transitive, whatsapp-rust 0.9) | 1.0.1 | BSD-3-Clause |
| diesel, diesel_migrations (via the WhatsApp store) | 2.4.0 | MIT OR Apache-2.0 |
| buffa (WhatsApp protobuf runtime, transitive) | 0.9.2 | Apache-2.0 |
| ring (WhatsApp WebSocket TLS, transitive) | 0.17.14 | Apache-2.0 AND ISC |
| webpki-roots (transitive) | 1.0.12 | CDLA-Permissive-2.0 |
| rusqlite | 0.43.0 | MIT |
| reqwest / rustls | 0.13.5 / 0.23.49 | MIT OR Apache-2.0 / Apache-2.0 OR ISC OR MIT |
| chrono / qrcode / getrandom | 0.4.46 / 0.15.0 / 0.4.4 | MIT OR Apache-2.0 |
| unicode-normalization (name search without accents) | 0.1.26 | (MIT OR Apache-2.0) AND Unicode-3.0 |
| pulldown-cmark (matrix-sdk `markdown` feature: sending Markdown) | 0.13.4 | MIT |
| mime (upload types; matrix-sdk's version) | 0.3.18 | MIT OR Apache-2.0 |
| uniffi | 0.33.0 | MPL-2.0 |
| urlencoding (matrix-sdk `experimental-widgets`, transitive) | 2.1.3 | MIT |
| wry (desktop web view for widgets; WebView2 via webview2-com, WKWebView via objc2, WebKitGTK via webkit2gtk/gtk 0.19) | 0.58.2 | Apache-2.0 OR MIT |
| tokio | 1.55.0 | MIT |
| rustls-platform-verifier (+ `-android` 0.2.0) | 0.7.1 | MIT OR Apache-2.0 |
| jni | 0.22.5 | MIT OR Apache-2.0 |
| chacha20poly1305 / hkdf / sha2 / zeroize | 0.11.0 / 0.13.0 / 0.11.3 / 1.9.2 | MIT OR Apache-2.0 |
| serde / serde_json / futures-util / async-trait / thiserror | 1.0.230 / 1.0.157 / 0.3.34 / 0.1.92 / 2.0.21 | MIT OR Apache-2.0 |
| tracing / tracing-subscriber / paranoid-android | 0.1.45 / 0.3.24 / 0.2.2 | MIT |
| cargo-ndk (tool) | 4.1.2 | Apache-2.0 OR MIT |

whatsapp-rust is used with `default-features = false`: its default `simd` feature needs nightly
Rust, and its bundled SQLite would be a second copy next to matrix-sdk's (Cargo allows one). With
the feature off, its store shares matrix-sdk's SQLite through diesel 2.4. rusqlite stays at the
version matrix-sdk-sqlite uses for the same reason.

Android (exact versions in `gradle/libs.versions.toml`):

| Library | Version | License |
|---|---|---|
| JNA (AAR) | 5.19.1 | Apache-2.0 / LGPL-2.1 (used under Apache-2.0) |
| org.rustls:rustls-platform-verifier | 0.2.0 | MIT OR Apache-2.0 |
| Navigation 3 | 1.2.2 | Apache-2.0 |
| Material 3 adaptive (navigation3) | 1.3.0 | Apache-2.0 |
| AndroidX Lifecycle (incl. process, viewmodel-navigation3) | 2.11.1 | Apache-2.0 |
| AndroidX Browser (Custom Tabs) | 1.10.0 | Apache-2.0 |
| AndroidX Biometric (app lock) | 1.4.0 | Apache-2.0 |
| AndroidX Fragment (BiometricPrompt needs a FragmentActivity) | 1.9.2 | Apache-2.0 |
| AndroidX WebKit (widgets' web view: WebViewAssetLoader, web message listener) | 1.18.0 | Apache-2.0 |
| Compose BOM (Compose 1.13.1) | 2026.12.00 | Apache-2.0 |
| Material 3 (the BOM's) | 1.5.0 | Apache-2.0 |
| compose-rich-editor (rich-text composer; addresses aren't made links as they're typed, which 1.3 does by default) | 1.3.0 | Apache-2.0 |
| └ ksoup-html 0.6.0, JetBrains markdown 0.7.9, Compose Material (M2) 1.12 | | Apache-2.0 |
| kotlinx-coroutines | 1.11.0 | Apache-2.0 |
| kotlinx-datetime (calendar arithmetic in shared code; the version Compose Multiplatform's material3 already brings) | 0.7.1 | Apache-2.0 |
| kotlinx-serialization-json (tree API only, no plugin: drafts, poll drafts and scheduled messages in the JSON the app always wrote) | 1.13.0 | Apache-2.0 |
| symphonia (audio containers and codecs for the desktop, see [Audio in the core](#audio-in-the-core-desktop-voice-notes); 13 crates) | 0.6.1 | MPL-2.0 |
| ogg (voice notes' Ogg pages) | 0.9.2 | BSD-3-Clause |
| cpal (desktop WhatsApp calls: microphone and speakers; WASAPI, ALSA) | 0.18.2 | Apache-2.0 |
| nokhwa (desktop video calls: the camera; raw frames, no MJPEG decoding), with nokhwa-core, its bindings and image 0.25 | 0.10.11 | Apache-2.0 (image: MIT OR Apache-2.0) |
| livekit (Rust SDK, desktop calls; with libwebrtc and webrtc-sys, and LiveKit's prebuilt WebRTC `webrtc-a6e4448`, which bundles FFmpeg under LGPL-2.1-or-later; FlexFEC off, see `desktop-calls/src/matrix.rs`) | 0.15.0 | Apache-2.0 (WebRTC BSD-3-Clause) |
| opus / opusic-sys (libopus, now used directly too) | 0.4.0 / 0.7.9 | MIT OR Apache-2.0 / BSD-3-Clause |
| material-color-utilities (MaterialKolor port, themes from a seed color) | 6.1.0 | MIT (upstream Apache-2.0) |
| CameraX (camera2, lifecycle, view), for the QR scanner | 1.7.0 | Apache-2.0 |
| ZXing core (QR decoding) | 3.6.0 | Apache-2.0 |
| emoji lists of AndroidX emoji2-emojipicker 1.7.0 (bundled as data in `shared/…/composeResources/files/emoji`, the library itself not used) | 1.7.0 | Apache-2.0 |
| Coil (images; 3.7.x is built on Skiko 0.156, as Compose Multiplatform 1.13) | 3.7.0 | Apache-2.0 |
| media3 (exoplayer, ui, session, transformer, effect) | 1.11.2 | Apache-2.0 |
| firebase-messaging (Matrix push) | 26.0.3 | Apache-2.0 |
| └ Google Play services client libraries | | Android SDK License |
| MapLibre Android (maps; tiles and styles from OpenFreeMap, no key, no telemetry) | 13.8.1 | BSD-2-Clause |
| └ MapLibre Java (GeoJSON, Turf) / gestures / Timber | 6.0.1 / 0.0.4 / 5.0.1 | Apache-2.0 / BSD-2-Clause / Apache-2.0 |
| UnifiedPush connector (Matrix push) | 3.3.6 | Apache-2.0 |
| └ Tink for Android (replaces the connector's JVM Tink) | 1.24.0 | Apache-2.0 |
| LiveKit Android SDK (calls), with livekit-ffi-android 0.13.2 | 2.32.0 | Apache-2.0 |
| └ WebRTC, webrtc-sdk android-prefixed | 150.7871.10 | BSD-3-Clause |
| └ audioswitch (davidliu, from JitPack, restricted to that group) | `039a35a` | Apache-2.0 |
| └ OkHttp 4.12.0, Dagger 2.46, kotlinx-serialization-json 1.5.0 | | Apache-2.0 |
| └ protobuf-javalite 3.25.9 | | BSD-3-Clause |
| └ semver4j 3.1.0, JWTDecode.Android 2.0.2 | | MIT |
| └ android-jain-sip-ri 1.3.0-91 | | Public domain (NIST) |

Desktop only (`desktop/`, also in `gradle/libs.versions.toml`):

| Library | Version | License |
|---|---|---|
| Compose Multiplatform (desktop window, Skiko 0.156) and its Material 3 | 1.13.0 / 1.13.0 | Apache-2.0 |
| Nucleus tray and notifications (nucleus.tray, nucleus.notification-common and its Windows, Linux and macOS backends; core-runtime, darkmode-detector, freedesktop-icons; JNI libraries for each OS and CPU; 3.0.x needs Compose 1.13) | 3.0.9 | MIT |
| └ stb_image, stb_image_resize2 (in the Linux tray library) | | MIT |
| JNA (jna, jna-platform: the core, DPAPI, libsecret, DWM) | 5.19.1 | Apache-2.0 / LGPL-2.1 (used under Apache-2.0) |
| ComposeMediaPlayer (video through the system's Media Foundation or GStreamer; the last release for plain Compose windows; its kotlinx-coroutines-test excluded) | 0.11.4 | MIT |
| └ FileKit (filekit-core) 0.14.2, kotlinx-io 0.9.0; lifts kotlinx-datetime to 0.8.0 and kotlinx-serialization to 1.11.0 on the desktop | | MIT / Apache-2.0 |
| Compottie lite (Lottie stickers; 2.4.x is the line for Compose 1.13) | 2.4.0 | MIT |
| └ Keight (keight-core) 0.0.07, Okio 3.16.4 | | MIT / Apache-2.0 |
| MapLibre Compose (maps; built for Compose 1.13 and Kotlin 2.5.0, whose stdlib comes along; 0.20's previews failed on Compose 1.13, 0.21's Windows ARM64 runtime carried an x64 C runtime) | 0.22.0 | BSD-3-Clause |
| └ MapLibre Native FFI 0.202612.5 (the runtime for this OS and CPU, with Microsoft's DirectX Shader Compiler on Windows, redistributable; its bundled notices are copied into the licence list), LWJGL 3.4.2, spatial-k 0.8.0, dbus-java 5.2.2 (Linux), htmlconverter 1.1.1 | | BSD-2-Clause and others (DXC: Microsoft's terms, MIT, LLVM) / BSD-3-Clause / MIT / MIT / Apache-2.0 |
| Java runtime in the installers (jlink, from the JDK that builds them) | 25 | GPL-2.0 with the Classpath Exception |

Assets:

| Asset | Source | License |
|---|---|---|
| Quicksand variable font (`assets/fonts`) | google/fonts @ `e3b5462` | SIL OFL 1.1 (`assets/licenses/Quicksand-OFL.txt`) |
| WhatsApp and Matrix logo glyphs (network badges) | Simple Icons 16.38.1 | CC0-1.0 data; the logos are trademarks of their owners, used to identify the network |
| Emoji :shortcodes: (`shared/…/composeResources/files/emoji/shortcodes.tsv`, `tools/gen_shortcodes.py`) | github/gemoji v4.1.0 | MIT |

The font lives in `assets/` rather than `res/font/`: Compose only applies a variable font's weight
reliably to asset fonts on recent Android versions.

material-color-utilities 6.x makes colours to Google's 2025 spec (SPEC_2025, its default) where
Google's library has 2025 rules: the desktop's accent themes (tonal spot) look a little different
than with 5.x. Themes from a chosen colour (fidelity) keep the 2021 rules under any spec, so they
don't change. SPEC_2026 would change nothing here: the library uses it only for its new two-colour
scheme (`SchemeCmf`) and falls back to 2025 or 2021 for every other one.
Coil follows Compose Multiplatform's Skiko
(3.7.x and Skiko 0.156 for Compose 1.13); an older Coil makes its compatibility check warn.

Compose 1.13 (BOM 2026.12.00, Compose Multiplatform 1.13.0) needs compileSdk 37.1 (all three
Android modules): AGP downloads SDK Platform 37.1 when it's missing, and the CI image installs it
(ci/Dockerfile). The rich-text editor and ComposeMediaPlayer are built for Compose 1.12 and run
on 1.13 unchanged. MapLibre Compose 0.20 didn't (its snapshotter used a 1.12 internal), so it's
0.22, built for 1.13.

## Known limitations

- **WhatsApp is an unofficial client.** WhatsApp may restrict accounts that use one; the link
  screen says so.
- **Matrix encrypted history** shows "Waiting for this message" until the device is verified
  (Settings › Verification).
- **WhatsApp history** starts with what the phone sends at linking; scrolling past it asks the
  phone for older messages (50 at a time), which needs the phone online.
- **Media:** WhatsApp files expire on WhatsApp's servers after a while; old ones are then asked
  of the phone again, which needs it online (and still having the file). Matrix galleries
  (MSC4274) aren't used: several pictures go as separate messages.
- **WhatsApp announcement answers:** a notification or search result for one opens the group, not
  its thread, and reading them sends no read receipts.
- **WhatsApp privacy:** "My contacts except…" can't be offered: whatsapp-rust 0.9 can send the
  excluded list but not read it (or its hash) back, so Estuary couldn't show or keep the list.
  Chat themes show as a line only (see "Chats, groups and more"). Scheduling on WhatsApp is text
  only and not for replies (Estuary's own scheduling does the rest).
- **Notifications** need the service: if Android stops it (battery optimisation on, or a
  "force stop"), nothing arrives until the app is opened again.
- **App lock:** on Android 12 the last screen can still show in recent apps (hiding it there needs
  Android 13, or "Block screenshots").
- **Matrix notification defaults** are "all messages" or "mentions and keywords": push rules have
  no "off" per kind of chat (mention and keyword rules apply everywhere). Muting a chat, or turning
  the whole account's notifications off, covers that.
- **After 0.1.1:** Preferences for every option, app lock, screenshot blocking, and WhatsApp
  disappearing timers for one-to-one chats — in the chat's info — and the default timer for new
  chats, under Privacy.
- **Skipped for weight or by the libraries:** WhatsApp favourite stickers (whatsapp-rust drops
  them), animated GIF/WebP on Matrix (first frame only), browsing WhatsApp's sticker store (packs
  open by link), sharing your own WhatsApp live location (phone only).
- **Advanced Chat Privacy** (WhatsApp): not honoured yet. Chats where someone turned it on can
  still be exported and their media still downloads automatically.
- **Calls:** Matrix calls need the homeserver to name a LiveKit server and
  the room to let you "Start or join calls"; keys aren't rotated when someone leaves; a call that
  rings keeps ringing until its time is up when answered on another of your devices. Legacy
  one-to-one Matrix calls (`m.call.*`) aren't supported (Element X doesn't take them either).
  WhatsApp calls in Estuary cover voice and video, with one person or a group (a shared screen
  shows as video); otherwise they happen in WhatsApp or the phone app.
- **Search:** Matrix messages are searchable once they reached the device (see [Message search](#message-search)). Languages
  written without spaces (Chinese, Japanese, Thai) only match at the start of a run of text.

## Roadmap

Not built yet, roughly in the planned order:

1. **WhatsApp without the always-on service:** Matrix uses push since 0.6.0, but WhatsApp doesn't
   push to linked devices, so WhatsApp accounts still keep a connection open.
2. **WhatsApp Status and Channels, the rest:** both are in since 0.7.0, off by default (see
   "WhatsApp Status and Channels" above); browsing WhatsApp's channel directory waits for
   whatsapp-rust to offer it.
3. **Calls, the rest:** Matrix calls and WhatsApp voice, video and group calls are in; what's
   missing is under Known limitations.
4. **Android's own backup and device-to-device transfer** (the encrypted backup file, chat export
   and storage management are done).
5. **The desktop app (in progress):** done so far: Windows and Linux installers, the store key
   (DPAPI, the Secret Service), video and animated stickers, backup and the app lock, chats in
   windows of their own, starting with the computer, maps and "where you are" (Windows), calls
   (Matrix and WhatsApp, voice, video, screen sharing), selectable text, keyboard shortcuts,
   `:shortcode:` emoji, and a desktop layout: a navigation rail (New, Chats, Spaces, Search,
   Settings) instead of the floating tab bar, every other screen opening beside the list, pop-ups
   as centred dialogs instead of sheets, right-click doing what a long press does (a message's
   actions, a chat's options, a tab's account filter), a bar of quick reactions, reply and more
   over the message the mouse is on, and ↑/↓ and Enter through the composer's suggestions.
   Since 0.8.0: keyboard-first use (choosing a message from the composer with ↑, message and chat
   commands, F6 between regions, menus and pop-ups by keyboard), Windows' own file dialogs, and
   an MCP server for AI apps (off by default; see "MCP server (desktop)").
   macOS: a DMG for Apple silicon, signed with Estuary's own certificate.
   Still to do: Linux location (GeoClue); the AppImage and the MSIX are built but not yet
   tried on a clean machine.

Later:

- **WhatsApp:** sharing live location and following its updates, reacting with stickers (still a
  WhatsApp beta), browsing WhatsApp's sticker store, avatar stickers and a sticker editor, creating
  events (dated invitations) in groups, broadcast lists, your own QR code, linked-devices list,
  business tools (quick replies, labels, catalogs), Advanced Chat Privacy, Scam Alert-style
  banners for unknown senders, guest call links, proxy.
- **Matrix:** account management (password, email and phone, deactivate), animated GIF/WebP,
  widgets, "exclude insecure devices", dehydrated devices, following threads (threads 2.0), the
  trust and safety features of Matrix 1.18 (blocking invites, policy servers).
- **App-wide:** app translations, per-chat notification sounds and vibration, home-screen
  widgets, Android Auto, Wear OS, accessibility and tablet passes.
- **Desktop:** calls carrying on without a microphone or speakers (now a WhatsApp call ends at
  once when either won't open, as in WSL, where ALSA has no device); smoother WhatsApp video
  sending (it stutters); videos and GIFs on Linux need GStreamer's codecs
  (`gstreamer1.0-libav`, `gstreamer1.0-plugins-good`), which the packages don't ask for yet
  (Compose's DSL can't declare package dependencies), so say so in the app or the docs;
  location on Linux (GeoClue); Intel Macs.

## Troubleshooting

- **"doesn't support native sliding sync"** at sign-in: the homeserver lacks MSC4186; use a newer
  server.
- **`cargo not found at …` / `program not found`**: install rustup, or set `estuary.cargo` in
  `~/.gradle/gradle.properties`.
- **`Could not find an NDK`**: install NDK 27.3.13750724 with the SDK Manager, or change `ndk` in
  `gradle/libs.versions.toml` to a version you have installed.
- **`failed to run custom build command for aws-lc-sys`** (or other random build-script failures):
  usually two builds ran at once (e.g. Android Studio and `./gradlew`). Let one finish, then rebuild.
- **The C libraries recompile on every build**: you are mixing `cargo ndk` run by hand from Git
  Bash with Gradle builds; build through Gradle only. (Gradle's Rust builds use their own
  `rust/target/android` directory, so `cargo check` / `clippy` / `test` by hand don't wait for them.)
- **Rust checks are slow, with little CPU in use**: stable Rust type-checks each crate on one
  thread. The core is split so that estuary-matrix and estuary-whatsapp are checked in parallel
  and an edit in one recompiles only it and estuary-core (see [Rust crates](#rust-crates)). A full
  check takes about 2 minutes, nearly all of it estuary-matrix; estuary-whatsapp takes about
  20 s, estuary-core and estuary-base a few seconds. Edits
  to estuary-base's types recheck everything. Run `cargo clippy` (it checks too) instead of check
  and clippy both, as they keep separate caches. On Windows, exclude `rust/target/`, `~/.cargo` and
  `~/.rustup` from Defender's real-time scanning (admin PowerShell: `Add-MpPreference
  -ExclusionPath …`), or use a Dev Drive. Host builds link with the toolchain's `rust-lld`
  (`rust/.cargo/config.toml`).
- **`UniFFI API checksum mismatch` or `UnsatisfiedLinkError` at runtime**: the bindings and the
  `.so` came from different builds. Run `./gradlew clean` and rebuild.
- **TLS errors / `rustls-platform-verifier` version mismatch**: set `rustlsPlatformVerifier` in
  `gradle/libs.versions.toml` to the version the build error names.
- **Release build fails with "lock file needs to be updated"**: you changed `rust/Cargo.toml`. Run
  `cargo update -w` in `rust/` (or any `cargo build`) and commit the new `rust/Cargo.lock`.
