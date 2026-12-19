package chat.estuary.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Files

class AppPrefsStoreTest {

    /** "Enter sends" from before it had three choices. */
    @Test
    fun enterSendsFromTheOldSwitch() {
        val dir = Files.createTempDirectory("estuary-prefs-test").toFile()
        try {
            fun stored(value: Boolean?) = PropertiesFileStore(dir.resolve("p${value}.properties")).apply {
                if (value != null) edit { putBoolean("enter_sends", value) }
            }
            assertEquals(EnterSends.Always, AppPrefsStore(stored(true)).current.enterSends)
            // Android: off was how it came.
            assertEquals(EnterSends.Automatic, AppPrefsStore(stored(false)).current.enterSends)
            // The desktop: off was a choice.
            assertEquals(EnterSends.Never, AppPrefsStore(stored(false), enterSendsWasOff = EnterSends.Never).current.enterSends)
            assertEquals(EnterSends.Automatic, AppPrefsStore(stored(null)).current.enterSends)
            // Automatic sends only with a hardware keyboard.
            assertEquals(true, EnterSends.Automatic.sends(hardwareKeyboard = true))
            assertEquals(false, EnterSends.Automatic.sends(hardwareKeyboard = false))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun preferencesSurviveARestart() {
        val dir = Files.createTempDirectory("estuary-prefs-test").toFile()
        try {
            val file = dir.resolve("prefs.properties")
            val first = AppPrefsStore(PropertiesFileStore(file))
            first.update {
                it.copy(
                    enterSends = EnterSends.Never,
                    appLockDelaySeconds = 90,
                    wallpaperDim = 0.25f,
                    wallpaper = "#123456",
                    startTab = StartTab.Spaces,
                    spaceGrouping = mapOf("account\tspace" to true, "other" to false),
                    accountLooks = mapOf("a1" to AccountLook(label = "Work\ttab", color = 3), "a2" to AccountLook(color = 1)),
                    whatsAppCallOptions = setOf(WhatsAppCallOption.Voice, WhatsAppCallOption.Phone),
                )
            }
            val saved = first.current

            val reopened = AppPrefsStore(PropertiesFileStore(file)).current
            // A tab in a label is written as a space (the stored form separates fields with tabs).
            assertEquals(saved.copy(accountLooks = mapOf("a1" to AccountLook(label = "Work tab", color = 3), "a2" to AccountLook(color = 1))), reopened)

            first.update { it.copy(wallpaper = null) }
            assertNull(AppPrefsStore(PropertiesFileStore(file)).current.wallpaper)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun parsesHexColoursLikeAndroid() {
        assertEquals(0xFFFF0000.toInt(), parseArgbColor("#FF0000"))
        assertEquals(0x80123456.toInt(), parseArgbColor("#80123456"))
        assertEquals(0x123456 or (0xFF shl 24), AppPrefs(wallpaper = "#123456").wallpaperColor)
        assertNull(AppPrefs(wallpaper = "#12345").wallpaperColor)
    }
}
