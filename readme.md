# Estuary

Estuary is a messaging app for Android, Windows, Linux and macOS that shows Matrix and WhatsApp
chats in one inbox. Matrix connects to any homeserver you choose; WhatsApp connects directly from
your device as a linked device. There are no bridges and no hosted service. The UI is Kotlin and
Compose Multiplatform, shared by the Android and desktop apps, over a Rust core that does the
networking and storage.

> This readme covers only the basics. Everything else (the architecture, how each part works and
> the decisions behind it, pinned dependencies, known limitations, the roadmap and
> troubleshooting) is in [decisions.md](decisions.md). If you want to work on the code, start
> there.

## Status

Version 0.8.1 (version code 19), package `chat.estuary`. It runs on:

- arm64 phones and tablets with Android 12 or later;
- Windows 10 and 11, x64 and ARM64;
- Linux, x64 and ARM64: a DEB for Ubuntu 24.04, Debian 13 and newer, an RPM, and an AppImage;
- macOS on Apple silicon. It's signed but not notarised, so macOS asks you to allow it once
  (System Settings › Privacy & Security › Open Anyway).

The release notes of each version since 0.3.0 are in [changelog/](changelog/).

- Matrix accounts need a homeserver with native sliding sync (MSC4186), which current Synapse and
  matrix.org have. Sign-in rejects servers that don't.
- WhatsApp support is an unofficial client, and WhatsApp may restrict accounts that use one.

The rest is under [Known limitations](decisions.md#known-limitations).

## Features

- **Accounts:** several Matrix and WhatsApp accounts side by side. Matrix signs in with OAuth, a
  password or a QR code from another session; WhatsApp links as a device with a pairing code or
  a QR code.
- **One inbox** for all of them, with filters, your own chat lists (WhatsApp's lists, and private
  spaces on Matrix), Matrix spaces and WhatsApp communities, and search across chats and messages.
- **Messaging:** formatting as you type, photos, videos, files, voice messages (also as text,
  transcribed on the phone, at 1×, 1.5× or 2×), polls, reactions, replies, threads, mentions,
  edits, pins, stickers and WhatsApp sticker packs, custom emoji, locations with maps, contacts,
  scheduled messages (on WhatsApp chats also kept and sent by WhatsApp), and translating messages
  with what the phone has.
- **Chats and groups:** chat info, members and roles, invite links, Matrix room permissions and
  WhatsApp group settings, admin tools (deleting others' messages, reports to admins), and clearing
  or deleting WhatsApp chats along with the phone.
- **WhatsApp Status and Channels** (off until you turn them on in Settings › WhatsApp): watch, react to
  and post status updates; follow channels by link, and read, react and vote in them.
- **Calls:** Matrix calls that work with Element X and Element Call, and WhatsApp voice, video and
  group calls in Estuary (on the computer too, with screen sharing), joined by call link too, or
  handed to WhatsApp or the phone app.
- **Notifications** with direct reply and bubbles. Matrix can use push (Firebase or UnifiedPush);
  WhatsApp keeps a connection open in the background.
- **Privacy:** app lock, locked chats and screenshot blocking. Estuary sends nothing to its
  developers by itself: no analytics, no ads, no tracking.
- **Backup file:** your accounts, chats and settings in one file locked with a passphrase, to move
  to a new device.
- **On the computer:** a layout with a side rail and each screen beside the chat list, chats in
  windows of their own, right-click menus, files dragged in or pasted, the system's notifications,
  a tray icon (with muting for a while), the unread count on the taskbar or Dock, starting with
  the computer, and Windows' own file dialogs.
- **Keyboard and desktop modes:** on the computer, choose messages with ↑ and act on them with
  commands (/react, /edit, /attach…); on Samsung DeX and other Android desktop modes, Estuary
  switches to its computer layout when a mouse is connected.
- **AI assistants (desktop):** an optional MCP server, off by default, so Claude Code, Claude
  Desktop and other MCP apps on the same computer can read your chats and, if you allow it, send
  messages for you (each send waits for your OK unless you turn that off).

## Getting it

- **The website:** <https://estuary.devs.surf>, with the downloads for each system.
- **Google Play:** <https://play.google.com/store/apps/details?id=chat.estuary>
- **GitHub releases:** <https://github.com/estuary-chat/app/releases>, with the signed APK, the
  desktop installers (Windows MSI and EXE; Linux DEB, RPM and AppImage; the macOS DMG) and their
  SHA-256 checksums.

The APK and Google Play's version are signed with the same key, so either can update the other.
Outside the stores nothing updates itself. If you let it, Estuary looks for a newer release once a
day and tells you: install it over the old one, and your data stays.

## Reporting a problem

Settings › About › Report a problem fills in an [issue](https://github.com/estuary-chat/app/issues)
for you to look over and post. Report security problems in private, by email to
<contact@sanyamseac.rf.gd> or on Matrix to `@sanyamseac:matrix.org`; the same page has both.

## Building

### Prerequisites

| Tool | Version | Notes |
|---|---|---|
| Android Studio / Android SDK | SDK Platform 37.1 | `local.properties` → `sdk.dir` (Studio writes it) |
| Android NDK | **27.3.13750724** | SDK Manager → SDK Tools → NDK (Side by side). Set in `gradle/libs.versions.toml` (`ndk`) |
| JDK | 25 | Gradle daemon toolchain (`gradle/gradle-daemon-jvm.properties`) |
| rustup | any recent | <https://rustup.rs>. The toolchain itself is pinned by `rust/rust-toolchain.toml` |
| Rust | **1.100.1** | Installed automatically on first `cargo` run, with the Android targets |
| cargo-ndk | **4.1.2** | `cargo install cargo-ndk --version 4.1.2 --locked` |

Windows builds also need the MSVC C++ build tools, because rustup's Windows toolchain uses them to
link host tools. On Windows on ARM, the NDK's x86-64 clang runs under emulation; that works fine.

### Debug build

From the repository root:

```sh
./gradlew :android:assembleDebug   # debug APK → android/build/outputs/apk/debug/
./gradlew :android:installDebug    # build and install on the connected device
```

In Android Studio, just press **Run**. The Rust core is compiled as part of the normal build.

The first build compiles matrix-sdk, aws-lc (TLS crypto) and SQLite from source: roughly
5–10 minutes per ABI. After that, a Kotlin-only change takes well under a minute, and a change in
the Rust code only recompiles our own crates (see [Rust crates](decisions.md#rust-crates)) and
relinks.

### Desktop build

The desktop app needs the JDK and rustup from the table above, but no Android SDK or NDK. On
Windows it needs the MSVC C++ build tools too; on Linux, a few system packages (ALSA's and GLib's
headers, clang 21 and others: see [Desktop installers](decisions.md#desktop-installers)).

```sh
./gradlew :desktop:run                 # start the app, with the Rust core built for this computer
./gradlew :desktop:packageMsi          # Windows installer (also packageExe, packageMsix)
./gradlew :desktop:packageDeb          # Linux (also packageRpm, packageAppImageFile)
./gradlew :desktop:createDistributable # the app's folder alone (a Mac's .app)
```

Installers are made only for the system they're built on, into
`desktop/build/compose/binaries/main/`. They carry the quicker dev build of the core unless you
add `-Pestuary.desktopCore=release`, which is what releases use.

Release builds, signing, CI (which tries every package before it's published), how the Rust
build is wired into Gradle and the build options are in [decisions.md](decisions.md#building);
build errors are under [Troubleshooting](decisions.md#troubleshooting).

## Licence

Estuary is released into the public domain under The Unlicense: see [license](license).

The libraries it is built from keep their own licences. The app lists every one with its licence
text (Settings › About Estuary › Open-source licences);
[Open-source licences](decisions.md#open-source-licences) explains how that list is made.
