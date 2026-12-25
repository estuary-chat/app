package chat.estuary.ui.theme

import chat.estuary.prefs.PropertiesFileStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Files

class AppearanceStoreTest {

    /** Only what the user chose is kept: the default may differ by system, and change. */
    @Test
    fun coloursAreStoredOnceChosen() {
        val dir = Files.createTempDirectory("estuary-appearance-test").toFile()
        try {
            val stored = PropertiesFileStore(dir.resolve("appearance.properties"))
            AppearanceStore(stored).update { it.copy(textScale = 1.1f) }
            assertFalse("color_source" in stored)
            assertNull(AppearanceStore(stored).state.value.chosenSource)

            AppearanceStore(stored).setSource(ColorSource.Estuary)
            val again = AppearanceStore(stored)
            assertEquals(ColorSource.Estuary, again.state.value.source)
            assertEquals(1.1f, again.state.value.textScale)

            again.reset()
            assertNull(AppearanceStore(stored).state.value.chosenSource)
        } finally {
            dir.deleteRecursively()
        }
    }

    /** Colours stored before 0.10.0, along with any other change. */
    @Test
    fun anOldOrangeIsNoChoiceWhereItWasTheDefault() {
        fun old(source: ColorSource?, startedOrange: Boolean) = AppearanceStore.chosenSource(source, chosen = false, startedOrange)
        // Android.
        assertNull(old(ColorSource.Estuary, startedOrange = true))
        assertEquals(ColorSource.Custom, old(ColorSource.Custom, startedOrange = true))
        assertEquals(ColorSource.Wallpaper, old(ColorSource.Wallpaper, startedOrange = true))
        // The desktop started with the system's.
        assertEquals(ColorSource.Estuary, old(ColorSource.Estuary, startedOrange = false))
        assertNull(old(null, startedOrange = false))
        // Chosen since.
        assertEquals(ColorSource.Estuary, AppearanceStore.chosenSource(ColorSource.Estuary, chosen = true, startedOrange = true))
    }
}
