package chat.estuary.build

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler
import java.io.File
import javax.inject.Inject
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Packs Compose's app folder (`createDistributable`, a jpackage app image) into an MSIX, on
 * Windows, with the Windows SDK's makepri and makeappx. Unsigned: the Microsoft Store signs what
 * it's given (with the identity Partner Center assigns: [identityName], [publisher]); for
 * installing it directly, the default publisher carries Windows' "unsigned" OID, which
 * `Add-AppxPackage -AllowUnsigned` takes (Windows 11). See "Desktop installers" in decisions.md.
 *
 * Next to the app's launcher goes [STARTUP_LAUNCHER], the same launcher started with
 * `--background`: the package's startup task (start at login, which the user turns on in
 * Windows' Settings › Apps › Startup; packaged apps can't use the Run key). The app keeps its
 * data where the MSI's does (file-system write virtualization off, the restricted capability
 * `unvirtualizedResources`), so the two never hold half each of one account's data.
 */
@DisableCachingByDefault(because = "Packs one large file from files that are already built")
abstract class MsixTask @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {

    /** Compose's app folder: `<appName>.exe`, `app/`, `runtime/`. */
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val appDir: DirectoryProperty

    /** The logos `desktopIcons` renders for MSIX (`Square44x44Logo.*`, `Square150x150Logo.*`, `StoreLogo.*`). */
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val logos: DirectoryProperty

    @get:Input
    abstract val appName: Property<String>

    @get:Input
    abstract val appDescription: Property<String>

    /** The package's name: Partner Center's for the Store. */
    @get:Input
    abstract val identityName: Property<String>

    /** The package's publisher, a distinguished name: Partner Center's for the Store. */
    @get:Input
    abstract val publisher: Property<String>

    @get:Input
    abstract val publisherDisplayName: Property<String>

    /** The app's version (`0.6.0`), made the four numbers MSIX wants (`0.6.0.0`). */
    @get:Input
    abstract val version: Property<String>

    /** `x64` or `arm64`: this computer's (the app folder is). */
    @get:Input
    abstract val arch: Property<String>

    /** The Windows SDK's `bin/<version>/<cpu>` folder (ESTUARY_WINDOWS_SDK_BIN); else the newest one installed. */
    @get:Input
    @get:Optional
    abstract val sdkBinDir: Property<String>

    @get:Internal
    abstract val workDir: DirectoryProperty

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @TaskAction
    fun pack() {
        if (!System.getProperty("os.name").orEmpty().startsWith("Windows")) {
            throw GradleException("MSIX packages are made on Windows (with the Windows SDK's makeappx).")
        }
        val makeappx = sdkTool("makeappx.exe")
        val makepri = sdkTool("makepri.exe")
        val name = appName.get()

        val work = workDir.get().asFile
        work.deleteRecursively()
        val root = File(work, "package")
        appDir.get().asFile.copyRecursively(root)

        // The tray-only launcher: jpackage's launcher reads app/<its own name>.cfg.
        File(root, "$name.exe").copyTo(File(root, "$STARTUP_LAUNCHER.exe"))
        val config = File(root, "app/$name.cfg").readText()
        File(root, "app/$STARTUP_LAUNCHER.cfg").writeText(config.trimEnd() + "\n\n[ArgOptions]\narguments=--background\n")

        logos.get().asFile.copyRecursively(File(root, "Assets"))
        File(root, "AppxManifest.xml").writeText(manifest())
        checkWellFormed(File(root, "AppxManifest.xml"))

        // The logos' index (resources.pri), from which Windows picks each size. Made from a folder
        // holding Assets/ alone: its names must be the manifest's (Files/Assets/…), and indexing
        // the package itself would take in the app's every file.
        val priRoot = File(work, "pri")
        logos.get().asFile.copyRecursively(File(priRoot, "Assets"))
        val priConfig = File(work, "priconfig.xml").apply { writeText(PRI_CONFIG) }
        run(
            File(work, "makepri.log"),
            makepri.absolutePath, "new", "/pr", priRoot.absolutePath, "/cf", priConfig.absolutePath,
            "/mn", File(root, "AppxManifest.xml").absolutePath, "/of", File(root, "resources.pri").absolutePath, "/o",
        )

        val output = outputFile.get().asFile
        output.parentFile.mkdirs()
        run(File(work, "makeappx.log"), makeappx.absolutePath, "pack", "/d", root.absolutePath, "/p", output.absolutePath, "/o")
    }

    /** Runs a tool that lists every file it handles: into [log], shown only if it fails. */
    private fun run(log: File, vararg command: String) {
        val result = log.outputStream().use { out ->
            execOperations.exec {
                commandLine(*command)
                standardOutput = out
                errorOutput = out
                isIgnoreExitValue = true
            }
        }
        if (result.exitValue != 0) {
            // makepri writes UTF-16.
            val bytes = log.readBytes()
            val text = if (bytes.size > 1 && bytes[1] == 0.toByte()) String(bytes, Charsets.UTF_16LE) else String(bytes)
            throw GradleException("${File(command.first()).name} failed (${result.exitValue}):\n${text.takeLast(4000)}")
        }
    }

    private fun manifest(): String {
        val name = appName.get()
        val numbers = version.get().split('.', '-', '+').mapNotNull { it.toIntOrNull() }.take(4)
        val msixVersion = (numbers + List(4 - numbers.size) { 0 }).joinToString(".")
        return """
            |<?xml version="1.0" encoding="utf-8"?>
            |<Package
            |  xmlns="http://schemas.microsoft.com/appx/manifest/foundation/windows10"
            |  xmlns:uap="http://schemas.microsoft.com/appx/manifest/uap/windows10"
            |  xmlns:uap3="http://schemas.microsoft.com/appx/manifest/uap/windows10/3"
            |  xmlns:desktop="http://schemas.microsoft.com/appx/manifest/desktop/windows10"
            |  xmlns:desktop6="http://schemas.microsoft.com/appx/manifest/desktop/windows10/6"
            |  xmlns:rescap="http://schemas.microsoft.com/appx/manifest/foundation/windows10/restrictedcapabilities"
            |  IgnorableNamespaces="uap uap3 desktop desktop6 rescap">
            |  <Identity Name="${xml(identityName.get())}" Publisher="${xml(publisher.get())}" Version="$msixVersion" ProcessorArchitecture="${arch.get()}" />
            |  <Properties>
            |    <DisplayName>${xml(name)}</DisplayName>
            |    <PublisherDisplayName>${xml(publisherDisplayName.get())}</PublisherDisplayName>
            |    <Logo>Assets\StoreLogo.png</Logo>
            |    <!-- The data in the real %LOCALAPPDATA%\Estuary, as the MSI's: Windows would otherwise
            |         edit files that are there in place but keep new ones in a private copy. -->
            |    <desktop6:FileSystemWriteVirtualization>disabled</desktop6:FileSystemWriteVirtualization>
            |  </Properties>
            |  <Dependencies>
            |    <TargetDeviceFamily Name="Windows.Desktop" MinVersion="10.0.19041.0" MaxVersionTested="10.0.26100.0" />
            |  </Dependencies>
            |  <Resources>
            |    <Resource Language="en-us" />
            |  </Resources>
            |  <Applications>
            |    <Application Id="${xml(name)}" Executable="${xml(name)}.exe" EntryPoint="Windows.FullTrustApplication">
            |      <uap:VisualElements DisplayName="${xml(name)}" Description="${xml(appDescription.get())}" BackgroundColor="transparent"
            |        Square150x150Logo="Assets\Square150x150Logo.png" Square44x44Logo="Assets\Square44x44Logo.png" />
            |      <Extensions>
            |        <desktop:Extension Category="windows.startupTask" Executable="$STARTUP_LAUNCHER.exe" EntryPoint="Windows.FullTrustApplication">
            |          <desktop:StartupTask TaskId="$STARTUP_LAUNCHER" Enabled="false" DisplayName="${xml(name)}" />
            |        </desktop:Extension>
            |        <!-- The `$EXECUTION_ALIAS` command, which MCP clients that start their servers themselves
            |             (Claude Desktop) run with the MCP switch: a packaged app's own path can't be run by
            |             other apps. No double hyphens in XML comments: makepri refuses the manifest. -->
            |        <uap3:Extension Category="windows.appExecutionAlias" Executable="${xml(name)}.exe" EntryPoint="Windows.FullTrustApplication">
            |          <uap3:AppExecutionAlias>
            |            <desktop:ExecutionAlias Alias="$EXECUTION_ALIAS" />
            |          </uap3:AppExecutionAlias>
            |        </uap3:Extension>
            |      </Extensions>
            |    </Application>
            |  </Applications>
            |  <Capabilities>
            |    <rescap:Capability Name="runFullTrust" />
            |    <rescap:Capability Name="unvirtualizedResources" />
            |    <DeviceCapability Name="microphone" />
            |    <DeviceCapability Name="webcam" />
            |    <DeviceCapability Name="location" />
            |  </Capabilities>
            |</Package>
            |
        """.trimMargin()
    }

    /** makepri says only "Appx manifest not found or is invalid": say where and why instead. */
    private fun checkWellFormed(file: File) {
        try {
            DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
                .apply { setErrorHandler(DefaultHandler()) }
                .parse(file)
        } catch (e: SAXParseException) {
            throw GradleException("${file.name} isn't well-formed XML (line ${e.lineNumber}): ${e.message}")
        }
    }

    private fun xml(text: String) = text.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")

    private fun sdkTool(tool: String): File = WindowsSdk.tool(tool, sdkBinDir.orNull)

    companion object {
        /** The launcher (and the startup task) that starts Estuary in the tray. */
        const val STARTUP_LAUNCHER = "EstuaryAtLogin"

        /** The command (in the user's PATH) that runs the packaged app from anywhere. */
        const val EXECUTION_ALIAS = "estuary.exe"

        /** Windows' "unsigned" publisher OID: what `Add-AppxPackage -AllowUnsigned` accepts. */
        const val UNSIGNED_PUBLISHER = "CN=Estuary, OID.2.25.311729368913984317654407730594956997722=1"

        /** Indexes the folder it's run on (Assets/ alone), its file names' qualifiers included. */
        private val PRI_CONFIG = """
            |<?xml version="1.0" encoding="utf-8"?>
            |<resources targetOsVersion="10.0.0" majorVersion="1">
            |  <index root="\" startIndexAt="\">
            |    <default>
            |      <qualifier name="Language" value="en-US" />
            |      <qualifier name="Contrast" value="standard" />
            |      <qualifier name="Scale" value="100" />
            |      <qualifier name="HomeRegion" value="001" />
            |      <qualifier name="TargetSize" value="256" />
            |      <qualifier name="LayoutDirection" value="LTR" />
            |      <qualifier name="Theme" value="dark" />
            |      <qualifier name="AlternateForm" value="" />
            |      <qualifier name="DXFeatureLevel" value="DX9" />
            |      <qualifier name="Configuration" value="" />
            |      <qualifier name="DeviceFamily" value="Universal" />
            |      <qualifier name="Custom" value="" />
            |    </default>
            |    <indexer-config type="folder" foldernameAsQualifier="true" filenameAsQualifier="true" qualifierDelimiter="." />
            |  </index>
            |</resources>
            |
        """.trimMargin()
    }
}
