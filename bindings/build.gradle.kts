import chat.estuary.build.CargoHostBuildTask
import chat.estuary.build.UniffiBindgenTask
import chat.estuary.build.cargoExecutable
import chat.estuary.build.cargoLockedVersion
import chat.estuary.build.hostLibraryFileName
import chat.estuary.build.rustWorkspaceDir
import chat.estuary.build.rustWorkspaceSources

// The Rust core's Kotlin API, for the apps (Android now, desktop next) and their shared code:
// - the Kotlin bindings (package chat.estuary.core), generated with UniFFI from a build of the core
//   for this computer. The core's API is the same on every platform, and UniFFI checks at load
//   time that the library matches;
// - on Android: the core's Android glue, NativePlatform (its one plain-JNI entry point) and
//   rustls-platform-verifier's Kotlin half, with their R8 rules (consumer-rules.pro).
// The native library itself comes with each app: the Android app builds libestuary_core.so for
// its debug or release build (android/build.gradle.kts).
// Task classes live in buildSrc/; see decisions.md for the knobs.
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
}

val rustCargo = cargoExecutable()
val rustWorkspace = rustWorkspaceDir()
val rustSources = rustWorkspaceSources()
val hostLibrary = hostLibraryFileName("estuary_core")

// The core for this computer, in the dev profile: what the bindings are read from locally, and what
// the desktop tests load. Its own target directory, so it runs alongside the Android build.
val cargoHostBuild = tasks.register<CargoHostBuildTask>("cargoHostBuild") {
    group = "rust"
    description = "Builds the Rust core for this computer."
    workspaceDir.set(rustWorkspace)
    sources.from(rustSources)
    cargoExecutable.set(rustCargo)
    cargoPackage.set("estuary-core")
    cargoProfile.set("dev")
    locked.set(true)
    libraryFileName.set(hostLibrary)
    outputDir.set(layout.buildDirectory.dir("rust/host"))
}

// The same in the release profile, for the packaged desktop app (:desktop's package tasks with
// -Pestuary.desktopCore=release; slow: fat LTO). Its own output directory: a running app built
// from here keeps the dev one locked on Windows.
val cargoHostReleaseBuild = tasks.register<CargoHostBuildTask>("cargoHostReleaseBuild") {
    group = "rust"
    description = "Builds the Rust core for this computer, optimised (release profile)."
    workspaceDir.set(rustWorkspace)
    sources.from(rustSources)
    cargoExecutable.set(rustCargo)
    cargoPackage.set("estuary-core")
    // The release build without debug info (rust/Cargo.toml › profile.desktop-release).
    cargoProfile.set("desktop-release")
    locked.set(true)
    libraryFileName.set(hostLibrary)
    outputDir.set(layout.buildDirectory.dir("rust/host-release"))
}

// The desktop's web view for room widgets (rust/crates/webview), next to the core and used only
// when a widget opens (on Linux it needs WebKitGTK; without it the app still starts and opens
// widgets in the browser): on Windows and Linux a helper program the app runs
// (estuary-webview-host), on macOS a library it loads. Dev and release profiles, as the core.
val webViewMac = System.getProperty("os.name").orEmpty().startsWith("Mac")
fun CargoHostBuildTask.webView(profile: String, dir: String) {
    group = "rust"
    workspaceDir.set(rustWorkspace)
    sources.from(rustSources)
    cargoExecutable.set(rustCargo)
    cargoPackage.set("estuary-webview")
    cargoProfile.set(profile)
    locked.set(true)
    if (webViewMac) libraryFileName.set(hostLibraryFileName("estuary_webview")) else binaryName.set("estuary-webview-host")
    outputDir.set(layout.buildDirectory.dir(dir))
}
val cargoWebViewBuild = tasks.register<CargoHostBuildTask>("cargoWebViewBuild") {
    description = "Builds the desktop's web view for this computer."
    webView("dev", "rust/webview")
}
val cargoWebViewReleaseBuild = tasks.register<CargoHostBuildTask>("cargoWebViewReleaseBuild") {
    description = "Builds the desktop's web view for this computer, optimised."
    webView("desktop-release", "rust/webview-release")
}

// Which build of the core the bindings are read from. Every build exports the same API (dev or
// release, any platform), so they're the same bindings (checked byte for byte):
// - by default the dev-profile core above (local builds and the desktop tests);
// - with -Pestuary.desktopCore=release, the release core the desktop installers carry, so a
//   release builds the core once (release.yml's desktop builds);
// - with -Pestuary.bindingsLibrary=<file> (from the repository's root, or absolute), a core built
//   already, e.g. the Android app's release libestuary_core.so (ci/release-build.sh), so no core
//   is built for this computer at all. Copy it out of the build first: a task reading another's
//   output in the same build would need to depend on it;
// - with -Pestuary.bindingsFrom=android, the Android app's debug core, for working on that app
//   alone: a Rust change then builds the core once, not for this computer too.
val desktopReleaseCore = providers.gradleProperty("estuary.desktopCore").map { it == "release" }.getOrElse(false)
val bindingsLibrary = providers.gradleProperty("estuary.bindingsLibrary").orNull?.let { rootDir.resolve(it) }
val androidDebugCore = providers.gradleProperty("estuary.bindingsFrom").map { it == "android" }.getOrElse(false)
val uniffiBindgen = tasks.register<UniffiBindgenTask>("uniffiBindgen") {
    group = "rust"
    description = "Generates the Kotlin bindings for the Rust core."
    workspaceDir.set(rustWorkspace)
    sources.from(rustSources)
    cargoExecutable.set(rustCargo)
    locked.set(true)
    when {
        bindingsLibrary != null -> {
            libraryDir.set(bindingsLibrary.parentFile)
            libraryFileName.set(bindingsLibrary.name)
        }
        desktopReleaseCore -> {
            libraryDir.set(cargoHostReleaseBuild.flatMap { it.outputDir })
            libraryFileName.set(hostLibrary)
        }
        androidDebugCore -> {
            // Named by path: :android registers its tasks for each variant, late. The folder is
            // where the Android plugin puts that task's libraries.
            dependsOn(":android:cargoNdkBuildDebug")
            libraryDir.set(rootDir.resolve("android/build/generated/jniLibs/cargoNdkBuildDebug"))
            libraryFileName.set("libestuary_core.so")
        }
        else -> {
            libraryDir.set(cargoHostBuild.flatMap { it.outputDir })
            libraryFileName.set(hostLibrary)
        }
    }
    outputDir.set(layout.buildDirectory.dir("generated/uniffi"))
}

kotlin {
    android {
        namespace = "chat.estuary.core"
        // 37.1, like the app's (Jetpack Compose 1.13 needs it).
        compileSdk {
            version = release(37) { minorApiLevel = 1 }
        }
        minSdk = 31
        // Bytecode for Java 11, like the app's: its code inlines this module's inline functions.
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
        }
        optimization {
            // Keep rules for the code here, applied when an app using this library is minified.
            consumerKeepRules.publish = true
            consumerKeepRules.file("consumer-rules.pro")
        }
    }
    jvm()

    sourceSets {
        commonMain {
            // Shared by Android and the desktop JVM only, so plain JVM code (JNA) is fine here.
            kotlin.srcDir(uniffiBindgen.flatMap { it.outputDir })
            dependencies {
                // The generated bindings run the core's async calls on coroutines.
                implementation(libs.kotlinx.coroutines.core)
            }
        }
        jvmTest.dependencies {
            implementation(libs.junit)
        }
    }
}

dependencies {
    // JNA, which the generated bindings call the core through. On Android the AAR, which bundles
    // libjnidispatch.so for each ABI; on the desktop the jar, which bundles it for each OS.
    // `api`: the bindings' public classes are built on JNA's types.
    "androidMainApi"(libs.jna) { artifact { type = "aar" } }
    "jvmMainApi"(libs.jna)
}

// The desktop tests load the core built above.
tasks.named<Test>("jvmTest") {
    val hostLibraryDir = cargoHostBuild.flatMap { it.outputDir }
    inputs.dir(hostLibraryDir)
    systemProperty("jna.library.path", hostLibraryDir.get().asFile.absolutePath)
}

// rustls-platform-verifier's Kotlin half is our own copy (src/androidMain/kotlin/org/rustls/
// platformverifier/), which must match the Rust crate exactly or TLS fails at runtime.
run {
    val inCargoLock = cargoLockedVersion("rustls-platform-verifier-android").get()
    val copied = libs.versions.rustlsPlatformVerifier.get()
    check(inCargoLock == copied) {
        "rust/Cargo.lock has rustls-platform-verifier-android $inCargoLock, but the Kotlin copy in " +
            "bindings/src/androidMain/kotlin/org/rustls/platformverifier/ is from $copied. Update the " +
            "copy from that release (keeping Estuary's changes), then rustlsPlatformVerifier in " +
            "gradle/libs.versions.toml."
    }
}
