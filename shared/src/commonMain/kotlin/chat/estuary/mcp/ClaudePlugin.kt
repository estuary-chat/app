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
 * Estuary as a Claude plugin, for Cowork and Claude Code: a zip with `.claude-plugin/plugin.json`
 * and `.mcp.json` at its top (claude.com/docs/plugins/build), uploaded in Claude (your plugins ›
 * Add › Upload plugin). Its MCP server is the installed Estuary run with `--mcp` on this computer,
 * which Claude starts in Cowork sessions on the computer and in Claude Code; chats don't run a
 * plugin's local servers (the extension, [ClaudeDesktopBundle], is for those).
 *
 * It holds no secret (the token stays Estuary's), but the program's path goes with it to Claude:
 * on Windows it's in the user's folder, so it has their name in it.
 */
object ClaudePlugin {
    const val FILE_NAME = "estuary-plugin.zip"
    const val MIME_TYPE = "application/zip"

    /** The plugin, its server being [launcher] (the installed app's program) with `--mcp`. */
    fun build(appVersion: String, launcher: String): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun add(name: String, json: JsonObject) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(prettyJson.encodeToString(JsonObject.serializer(), json).toByteArray())
                zip.closeEntry()
            }
            add(".claude-plugin/plugin.json", manifest(appVersion))
            add(".mcp.json", servers(launcher))
        }
        return out.toByteArray()
    }

    internal fun manifest(appVersion: String): JsonObject = buildJsonObject {
        put("name", "estuary")
        // Semantic versions only (a run from Gradle says "dev").
        put("version", appVersion.takeIf { SEMVER.matches(it) } ?: "0.0.0")
        put(
            "description",
            "Your Matrix and WhatsApp chats in Estuary: read and search them, and, as far as you allow it in " +
                "Estuary, send messages, react and more. Runs through the Estuary app on this computer.",
        )
        putJsonObject("author") {
            put("name", "Estuary")
            put("url", HOMEPAGE)
        }
        put("homepage", HOMEPAGE)
        put("license", "Unlicense")
        putJsonArray("keywords") {
            add("messaging")
            add("matrix")
            add("whatsapp")
        }
    }

    internal fun servers(launcher: String): JsonObject = buildJsonObject {
        putJsonObject("mcpServers") {
            putJsonObject("estuary") {
                put("type", "stdio")
                put("command", launcher)
                putJsonArray("args") { add("--mcp") }
            }
        }
    }

    private const val HOMEPAGE = "https://estuary.devs.surf"
    private val SEMVER = Regex("""\d+\.\d+\.\d+([-+].*)?""")
    private val prettyJson = Json { prettyPrint = true }
}
