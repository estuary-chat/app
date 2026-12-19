package chat.estuary.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Estuary as a Claude Desktop extension: an MCP Bundle (`.mcpb`, a zip with `manifest.json`;
 * github.com/modelcontextprotocol/mcpb) that Claude Desktop installs when it's opened there.
 *
 * Its server is a small Node script (Claude Desktop has Node built in) that runs the installed
 * Estuary with `--mcp` (the desktop's McpBridge): the token, what assistants may do and starting
 * the app in the tray all stay Estuary's, and the bundle holds no secret. The spec documents only
 * servers inside the bundle, hence the script rather than pointing at the app directly.
 */
object ClaudeDesktopBundle {
    const val FILE_NAME = "estuary.mcpb"
    const val MIME_TYPE = "application/zip"

    /**
     * The bundle. [launcher]: the installed app's program, tried first (else the script looks
     * where the installers put Estuary); [tools]: the tools' names and descriptions, for Claude
     * Desktop's listing; [icon]: a PNG.
     */
    fun build(appVersion: String, launcher: String?, tools: List<Pair<String, String>>, icon: ByteArray?): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun add(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            add("manifest.json", prettyJson.encodeToString(JsonObject.serializer(), manifest(appVersion, launcher, tools, icon != null)).toByteArray())
            add(SCRIPT_PATH, SCRIPT.toByteArray())
            icon?.let { add(ICON_PATH, it) }
        }
        return out.toByteArray()
    }

    internal fun manifest(appVersion: String, launcher: String?, tools: List<Pair<String, String>>, hasIcon: Boolean): JsonObject = buildJsonObject {
        put("manifest_version", "0.3")
        put("name", "estuary")
        put("display_name", "Estuary")
        // Semantic versions only (a run from Gradle says "dev").
        put("version", appVersion.takeIf { SEMVER.matches(it) } ?: "0.0.0")
        put(
            "description",
            "Your Matrix and WhatsApp chats in Estuary: read and search them, and, as far as you allow it in " +
                "Estuary, send messages, react and more.",
        )
        put(
            "long_description",
            "Works through the Estuary app on this computer, which starts in the tray when Claude needs it. What " +
                "Claude may do is chosen in Estuary, Settings › MCP server, and each message it sends can wait for " +
                "your OK. Locked chats are never shown. Nothing goes through a server of Estuary's.",
        )
        putJsonObject("author") {
            put("name", "Estuary")
            put("url", HOMEPAGE)
        }
        put("homepage", HOMEPAGE)
        put("license", "Unlicense")
        if (hasIcon) put("icon", ICON_PATH)
        putJsonObject("server") {
            put("type", "node")
            put("entry_point", SCRIPT_PATH)
            putJsonObject("mcp_config") {
                put("command", "node")
                putJsonArray("args") {
                    add("\${__dirname}/$SCRIPT_PATH")
                    launcher?.let { add(it) }
                }
            }
        }
        putJsonArray("tools") {
            tools.forEach { (name, description) ->
                add(buildJsonObject {
                    put("name", name)
                    put("description", description)
                })
            }
        }
        // Where Claude Desktop runs.
        putJsonObject("compatibility") {
            putJsonArray("platforms") {
                add("darwin")
                add("win32")
            }
        }
    }

    private const val HOMEPAGE = "https://estuary.devs.surf"
    private const val SCRIPT_PATH = "server/index.js"
    private const val ICON_PATH = "icon.png"
    private val SEMVER = Regex("""\d+\.\d+\.\d+([-+].*)?""")
    private val prettyJson = Json { prettyPrint = true }

    /**
     * Runs the installed Estuary with `--mcp`, Claude Desktop's messages passed to it and back
     * through pipes of its own: what Claude Desktop hands its Node (packaged, on Windows) can't
     * always be handed on as it is. What happens goes to stderr, which Claude Desktop logs.
     * Estuary not found: each request is answered with how to fix it, rather than a server that
     * just goes away.
     */
    private val SCRIPT = """
        |// Estuary for Claude Desktop: runs the installed Estuary with --mcp, which passes Claude's
        |// messages to the running app (starting it in the tray if need be). Nothing else happens here.
        |'use strict';
        |const { spawn } = require('child_process');
        |const fs = require('fs');
        |const os = require('os');
        |const path = require('path');
        |
        |// Where Estuary may be: the program this bundle was made for, then where its installers put it.
        |function places() {
        |  const list = [];
        |  if (process.argv[2]) list.push(process.argv[2]);
        |  if (process.platform === 'win32') {
        |    const local = process.env.LOCALAPPDATA || path.join(os.homedir(), 'AppData', 'Local');
        |    list.push(path.join(local, 'Estuary App', 'Estuary.exe'));
        |    list.push(path.join(local, 'Microsoft', 'WindowsApps', 'estuary.exe'));
        |  } else if (process.platform === 'darwin') {
        |    list.push('/Applications/Estuary.app/Contents/MacOS/Estuary');
        |    list.push(path.join(os.homedir(), 'Applications', 'Estuary.app', 'Contents', 'MacOS', 'Estuary'));
        |  } else {
        |    list.push('/opt/estuary/bin/Estuary');
        |  }
        |  return list;
        |}
        |
        |const app = places().find((place) => {
        |  try { return fs.existsSync(place); } catch (e) { return false; }
        |});
        |
        |if (app) {
        |  process.stderr.write('Starting ' + app + ' --mcp\n');
        |  const child = spawn(app, ['--mcp'], { stdio: ['pipe', 'pipe', 'pipe'], windowsHide: true });
        |  process.stdin.pipe(child.stdin);
        |  child.stdout.pipe(process.stdout);
        |  child.stderr.pipe(process.stderr);
        |  child.on('error', (e) => {
        |    process.stderr.write('Estuary could not be started: ' + e.message + '\n');
        |    process.exit(1);
        |  });
        |  // Once its output is all passed on.
        |  child.on('close', (code, signal) => {
        |    if (code !== 0) process.stderr.write('Estuary stopped (' + (signal || code) + ')\n');
        |    process.exit(code === null ? 1 : code);
        |  });
        |  for (const signal of ['SIGINT', 'SIGTERM']) process.on(signal, () => child.kill(signal));
        |} else {
        |  const message = 'Estuary was not found on this computer. Install it from $HOMEPAGE, ' +
        |    'or add it to Claude Desktop again from Estuary: Settings, MCP server.';
        |  process.stderr.write(message + '\n');
        |  let buffered = '';
        |  process.stdin.setEncoding('utf8');
        |  process.stdin.on('data', (chunk) => {
        |    buffered += chunk;
        |    let end;
        |    while ((end = buffered.indexOf('\n')) >= 0) {
        |      const line = buffered.slice(0, end).trim();
        |      buffered = buffered.slice(end + 1);
        |      if (!line) continue;
        |      let request;
        |      try { request = JSON.parse(line); } catch (e) { continue; }
        |      if (request.id === undefined || request.id === null || !request.method) continue;
        |      process.stdout.write(JSON.stringify({ jsonrpc: '2.0', id: request.id, error: { code: -32603, message: message } }) + '\n');
        |    }
        |  });
        |  process.stdin.on('end', () => process.exit(0));
        |}
        |""".trimMargin()
}
