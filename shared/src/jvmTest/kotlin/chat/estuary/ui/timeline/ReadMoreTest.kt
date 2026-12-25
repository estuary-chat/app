package chat.estuary.ui.timeline

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.toSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Long messages: cut short, and opened without moving what's being read. Rendered off screen. */
@OptIn(ExperimentalComposeUiApi::class)
class ReadMoreTest {

    /** A chat with a message of [lines] lines, and one more below it. */
    private class Chat(lines: Int, line: (Int) -> String = { "Line $it" }) {
        val text = AnnotatedString((1..lines).joinToString("\n", transform = line)).withQuotes(Color.Gray)
        var layout: TextLayoutResult? = null
        var message = Rect.Zero
        private lateinit var list: LazyListState

        val scene = ImageComposeScene(width = 400, height = 700) {
            val listState = rememberLazyListState().also { list = it }
            CompositionLocalProvider(
                LocalMakeRoomBelow provides {
                    listState.requestScrollToItem(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset + it)
                },
            ) {
                LazyColumn(Modifier.fillMaxSize(), listState, reverseLayout = true) {
                    item { Text("The newest message") }
                    item {
                        Box(Modifier.animateItem().onGloballyPositioned { message = it.place() }) {
                            var latest by remember { mutableStateOf<TextLayoutResult?>(null) }
                            ReadMore({ latest }) { lines ->
                                Text(
                                    text,
                                    maxLines = lines,
                                    onTextLayout = { latest = it; layout = it },
                                    modifier = Modifier.quoteBars(text, { latest }, Color.Red),
                                )
                            }
                        }
                    }
                    items(30) { Text("An older message") }
                }
            }
        }

        private var time = 0L

        fun frames(count: Int) = repeat(count) {
            scene.render(time)
            time += 16_000_000L
        }

        fun scrollToNewest() = list.requestScrollToItem(0)

        fun clickButton() {
            assertTrue("the button is out of sight: $message", message.bottom <= 700f)
            val at = Offset(message.left + 10f, message.bottom - 12f)
            scene.sendPointerEvent(PointerEventType.Press, at)
            scene.sendPointerEvent(PointerEventType.Release, at)
        }

        private fun LayoutCoordinates.place() = Rect(positionInRoot(), size.toSize())
    }

    private fun chat(lines: Int, line: (Int) -> String = { "Line $it" }, check: Chat.() -> Unit) {
        val chat = Chat(lines, line)
        try {
            chat.frames(3)
            chat.check()
        } finally {
            chat.scene.close()
        }
    }

    @Test
    fun aLongMessageOpensDownwards() = chat(lines = 200) {
        val cut = message
        val shown = layout!!.getLineBottom(SHOWN_LINES - 1)
        assertTrue("$cut", cut.height > shown && cut.height < shown + 60)

        // Its start stays put, from the very first frame.
        clickButton()
        frames(1)
        assertEquals(cut.top, message.top, 1f)
        assertEquals(200, layout!!.lineCount)
        assertTrue("$message", message.height > layout!!.size.height)
        frames(20)
        assertEquals(cut.top, message.top, 1f)
    }

    @Test
    fun aMessageAFewLinesLongerShowsWhole() = chat(lines = WHOLE_LINES) {
        assertFalse(layout!!.multiParagraph.didExceedMaxLines)
        assertEquals(layout!!.size.height.toFloat(), message.height, 0f)
    }

    @Test
    fun anOpenedMessageCanBeCutAgain() = chat(lines = 30) {
        val cut = message.height
        clickButton()
        frames(20)
        assertTrue(message.height > cut)
        // It grew downwards, out of sight: down to its end, where the button is.
        scrollToNewest()
        frames(20)
        clickButton()
        frames(20)
        assertEquals(cut, message.height, 0f)
    }

    /** Quotes make paragraphs of their own, and those past the cut aren't laid out at all. */
    @Test
    fun quotesInTheHiddenPartDrawOnceItOpens() = chat(lines = 60, line = { if (it % 10 < 3) "> Quote $it" else "Line $it" }) {
        val shown = layout!!
        for (y in 0..shown.size.height step 5) linkAt(text, shown, Offset(shown.size.width - 1f, y.toFloat()))
        clickButton()
        frames(3)
        assertFalse(layout!!.multiParagraph.didExceedMaxLines)
        assertTrue(layout!!.lineCount >= 60)
    }

    @Test
    fun mostMessagesAreNeverMeasuredForIt() {
        assertFalse(mayBeLong("Hi! See you at eight?"))
        assertFalse(mayBeLong("word ".repeat(40)))
        assertTrue(mayBeLong("word ".repeat(100)))
        assertTrue(mayBeLong("\n".repeat(WHOLE_LINES)))
    }
}
