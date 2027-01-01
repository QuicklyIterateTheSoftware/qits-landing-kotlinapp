package eu.wohlben.qits.landing.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MarkdownRendererTest {
    @Test
    fun `parseMarkdownBlocks parses H1 through H6 and strips optional trailing hashes`() {
        val md = """
            # Heading 1 #
            ## Heading 2 ##
            ### Heading 3
            #### Heading 4 ####
            ##### Heading 5
            ###### Heading 6 ###
            ## C# support
            #NotAHeading
            ####### SevenHashes
        """.trimIndent()

        assertEquals(
            listOf(
                MarkdownBlock.Heading(1, "Heading 1"),
                MarkdownBlock.Heading(2, "Heading 2"),
                MarkdownBlock.Heading(3, "Heading 3"),
                MarkdownBlock.Heading(4, "Heading 4"),
                MarkdownBlock.Heading(5, "Heading 5"),
                MarkdownBlock.Heading(6, "Heading 6"),
                MarkdownBlock.Heading(2, "C# support"),
                MarkdownBlock.Paragraph("#NotAHeading ####### SevenHashes"),
            ),
            parseMarkdownBlocks(md),
        )
    }

    @Test
    fun `parseMarkdownBlocks preserves nested bullet indentation, plus markers, and continuations`() {
        val md = """
            - Top dash
              continuation line
              * Nested star
                + Deep plus
                    - Deeper level
                      still deeper
            	- Tab nested
        """.trimIndent()

        assertEquals(
            listOf(
                MarkdownBlock.BulletItem("Top dash continuation line", indentLevel = 0),
                MarkdownBlock.BulletItem("Nested star", indentLevel = 1),
                MarkdownBlock.BulletItem("Deep plus", indentLevel = 2),
                MarkdownBlock.BulletItem("Deeper level still deeper", indentLevel = 4),
                MarkdownBlock.BulletItem("Tab nested", indentLevel = 1),
            ),
            parseMarkdownBlocks(md),
        )
    }

    @Test
    fun `parseMarkdownBlocks parses ordered lists with dot or paren and continuations`() {
        val md = """
            1. First item
               with continuation
            2) Second item
              1. Nested ordered
        """.trimIndent()

        assertEquals(
            listOf(
                MarkdownBlock.OrderedItem("1", "First item with continuation", indentLevel = 0),
                MarkdownBlock.OrderedItem("2", "Second item", indentLevel = 0),
                MarkdownBlock.OrderedItem("1", "Nested ordered", indentLevel = 1),
            ),
            parseMarkdownBlocks(md),
        )
    }

    @Test
    fun `parseMarkdownBlocks parses fenced code blocks with backticks, tildes, and unclosed EOF`() {
        val md = """
            ```kotlin
            fun greet() {
                println("hi")
            }
            ```

            ~~~
            plain tilde block
            ~~~

            ```sh
            echo unclosed
        """.trimIndent()

        assertEquals(
            listOf(
                MarkdownBlock.CodeBlock("fun greet() {\n    println(\"hi\")\n}", language = "kotlin"),
                MarkdownBlock.CodeBlock("plain tilde block", language = null),
                MarkdownBlock.CodeBlock("echo unclosed", language = "sh"),
            ),
            parseMarkdownBlocks(md),
        )
    }

    @Test
    fun `parseMarkdownBlocks parses recursive blockquotes, horizontal rules, and hard breaks`() {
        val md = """
            > ### Notice
            > - Quoted bullet
            > > Nested quote

            ---
            * * *
            ___

            Line one  
            Line two\
            Line three
        """.trimIndent()

        assertEquals(
            listOf(
                MarkdownBlock.Blockquote(
                    listOf(
                        MarkdownBlock.Heading(3, "Notice"),
                        MarkdownBlock.BulletItem("Quoted bullet", indentLevel = 0),
                        MarkdownBlock.Blockquote(listOf(MarkdownBlock.Paragraph("Nested quote"))),
                    ),
                ),
                MarkdownBlock.Rule,
                MarkdownBlock.Rule,
                MarkdownBlock.Rule,
                MarkdownBlock.Paragraph("Line one\nLine two\nLine three"),
            ),
            parseMarkdownBlocks(md),
        )
    }

    @Test
    fun `renderInlineMarkdown parses ticket links with nested inline code and clickable http annotation`() {
        val clicked = mutableListOf<String>()
        val rendered = renderInlineMarkdown(
            text = "[`qits-6129`](https://qits.wohlben.eu/projects/qits/work/detail/qits-6129) — Add pull-to-refresh",
            codeBackground = Color.LightGray,
            linkColor = Color.Blue,
            onLinkClick = { clicked += it },
        )

        assertEquals("qits-6129 — Add pull-to-refresh", rendered.text)
        assertFalse(rendered.text.contains("https://"))
        assertFalse(rendered.text.contains("["))
        assertFalse(rendered.text.contains("]("))

        val links = rendered.getLinkAnnotations(0, rendered.length)
        assertEquals(1, links.size)
        assertEquals(0, links[0].start)
        assertEquals("qits-6129".length, links[0].end)
        val clickable = links[0].item as LinkAnnotation.Clickable
        assertEquals("https://qits.wohlben.eu/projects/qits/work/detail/qits-6129", clickable.tag)
        assertEquals(Color.Blue, clickable.styles?.style?.color)
        assertEquals(TextDecoration.Underline, clickable.styles?.style?.textDecoration)

        clickable.linkInteractionListener?.onClick(clickable)
        assertEquals(listOf("https://qits.wohlben.eu/projects/qits/work/detail/qits-6129"), clicked)

        assertTrue(
            rendered.spanStyles.any {
                it.start == 0 &&
                    it.end == "qits-6129".length &&
                    it.item.fontFamily == FontFamily.Monospace &&
                    it.item.background == Color.LightGray
            },
        )
    }

    @Test
    fun `renderInlineMarkdown handles link titles, angle URLs, balanced parens, and safe non-http links`() {
        val rendered = renderInlineMarkdown(
            text = "[**Docs**](https://en.wikipedia.org/wiki/Foo_(bar) \"Wiki\") " +
                "[angle](<http://example.com/a>) " +
                "[js](javascript:alert(1)) " +
                "[rel](/docs/guide.md) " +
                "[file](file:///etc/passwd)",
            codeBackground = Color.Gray,
            linkColor = Color.Blue,
        )

        assertEquals("Docs angle js rel file", rendered.text)
        val links = rendered.getLinkAnnotations(0, rendered.length)
        assertEquals(2, links.size)
        assertEquals("https://en.wikipedia.org/wiki/Foo_(bar)", (links[0].item as LinkAnnotation.Clickable).tag)
        assertEquals("http://example.com/a", (links[1].item as LinkAnnotation.Clickable).tag)
        assertTrue(rendered.spanStyles.any { it.item.fontWeight == FontWeight.Bold && it.start == 0 && it.end == 4 })
    }

    @Test
    fun `renderInlineMarkdown supports bold, italic, bold italic, strikethrough, and nested combinations`() {
        val rendered = renderInlineMarkdown(
            text = "**bold** __also bold__ *italic* _also italic_ ***both*** ___both2___ ~~gone~~ " +
                "**bold with `code` and *inner***",
            codeBackground = Color.Gray,
        )

        assertEquals(
            "bold also bold italic also italic both both2 gone bold with code and inner",
            rendered.text,
        )
        assertTrue(rendered.spanStyles.any { it.item.fontWeight == FontWeight.Bold && it.item.fontStyle == FontStyle.Italic })
        assertTrue(rendered.spanStyles.any { it.item.textDecoration == TextDecoration.LineThrough })
        assertTrue(rendered.spanStyles.any { it.item.fontFamily == FontFamily.Monospace })
        assertTrue(rendered.spanStyles.any { it.item.fontStyle == FontStyle.Italic && it.item.fontWeight == null })
    }

    @Test
    fun `renderInlineMarkdown preserves intraword underscores and handles escapes and multi-backtick code`() {
        val intraword = renderInlineMarkdown(
            text = "Keep foo_bar_baz and QITS_DOMAIN and foo__bar__baz literal, _but italicize this_.",
            codeBackground = Color.Gray,
        )
        assertEquals(
            "Keep foo_bar_baz and QITS_DOMAIN and foo__bar__baz literal, but italicize this.",
            intraword.text,
        )
        assertEquals(1, intraword.spanStyles.size)
        assertEquals(FontStyle.Italic, intraword.spanStyles.single().item.fontStyle)

        val escaped = renderInlineMarkdown(
            text = """\*not italic\* \_literal\_ \`not code\` \[not link\](https://example.com) \\slash""",
            codeBackground = Color.Gray,
        )
        assertEquals("*not italic* _literal_ `not code` [not link](https://example.com) \\slash", escaped.text)
        assertTrue(escaped.spanStyles.isEmpty())
        assertTrue(escaped.getLinkAnnotations(0, escaped.length).isEmpty())

        val multiTick = renderInlineMarkdown(
            text = "Run `` `qits --help` `` or ``a`b`` and leave `unclosed and **unmatched alone",
            codeBackground = Color.Gray,
        )
        assertEquals("Run `qits --help` or a`b and leave `unclosed and **unmatched alone", multiTick.text)
        assertEquals(2, multiTick.spanStyles.size)
    }

    @Test
    fun `realistic live qits-landing-kotlinapp changelog renders without raw markdown link leakage`() {
        val liveChangelog = """
            # qits-landing-kotlinapp 2027.101.91331

            ## Features

            - Add pull-to-refresh to WebView (`a1b2c3d`)

            ## Tickets

            - [`qits-6129`](https://qits.wohlben.eu/projects/qits/work/detail/qits-6129) — Add pull-to-refresh to the Android app WebView

            ## Report highlights

            - **WebView**: swipe down to reload `QITS_DOMAIN`
            - _Initial release._
        """.trimIndent()

        val blocks = parseMarkdownBlocks(liveChangelog)
        assertEquals(8, blocks.size)
        assertEquals(MarkdownBlock.Heading(1, "qits-landing-kotlinapp 2027.101.91331"), blocks[0])
        assertEquals(MarkdownBlock.Heading(2, "Features"), blocks[1])
        assertEquals(MarkdownBlock.Heading(2, "Tickets"), blocks[3])

        val ticketBullet = blocks[4] as MarkdownBlock.BulletItem
        val renderedTicket = renderInlineMarkdown(ticketBullet.text, Color.Gray, Color.Blue)
        assertEquals("qits-6129 — Add pull-to-refresh to the Android app WebView", renderedTicket.text)
        assertFalse(renderedTicket.text.contains("]("))
        assertFalse(renderedTicket.text.contains("https://"))
        assertEquals(1, renderedTicket.getLinkAnnotations(0, renderedTicket.length).size)
    }

    @Test
    fun `isSafeHttpUrl allows only well-formed http and https URLs`() {
        assertTrue(isSafeHttpUrl("https://qits.wohlben.eu/projects/qits/work/detail/qits-6129"))
        assertTrue(isSafeHttpUrl("http://example.com"))
        assertTrue(isSafeHttpUrl("HTTPS://EXAMPLE.COM/path"))
        assertFalse(isSafeHttpUrl("javascript:alert(1)"))
        assertFalse(isSafeHttpUrl("file:///etc/passwd"))
        assertFalse(isSafeHttpUrl("intent://foo"))
        assertFalse(isSafeHttpUrl("/relative/path"))
        assertFalse(isSafeHttpUrl("https://"))
        assertFalse(isSafeHttpUrl("https:///missing-host"))
        assertFalse(isSafeHttpUrl("https://example.com/has space"))
    }
}
