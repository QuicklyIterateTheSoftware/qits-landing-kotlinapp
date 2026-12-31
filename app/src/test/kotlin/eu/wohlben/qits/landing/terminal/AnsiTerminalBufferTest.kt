package eu.wohlben.qits.landing.terminal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AnsiTerminalBufferTest {

    @Test
    fun `parses SGR standard, bright, 256-color, RGB colors and text attributes with reset`() {
        val buf = AnsiTerminalBuffer()
        buf.feed(
            "\u001b[1;31mRedBold" +
                "\u001b[22;3;4;92mBrightGreenIU" +
                "\u001b[23;24;38;5;196;48;5;236mPal256" +
                "\u001b[38;2;10;20;30;48;2;40;50;60;2;7mRgbDimRev" +
                "\u001b[27;39;49mDefColors" +
                "\u001b[0mPlain",
        )

        val lines = buf.snapshot()
        assertEquals(1, lines.size)
        val spans = lines.single().spans
        assertEquals(6, spans.size)

        assertEquals("RedBold", spans[0].text)
        assertEquals(AnsiColors.STANDARD_16[1], spans[0].style.fg)
        assertTrue(spans[0].style.bold)

        assertEquals("BrightGreenIU", spans[1].text)
        assertEquals(AnsiColors.STANDARD_16[10], spans[1].style.fg)
        assertFalse(spans[1].style.bold)
        assertTrue(spans[1].style.italic)
        assertTrue(spans[1].style.underline)

        assertEquals("Pal256", spans[2].text)
        assertEquals(AnsiColors.color256(196), spans[2].style.fg)
        assertEquals(AnsiColors.color256(236), spans[2].style.bg)
        assertFalse(spans[2].style.italic)
        assertFalse(spans[2].style.underline)

        assertEquals("RgbDimRev", spans[3].text)
        assertEquals(AnsiColors.rgb(10, 20, 30), spans[3].style.fg)
        assertEquals(AnsiColors.rgb(40, 50, 60), spans[3].style.bg)
        assertTrue(spans[3].style.dim)
        assertTrue(spans[3].style.reverse)

        assertEquals("DefColors", spans[4].text)
        assertNull(spans[4].style.fg)
        assertNull(spans[4].style.bg)
        assertFalse(spans[4].style.reverse)
        assertTrue(spans[4].style.dim)

        assertEquals("Plain", spans[5].text)
        assertEquals(TerminalStyle.DEFAULT, spans[5].style)
    }

    @Test
    fun `parses colon-separated extended SGR and empty reset`() {
        val buf = AnsiTerminalBuffer()
        buf.feed("\u001b[38:2::12:34:56;48:5:21mCol\u001b[mNorm")
        val spans = buf.snapshot().single().spans
        assertEquals(2, spans.size)
        assertEquals(AnsiColors.rgb(12, 34, 56), spans[0].style.fg)
        assertEquals(AnsiColors.color256(21), spans[0].style.bg)
        assertEquals(TerminalStyle.DEFAULT, spans[1].style)
    }

    @Test
    fun `handles escape sequences and surrogate pairs split arbitrarily across frames`() {
        val buf = AnsiTerminalBuffer()
        val payload = "\u001b[33mHello\u001b]0;Window Title\u0007 \u001b[1;38;2;255;0;128mWorld🚀\u001b[0m!"
        // Feed 1 char at a time to verify incremental state transitions across every boundary.
        for (ch in payload) {
            buf.feed(ch.toString())
        }

        val lines = buf.snapshot()
        assertEquals(1, lines.size)
        assertEquals("Hello World🚀!", lines.single().plainText)
        assertEquals(AnsiColors.STANDARD_16[3], lines.single().spans[0].style.fg)
        assertEquals(AnsiColors.rgb(255, 0, 128), lines.single().spans[1].style.fg)
        assertTrue(lines.single().spans[1].style.bold)
        assertEquals(TerminalStyle.DEFAULT, lines.single().spans[2].style)
    }

    @Test
    fun `handles carriage return overwrite, backspace, and 8-column tab stops`() {
        val buf = AnsiTerminalBuffer()
        buf.feed("Progress 10%\rProgress 99%\r\n")
        buf.feed("abc\bd\r\n")
        buf.feed("a\tb\r\n")

        val lines = buf.snapshot().map { it.plainText }
        assertEquals(listOf("Progress 99%", "abd", "a       b"), lines)
    }

    @Test
    fun `handles CSI K line erases and CSI J display erases`() {
        val buf = AnsiTerminalBuffer()
        buf.feed("abcdef\r\u001b[3C\u001b[K\r\n") // erase to end of line from col 3 -> "abc"
        buf.feed("abcdef\r\u001b[2C\u001b[1K\r\n") // erase 0..2 inclusive -> "   def"
        buf.feed("temporary\u001b[2Kkept") // clear entire line, then write "kept" at col 9 -> Wait: 2K doesn't move cursor; test with \r
        buf.reset()

        buf.feed("abcdef\r\u001b[3C\u001b[0K\r\n")
        buf.feed("abcdef\r\u001b[2C\u001b[1K\r\n")
        buf.feed("gone\u001b[2K\rkept")
        assertEquals(listOf("abc", "   def", "kept"), buf.snapshot().map { it.plainText })

        // CSI 2J clears viewport
        buf.feed("\u001b[2J\u001b[Hfresh")
        assertEquals(listOf("fresh"), buf.snapshot().map { it.plainText })

        // CSI 0J clears from cursor down
        buf.feed("\r\nrow2\r\nrow3\u001b[2;3H\u001b[0J")
        assertEquals(listOf("fresh", "ro"), buf.snapshot().map { it.plainText })
    }

    @Test
    fun `handles cursor motion and alternate screen without garbling primary scrollback`() {
        val buf = AnsiTerminalBuffer(maxScrollbackLines = 100, virtualRows = 10)
        buf.feed("primary-1\r\nprimary-2\r\n")

        // Enter alternate screen, draw a TUI with cursor positioning.
        buf.feed("\u001b[?1049h\u001b[1;1HHeader\u001b[3;1HRow3\u001b[2A\u001b[5GInline")
        val altLines = buf.snapshot().map { it.plainText }
        assertEquals(listOf("HeadInline", "", "Row3"), altLines)

        // Exit alternate screen: primary scrollback/viewport must be completely intact.
        buf.feed("\u001b[?1049lprimary-3")
        val primaryLines = buf.snapshot().map { it.plainText }
        assertEquals(listOf("primary-1", "primary-2", "primary-3"), primaryLines)
    }

    @Test
    fun `strips OSC, DCS, private modes, unknown CSI, and 2-byte ESC without leaking escape text`() {
        val buf = AnsiTerminalBuffer()
        buf.feed(
            "\u001b]0;title with bel\u0007" +
                "\u001b]8;;https://example.test\u001b\\Link\u001b]8;;\u001b\\" +
                "\u001bP+q544e\u001b\\" +
                "\u001b[?25l\u001b[?2004h\u001b[?2026h" +
                "\u001b[>0u\u001b[99z" +
                "\u001b(B" +
                " Clean",
        )
        assertEquals(listOf("Link Clean"), buf.snapshot().map { it.plainText })
    }

    @Test
    fun `enforces bounded scrollback eviction and line length cap`() {
        val buf = AnsiTerminalBuffer(maxScrollbackLines = 10, maxLineLength = 16, virtualRows = 4)
        for (i in 1..25) {
            buf.feed("line-$i-0123456789abcdef\r\n")
        }

        val lines = buf.snapshot().map { it.plainText }
        assertEquals(10, lines.size)
        assertTrue(lines.all { it.length <= 16 })
        assertEquals("line-16-01234567", lines.first())
        assertEquals("line-25-01234567", lines.last())
    }
}
