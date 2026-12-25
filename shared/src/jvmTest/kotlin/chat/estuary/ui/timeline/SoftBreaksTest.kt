package chat.estuary.ui.timeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test
    fun emptyLinesBetweenParagraphsShow() {
        assertEquals("<p>one<br><br>two</p>", spaceParagraphs("<p>one</p>\n<p>two</p>"))
        assertEquals("<ul><li><p>a<br><br>b</p></li></ul>", spaceParagraphs("<ul><li><p>a</p><p dir=\"auto\">b</p></li></ul>"))
        assertEquals("<p>one</p><ul><li>a</li></ul>", spaceParagraphs("<p>one</p><ul><li>a</li></ul>"))
    }

    @Test
    fun htmlThatOnlyBreaksLinesShowsAsTheText() {
        assertTrue(onlyLines("<p>one</p>\n<p>two &amp; three</p>", "one\n\n\n\ntwo & three"))
        assertTrue(onlyLines("one<br />two", "one\ntwo"))
        assertFalse(onlyLines("<p><b>one</b></p>", "one"))
        // Not the same words: what the sender's app shows is in the HTML.
        assertFalse(onlyLines("<p>one</p>", "**one**"))
    }
}
