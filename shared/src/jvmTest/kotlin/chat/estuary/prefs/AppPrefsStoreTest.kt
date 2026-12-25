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

    /** Settings saved before 0.10.0, which had one switch where there are more now. */
    @Test
    fun olderSwitchesCarryOver() {
        val dir = Files.createTempDirectory("estuary-prefs-test").toFile()
        try {
            val old = PropertiesFileStore(dir.resolve("old.properties"))
            old.edit {
                putBoolean("swipe_to_reply", false)
                putBoolean("show_unsupported", false)
            }
            val read = AppPrefsStore(old).current
            assertEquals(ReplySwipe.Off, read.replySwipe)
            assertEquals(false, read.showUnsupportedWhatsApp)
            // Left out on Matrix unless asked for.
            assertEquals(false, read.showUnsupportedMatrix)

            val fresh = AppPrefsStore(PropertiesFileStore(dir.resolve("fresh.properties"))).current
            assertEquals(ReplySwipe.Left, fresh.replySwipe)
            assertEquals(true, fresh.showUnsupportedWhatsApp)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun hiddenTypesAreKeptOnlyOnceChanged() {
        val dir = Files.createTempDirectory("estuary-prefs-test").toFile()
        try {
            val file = PropertiesFileStore(dir.resolve("prefs.properties"))
            val store = AppPrefsStore(file)
            store.update { it.copy(replySwipe = ReplySwipe.Right, doubleTap = DoubleTap.React) }
            // Untouched: a later version's own list replaces it.
            assertNull(file.getStringSet("hidden_event_types"))

            store.update { it.copy(hiddenEventTypes = listOf("com.example.")) }
            assertEquals(listOf("com.example."), AppPrefsStore(file).current.hiddenEventTypes)
            store.update { it.copy(hiddenEventTypes = emptyList()) }
            assertEquals(emptyList<String>(), AppPrefsStore(file).current.hiddenEventTypes)
            store.update { it.copy(hiddenEventTypes = AppPrefs.DEFAULT_HIDDEN_TYPES.reversed()) }
            assertNull(file.getStringSet("hidden_event_types"))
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
