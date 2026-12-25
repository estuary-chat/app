package chat.estuary.platform

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Test

class SystemAccentTest {
    @Test
    fun readsWindowsColorsBackwards() {
        // Windows' own blue, #0078D4, as its registry has it: 0xAABBGGRR.
        assertEquals(Color(0xFF0078D4), SystemAccent.windowsColor(0xFFD47800.toInt()))
    }
}
