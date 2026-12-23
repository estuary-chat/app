package chat.estuary.ui.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The hiding tab bar: no room taken (the list starts at the window's edge), out over the list
 * when the pointer reaches the edge, away again after. Rendered off screen, clicks included.
 */
@OptIn(ExperimentalComposeUiApi::class)
class HidingRailTest {

    @Test
    fun theRailComesOutAtTheEdgeAndGoesAway() {
        var listLeft = -1f
        var railButton = Rect.Zero
        var railClicks = 0
        var listClicks = 0
        var railLeft = 0f
        lateinit var state: RailReveal
        lateinit var hiddenState: androidx.compose.runtime.State<Float>
        val scene = ImageComposeScene(width = 900, height = 600) {
            val reveal = remember { RailReveal() }
            val hidden = rememberRailHidden(reveal)
            state = reveal
            hiddenState = hidden
            Row(Modifier.fillMaxSize().revealsRail(reveal, hidden)) {
                NavigationRail(Modifier.hidingRail(reveal, hidden).onGloballyPositioned { railLeft = it.boundsInRoot().left }) {
                    NavigationRailItem(
                        selected = true,
                        onClick = { railClicks++ },
                        icon = { BadgedBox(badge = { Badge() }) { Icon(Icons.Default.Settings, null) } },
                        modifier = Modifier.onGloballyPositioned { railButton = it.boundsInRoot() },
                    )
                }
                Box(
                    Modifier.weight(1f).fillMaxHeight()
                        .onGloballyPositioned { listLeft = it.boundsInRoot().left }
                        .clickable { listClicks++ },
                )
            }
        }
        var time = 0L
        fun frames(count: Int) = repeat(count) {
            scene.render(time)
            time += 16_000_000L
        }
        fun click(at: Offset) {
            scene.sendPointerEvent(PointerEventType.Press, at)
            scene.sendPointerEvent(PointerEventType.Release, at)
            frames(2)
        }
        try {
            frames(10)
            assertEquals(0f, listLeft)
            click(Offset(30f, 300f))
            assertEquals(1 to 0, listClicks to railClicks)

            // The pointer at the edge: out, and its buttons take clicks.
            scene.sendPointerEvent(PointerEventType.Move, Offset(2f, 300f))
            frames(30)
            click(railButton.center)
            assertEquals(1 to 1, listClicks to railClicks)
            // The list hasn't moved.
            assertEquals(0f, listLeft)

            // Away from it: gone again, after the wait (real time) and the slide.
            scene.sendPointerEvent(PointerEventType.Move, Offset(600f, 300f))
            frames(2)
            Thread.sleep(400)
            frames(40)
            click(Offset(30f, 300f))
            assertEquals("near ${state.pointerNear} focus ${state.focusInside} hidden ${hiddenState.value} left $railLeft", 2 to 1, listClicks to railClicks)
        } finally {
            scene.close()
        }
    }
}
