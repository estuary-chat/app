package chat.estuary.ui.timeline

import org.junit.Assert.assertEquals
import org.junit.Test

class SoftBreaksTest {
    @Test
    fun aLineBreakInTheTextShows() {
        assertEquals("<p>first line<br>second line</p>", softBreaksToBr("<p>first line\nsecond line</p>"))
        assertEquals("one<br>two<br><br>three", softBreaksToBr("one\ntwo\n\nthree"))
        // Next to formatting inside the line, it's still the sender's.
        assertEquals("<b>bold</b><br>next", softBreaksToBr("<b>bold</b>\nnext"))
        assertEquals("before<br><i>after</i>", softBreaksToBr("before\n<i>after</i>"))
    }

    @Test
    fun layoutBreaksStay() {
        // Between blocks, around list items, at the start and end: only how the HTML is written.
        val list = "<p>Things:</p>\n<ul>\n<li>one</li>\n<li>two</li>\n</ul>\n"
        assertEquals(list, softBreaksToBr(list))
        assertEquals("<p>\nHello\n</p>", softBreaksToBr("<p>\nHello\n</p>"))
        // Already a break.
        assertEquals("a<br>\nb", softBreaksToBr("a<br>\nb"))
        // Preformatted text keeps its own.
        assertEquals("<pre><code>x\ny</code></pre>", softBreaksToBr("<pre><code>x\ny</code></pre>"))
        assertEquals("no breaks", softBreaksToBr("no breaks"))
    }
}
