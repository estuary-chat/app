import chat.estuary.build.AppImageTask
import chat.estuary.build.LinuxMenuTask
import chat.estuary.build.MsixTask
import chat.estuary.build.WindowsPe
import chat.estuary.build.DebPackage
import chat.estuary.build.RpmPackage
import chat.estuary.build.WindowsSigning
import chat.estuary.build.hostLibraryFileName
import javax.inject.Inject
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask

// The desktop app (Windows, Linux, macOS): Compose for Desktop on the JVM, sharing shared/ with
// the Android app. `./gradlew :desktop:run` starts it with the Rust core built for this computer.
//
// Installers for this computer's system: `./gradlew :desktop:packageMsi` / `packageExe` (Windows),
// `packageDeb` / `packageRpm` / `packageAppImageFile` (Linux);
// `createDistributable` makes the app's folder alone. They bundle the dev-profile core unless `-Pestuary.desktopCore=release` (slow:
// fat LTO; what releases use). Output: desktop/build/compose/binaries/main/.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose)
}

val hostOs = System.getProperty("os.name").orEmpty().let {
    when {
        it.startsWith("Windows") -> "windows"
        it.startsWith("Mac") -> "macos"
        else -> "linux"
    }
}

// The build machine's CPU, for the per-CPU native parts (installers are made on the system they're for).
val hostArch = when (System.getProperty("os.arch").orEmpty().lowercase()) {
    "amd64", "x86_64" -> "x64"
    "aarch64", "arm64" -> "arm64"
    else -> error("unsupported CPU: ${System.getProperty("os.arch")}")
}

// Build-time tools (the icon renderer), kept out of the app.
val tools: SourceSet = sourceSets.create("tools")

dependencies {
    implementation(project(":shared"))
    // Compose for Desktop, with Skia for this computer's OS and CPU.
    implementation(compose.desktop.currentOs)
    implementation(libs.cmp.material3)
    implementation(libs.kotlinx.coroutines.swing)
    // The MCP bridge (`--mcp`) reads its messages; already in the app through :shared.
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.jna.platform)
    // Video: a test library leaks into its runtime dependencies.
    implementation(libs.composemediaplayer) {
        exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-test")
        exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-test-jvm")
    }
    implementation(libs.compottie.lite)
    // The tray's menu and the system's notifications (Nucleus; see the version catalog).
    implementation(libs.nucleus.tray)
    implementation(libs.nucleus.notification)
    // Maps: the library, and MapLibre Native for this computer (every graphics API it has; Vulkan
    // by default on Windows and Linux, Metal on macOS).
    implementation(libs.maplibre.compose)
    runtimeOnly("org.maplibre.compose:maplibre-compose-runtime-$hostOs-$hostArch:${libs.versions.maplibreCompose.get()}")
    testImplementation(libs.junit)
    "toolsImplementation"(compose.desktop.currentOs)
}


// One version for both apps: the Android app's versionName (which a release tag must match).
val appVersion: String = providers.fileContents(rootProject.layout.projectDirectory.file("android/build.gradle.kts"))
    .asText
    .map { checkNotNull(Regex("""versionName = "([^"]+)"""").find(it)) { "no versionName in android/build.gradle.kts" }.groupValues[1] }
    .get()

// macOS refuses an app version whose first number is 0 (jpackage, for the bundle's version), so
// until 1.0 the Mac app carries 1.0.<versionCode> (going up with every release); the app itself
// still shows appVersion.
val macPackageVersion: String = if (!appVersion.startsWith("0.")) appVersion else "1.0." +
    providers.fileContents(rootProject.layout.projectDirectory.file("android/build.gradle.kts"))
        .asText
        .map { checkNotNull(Regex("""versionCode = (\d+)""").find(it)) { "no versionCode in android/build.gradle.kts" }.groupValues[1] }
        .get()


// How Linux docks know the app's windows: AWT names them after the main class (see Main.kt).
val desktopMainClass = "chat.estuary.desktop.MainKt"
val linuxWindowClass: String = LinuxMenuTask.windowClass(desktopMainClass)

// The app icon (src/main/resources/estuary.svg, also the window's and the tray's) for the installers.
val desktopIcons = tasks.register<JavaExec>("desktopIcons") {
    group = "build"
    description = "Renders the app icon for the installers (.ico, .icns, .png)."
    val svg = layout.projectDirectory.file("src/main/resources/estuary.svg")
    val out = layout.buildDirectory.dir("icons")
    inputs.file(svg)
    outputs.dir(out)
    classpath = tools.runtimeClasspath
    mainClass.set("chat.estuary.desktop.tools.IconsKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    argumentProviders.add(CommandLineArgumentProvider { listOf(svg.asFile.path, out.get().asFile.path) })
}

// The Rust core among the app's resources (resources/<os>/), where Main.kt points JNA.
val releaseCore = providers.gradleProperty("estuary.desktopCore").map { it == "release" }.getOrElse(false)
val bundleCore = tasks.register<Sync>("bundleCore") {
    description = "Puts the Rust core for this computer among the desktop app's resources."
    dependsOn(if (releaseCore) ":bindings:cargoHostReleaseBuild" else ":bindings:cargoHostBuild")
    dependsOn(if (releaseCore) ":bindings:cargoWebViewReleaseBuild" else ":bindings:cargoWebViewBuild")
    from(rootDir.resolve(if (releaseCore) "bindings/build/rust/host-release" else "bindings/build/rust/host")) {
        include("*.dll", "*.so", "*.dylib")
    }
    // The web view for room widgets, used only when one opens (EmbeddedWidgetPage.kt): the helper
    // program (Windows, Linux) or the library (macOS).
    from(rootDir.resolve(if (releaseCore) "bindings/build/rust/webview-release" else "bindings/build/rust/webview")) {
        include("*.dylib", "estuary-webview-host", "estuary-webview-host.exe")
    }
    into(layout.buildDirectory.dir("app-resources/$hostOs"))
}

compose.desktop {
    application {
        mainClass = desktopMainClass
        // JNA loads the Rust core with System.load, which Java 24+ calls a restricted method.
        jvmArgs += "--enable-native-access=ALL-UNNAMED"
        jvmArgs += "-Destuary.appVersion=$appVersion"
        // Memory, for an app that stays in the tray all day (the bundled runtime is JDK 25):
        // object headers of 8 bytes instead of 12 or 16 (a tenth or more of the heap); while idle
        // the collector runs every minute, giving back memory it no longer needs, and keeps less
        // spare; repeated strings (names, ids) are stored once; no performance-counter file.
        // DontCompileHugeMethods off: otherwise Java only ever interprets functions over 8,000 bytes
        // of bytecode, such as the chat screen's biggest composables.
        jvmArgs += listOf(
            "-XX:+UseCompactObjectHeaders",
            "-XX:G1PeriodicGCInterval=60000",
            "-XX:MinHeapFreeRatio=10",
            "-XX:MaxHeapFreeRatio=30",
            "-XX:+UseStringDeduplication",
            "-XX:-UsePerfData",
            "-XX:-DontCompileHugeMethods",
        )

        nativeDistributions {
            // No DMG here: CI (release.yml, macos.yml) signs the app from createDistributable ad hoc
            // and packs it with hdiutil (packageDmg would leave it unsigned, which Apple silicon
            // refuses to run).
            // No AppImage either: packageAppImageFile packs createDistributable's folder (below).
            targetFormats(TargetFormat.Msi, TargetFormat.Exe, TargetFormat.Deb, TargetFormat.Rpm)
            packageName = "Estuary"
            packageVersion = appVersion
            description = "Matrix and WhatsApp chats in one inbox"
            vendor = "Estuary"
            copyright = "Public domain (The Unlicense)"
            licenseFile.set(rootProject.file("license"))
            appResourcesRootDir.set(layout.buildDirectory.dir("app-resources"))
            // The Java modules beyond Compose's own: what `suggestRuntimeModules` finds (jdk.httpserver:
            // the sign-in's loopback redirect), plus every locale's date and number formats and
            // the bridge to screen readers.
            modules("java.instrument", "jdk.httpserver", "jdk.unsupported", "jdk.localedata", "jdk.accessibility")

            windows {
                iconFile.set(layout.buildDirectory.file("icons/estuary.ico"))
                // In the user's own folders: no administrator needed to install or update.
                perUserInstall = true
                // The program in %LOCALAPPDATA%\Estuary App, apart from the app's data in
                // %LOCALAPPDATA%\Estuary (DesktopPaths; the MSIX's too). jpackage's uninstall deletes
                // the install folder with everything in it, and an update uninstalls the old version
                // first: until 0.7.2, when both were one folder, every update and uninstall deleted
                // the data. Not %LOCALAPPDATA%\Programs\Estuary: WiX refuses a per-user install
                // folder deeper than one level (ICE64), and jpackage lets nothing waive that.
                installationPath = "Estuary App"
                // No folder to choose, for the same reason: uninstalling would delete whatever
                // folder was chosen, and all else in it.
                dirChooser = false
                // In the Start menu, Estuary › Estuary: also where Windows looks for the app's
                // identity for its notifications (SystemNotifications.kt).
                menu = true
                menuGroup = "Estuary"
                shortcut = true
                // Never change: Windows matches updates to the installed app by it.
                upgradeUuid = "aae76b85-4653-4b74-aac5-970c0b4ee176"
            }
            linux {
                iconFile.set(layout.buildDirectory.file("icons/estuary.png"))
                packageName = "estuary"
                appCategory = "Network"
                menuGroup = "Network;InstantMessaging"
                shortcut = true
            }
            macOS {
                iconFile.set(layout.buildDirectory.file("icons/estuary.icns"))
                bundleID = "chat.estuary.desktop"
                packageVersion = macPackageVersion
                dmgPackageVersion = macPackageVersion
                appCategory = "public.app-category.social-networking"
                // What macOS shows when Estuary first asks for the microphone or camera; without
                // them macOS ends the app as soon as it opens either. Screen sharing needs no key
                // (macOS asks for Screen Recording itself).
                infoPlist {
                    extraKeysRawXml = """
                        <key>NSMicrophoneUsageDescription</key>
                        <string>Estuary uses the microphone for calls and voice messages.</string>
                        <key>NSCameraUsageDescription</key>
                        <string>Estuary uses the camera for video calls.</string>
                        <key>NSCameraUseContinuityCameraDeviceType</key>
                        <true/>
                    """.trimIndent()
                }
            }
        }
    }
}

// Since Compose 1.13 every installer is made from createDistributable's folder (binaries/main/app),
// the app with its resources (the core). Compose's own AppImage target (packageAppImage) is left
// out: it rewrites that same folder without the app's resources, and 0.7.1's DEB, RPM and AppImage
// went out without the core ("Estuary could not start").
//
// One-file AppImage from that folder (Linux): see AppImageTask (it packs a copy).
tasks.register<AppImageTask>("packageAppImageFile") {
    group = "compose desktop"
    description = "Packs the app's folder into one .AppImage file (Linux)."
    dependsOn("createDistributable", desktopIcons)
    val arch = if (hostArch == "arm64") "aarch64" else "x86_64"
    appImageDir.set(layout.buildDirectory.dir("compose/binaries/main/app/Estuary"))
    icon.set(layout.buildDirectory.file("icons/estuary.png"))
    windowClass.set(linuxWindowClass)
    runtimeLicense.set(layout.projectDirectory.file("linux/appimage-runtime-license.txt"))
    appName.set("Estuary")
    id.set("estuary")
    comment.set("Matrix and WhatsApp chats in one inbox")
    categories.set("Network;InstantMessaging;")
    version.set(appVersion)
    this.arch.set(arch)
    toolsDir.set(rootProject.layout.projectDirectory.dir(".gradle/appimage-tools"))
    workDir.set(layout.buildDirectory.dir("appimage"))
    outputFile.set(layout.buildDirectory.file("compose/binaries/main/appimage/Estuary-$appVersion-$arch.AppImage"))
}

// Release settings: environment variables (the release environment's variables in CI), else the same
// names in a .env file at the repository root (git-ignored). None is a secret.
// - ESTUARY_MSIX_NAME, ESTUARY_MSIX_PUBLISHER, ESTUARY_MSIX_PUBLISHER_NAME: the MSIX's identity
//   from Partner Center (the app › Product identity), for the Microsoft Store.
// - ESTUARY_SIGN_CERT: the thumbprint of the code-signing certificate in Cert:\CurrentUser\My
//   that signs the Windows launcher, MSI and EXE; ESTUARY_SIGN_TIMESTAMP_URL: a timestamp server.
// - ESTUARY_WINDOWS_SDK_BIN: the Windows SDK's bin/<version>/<cpu>, if not the newest installed.
val dotEnv: Map<String, String> = providers.fileContents(rootProject.layout.projectDirectory.file(".env")).asText.orNull
    ?.lineSequence()
    ?.map { it.trim() }
    ?.filter { it.isNotEmpty() && !it.startsWith("#") && '=' in it }
    ?.associate { it.substringBefore('=').trim() to it.substringAfter('=').trim().removeSurrounding("\"") }
    .orEmpty()

fun setting(name: String): String? =
    providers.environmentVariable(name).orNull?.trim()?.takeIf { it.isNotEmpty() } ?: dotEnv[name]?.takeIf { it.isNotEmpty() }

// MSIX (Windows) from the app folder: see MsixTask. Unsigned: with Partner Center's identity for
// the Microsoft Store (which signs it), else the "unsigned" one Add-AppxPackage -AllowUnsigned takes.
tasks.register<MsixTask>("packageMsix") {
    group = "compose desktop"
    description = "Packs the app folder into an MSIX package (Windows)."
    dependsOn("createDistributable", desktopIcons)
    appDir.set(layout.buildDirectory.dir("compose/binaries/main/app/Estuary"))
    logos.set(layout.buildDirectory.dir("icons/msix"))
    appName.set("Estuary")
    appDescription.set("Matrix and WhatsApp chats in one inbox")
    identityName.set(setting("ESTUARY_MSIX_NAME") ?: "chat.estuary.desktop")
    publisher.set(setting("ESTUARY_MSIX_PUBLISHER") ?: MsixTask.UNSIGNED_PUBLISHER)
    publisherDisplayName.set(setting("ESTUARY_MSIX_PUBLISHER_NAME") ?: "Estuary")
    version.set(appVersion)
    arch.set(hostArch)
    setting("ESTUARY_WINDOWS_SDK_BIN")?.let { sdkBinDir.set(it) }
    workDir.set(layout.buildDirectory.dir("msix"))
    outputFile.set(layout.buildDirectory.file("compose/binaries/main/msix/Estuary-$appVersion-$hostArch.msix"))
}

// Windows code signing when ESTUARY_SIGN_CERT names a certificate (WindowsSigning, buildSrc): the
// launcher, the core and the web view's helper in the app folder (which the MSIX is made from; the Store signs the MSIX
// itself), and the MSI and EXE files. Compose's MSI and EXE tasks run jpackage on their own copy of
// the app, with no step between, so the launcher inside those stays unsigned (and, from a JDK whose
// jpackage templates are signed, with the stale certificate table WindowsPe describes; Windows
// doesn't read it to run the file).
interface SigningServices {
    @get:Inject
    val exec: ExecOperations
}
val signing = objects.newInstance<SigningServices>()
val signCert = setting("ESTUARY_SIGN_CERT")
val signTimestamp = setting("ESTUARY_SIGN_TIMESTAMP_URL")
val windowsSdkBin = setting("ESTUARY_WINDOWS_SDK_BIN")
// (The actions use local copies: the configuration cache can't keep the script's own values.)
tasks.matching { it.name == "createDistributable" || it.name == "createReleaseDistributable" }.configureEach {
    val app = layout.buildDirectory.dir("compose/binaries/${if (name.contains("Release")) "main-release" else "main"}/app/Estuary").get().asFile
    val services = signing
    val cert = signCert
    val timestamp = signTimestamp
    val sdkBin = windowsSdkBin
    inputs.property("signingCertificate", signCert.orEmpty())
    doLast {
        val launcher = File(app, "Estuary.exe")
        // Signed or not: the Store signs the MSIX's launcher, and refuses one with a stale table too.
        WindowsPe.dropStaleCertificateTable(launcher, logger)
        // The core and the web view's helper program.
        val core = File(app, "app/resources").listFiles { file -> file.extension == "dll" || file.extension == "exe" }.orEmpty().toList()
        WindowsSigning.sign(services.exec, logger, cert, timestamp, sdkBin, listOf(launcher) + core)
    }
}
tasks.matching { it.name in setOf("packageMsi", "packageExe", "packageReleaseMsi", "packageReleaseExe") }.configureEach {
    val kind = if (name.endsWith("Msi")) "msi" else "exe"
    val out = layout.buildDirectory.dir("compose/binaries/${if (name.contains("Release")) "main-release" else "main"}/$kind").get().asFile
    val services = signing
    val cert = signCert
    val timestamp = signTimestamp
    val sdkBin = windowsSdkBin
    inputs.property("signingCertificate", signCert.orEmpty())
    doLast {
        val installers = out.listFiles { file -> file.extension == kind }.orEmpty().toList()
        // The EXE is jpackage's own wrapper around the MSI, made from a template like the launcher.
        installers.forEach { WindowsPe.dropStaleCertificateTable(it, logger) }
        WindowsSigning.sign(services.exec, logger, cert, timestamp, sdkBin, installers)
    }
}

// The DEB installs, updates and uninstalls on systems without the desktop's menu folders (WSL,
// minimal installs): jpackage's scripts would stop there (DebPackage, buildSrc, says why).
tasks.matching { it.name == "packageDeb" || it.name == "packageReleaseDeb" }.configureEach {
    val out = layout.buildDirectory.dir("compose/binaries/${if (name.contains("Release")) "main-release" else "main"}/deb").get().asFile
    val services = signing
    doLast {
        out.listFiles { file -> file.extension == "deb" }.orEmpty().forEach { DebPackage.allowMenuFailures(services.exec, logger, it) }
    }
}

// Both show Estuary's icon in the app menu and the dock, not Java's (LinuxMenuTask, buildSrc, says
// why that takes a jpackage of our own in front).
val linuxMenu = tasks.register<LinuxMenuTask>("linuxMenu") {
    description = "Writes the icon and the app-menu entry of the DEB and the RPM."
    dependsOn(desktopIcons)
    javaHome.set(compose.desktop.application.javaHome)
    launcher.set("Estuary")
    windowClass.set(linuxWindowClass)
    icon.set(layout.buildDirectory.file("icons/estuary.png"))
    outputDir.set(layout.buildDirectory.dir("linux-menu"))
}
val linuxPackages = setOf("packageDeb", "packageReleaseDeb", "packageRpm", "packageReleaseRpm")
tasks.withType<AbstractJPackageTask>()
    .matching { it.name in linuxPackages }
    .configureEach {
        dependsOn(linuxMenu)
        val menu = layout.buildDirectory.dir("linux-menu")
        inputs.dir(menu.map { it.dir("resources") }).withPropertyName("linuxMenu").withPathSensitivity(PathSensitivity.RELATIVE)
    }
// The Java home whose jpackage they run: ours, set once Compose has set its own (it registers these
// tasks after this script, and what it sets while making them replaces anything set above).
afterEvaluate {
    tasks.withType<AbstractJPackageTask>().matching { it.name in linuxPackages }.configureEach {
        javaHome.set(layout.buildDirectory.dir("linux-menu").map { it.asFile.path })
    }
}

// The RPM requires the system libraries the app links against (RpmPackage, buildSrc, says why
// jpackage leaves them out when it builds on Ubuntu), read from the app's folder once
// createDistributable has made it.
tasks.withType<AbstractJPackageTask>().matching { it.name == "packageRpm" || it.name == "packageReleaseRpm" }.configureEach {
    val requires = providers.of(RpmPackage.Requires::class) { parameters.appDir.set(appImage) }
    freeArgs.addAll(requires.map { listOf("--linux-package-deps", it) })
}

// Packaging reads the icons and the core; the Compose plugin registers its tasks late. Its
// packaging tasks don't count the app's resources as an input (appResourcesDir is @Internal in
// Compose 1.12), so without the core named here a rebuilt core alone left the old one packaged.
tasks.matching { it.name == "prepareAppResources" }.configureEach { dependsOn(bundleCore) }
tasks.matching { it.name.startsWith("package") || it.name.startsWith("createDistributable") || it.name.startsWith("createReleaseDistributable") }
    .configureEach {
        dependsOn(desktopIcons)
        inputs.files(bundleCore).withPropertyName("bundledCore").withPathSensitivity(PathSensitivity.RELATIVE)
    }

// The app's folder must carry the core (in its resources/): without it the app opens only to say
// "Estuary could not start", which a launch test doesn't notice. Every installer is made from this
// folder, so the build stops here instead.
val coreLibraryName = hostLibraryFileName("estuary_core")
val appFolder = layout.buildDirectory.dir("compose/binaries/main/app")
tasks.matching { it.name == "createDistributable" }.configureEach {
    val folder = appFolder
    val library = coreLibraryName
    doLast {
        val root = folder.get().asFile
        if (root.walk().none { it.isFile && it.name == library && it.parentFile.name == "resources" }) {
            throw GradleException("The app's folder ($root) lacks the Rust core, $library, in its resources")
        }
    }
}

// Runs from Gradle load the core that :bindings builds for this computer (for its tests too).
tasks.withType<JavaExec>().matching { it.name == "run" }.configureEach {
    // (The icon: Compose shows it in the Dock on a Mac, instead of Java's.)
    dependsOn(desktopIcons, ":bindings:cargoHostBuild", ":bindings:cargoWebViewBuild")
    systemProperty(
        "jna.library.path",
        listOf("bindings/build/rust/host", "bindings/build/rust/webview")
            .joinToString(File.pathSeparator) { rootDir.resolve(it).absolutePath },
    )
}
