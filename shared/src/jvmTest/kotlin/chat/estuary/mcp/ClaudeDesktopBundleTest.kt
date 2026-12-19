package chat.estuary.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

class ClaudeDesktopBundleTest {
    private fun entries(bundle: ByteArray): Map<String, ByteArray> = buildMap {
        ZipInputStream(ByteArrayInputStream(bundle)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                put(entry.name, zip.readBytes())
            }
        }
    }

    @Test
    fun aBundleClaudeDesktopReads() {
        val launcher = """C:\Users\someone\AppData\Local\Estuary App\Estuary.exe"""
        val files = entries(ClaudeDesktopBundle.build("0.7.3", launcher, listOf("list_chats" to "Chats"), byteArrayOf(1, 2, 3)))
        assertEquals(setOf("manifest.json", "server/index.js", "icon.png"), files.keys)

        val manifest = Json.parseToJsonElement(files.getValue("manifest.json").decodeToString()).jsonObject
        assertEquals("0.3", manifest["manifest_version"]!!.jsonPrimitive.content)
        assertEquals("0.7.3", manifest["version"]!!.jsonPrimitive.content)
        assertEquals("icon.png", manifest["icon"]!!.jsonPrimitive.content)
        val server = manifest["server"]!!.jsonObject
        assertEquals("node", server["type"]!!.jsonPrimitive.content)
        assertEquals("server/index.js", server["entry_point"]!!.jsonPrimitive.content)
        val args = server["mcp_config"]!!.jsonObject["args"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("\${__dirname}/server/index.js", launcher), args)
        assertEquals("list_chats", manifest["tools"]!!.jsonArray[0].jsonObject["name"]!!.jsonPrimitive.content)
        // The script runs the app with --mcp.
        assertTrue(files.getValue("server/index.js").decodeToString().contains("spawn(app, ['--mcp']"))
    }

    @Test
    fun aRunFromGradle() {
        val manifest = ClaudeDesktopBundle.manifest("dev", launcher = null, tools = emptyList(), hasIcon = false)
        assertEquals("0.0.0", manifest["version"]!!.jsonPrimitive.content)
        assertEquals(null, manifest["icon"])
        assertEquals(1, manifest["server"]!!.jsonObject["mcp_config"]!!.jsonObject["args"]!!.jsonArray.size)
    }
}

class ClaudePluginTest {
    @Test
    fun aPluginClaudeReads() {
        val launcher = """C:\Users\someone\AppData\Local\Estuary App\Estuary.exe"""
        val files = buildMap {
            ZipInputStream(ByteArrayInputStream(ClaudePlugin.build("0.7.3", launcher))).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    put(entry.name, zip.readBytes().decodeToString())
                }
            }
        }
        assertEquals(setOf(".claude-plugin/plugin.json", ".mcp.json"), files.keys)
        val manifest = Json.parseToJsonElement(files.getValue(".claude-plugin/plugin.json")).jsonObject
        assertEquals("estuary", manifest["name"]!!.jsonPrimitive.content)
        assertEquals("0.7.3", manifest["version"]!!.jsonPrimitive.content)
        val server = Json.parseToJsonElement(files.getValue(".mcp.json")).jsonObject["mcpServers"]!!.jsonObject["estuary"]!!.jsonObject
        assertEquals(launcher, server["command"]!!.jsonPrimitive.content)
        assertEquals(listOf("--mcp"), server["args"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("0.0.0", ClaudePlugin.manifest("dev")["version"]!!.jsonPrimitive.content)
    }
}
