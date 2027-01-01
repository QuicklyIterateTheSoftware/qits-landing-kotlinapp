package eu.wohlben.qits.landing.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em

/** Parsed Markdown block for release notes rendering without external dependencies. */
internal sealed interface MarkdownBlock {
    data class Heading(val level: Int, val text: String) : MarkdownBlock
    data class BulletItem(val text: String, val indentLevel: Int = 0) : MarkdownBlock
    data class OrderedItem(val number: String, val text: String, val indentLevel: Int = 0) : MarkdownBlock
    data class CodeBlock(val code: String, val language: String? = null) : MarkdownBlock
    data class Blockquote(val blocks: List<MarkdownBlock>) : MarkdownBlock
    data class Paragraph(val text: String) : MarkdownBlock
    data object Rule : MarkdownBlock
}

private const val MAX_INDENT_LEVEL = 4
private val HEADING_REGEX = Regex("^[ \\t]{0,3}(#{1,6})[ \\t]+(.+?)[ \\t]*$")
private val RULE_REGEX = Regex("^[ \\t]{0,3}(?:(-[ \\t]*){3,}|(\\*[ \\t]*){3,}|(_[ \\t]*){3,})$")
private val FENCE_OPEN_REGEX = Regex("^([ \\t]*)(`{3,}|~{3,})(.*)$")
private val BLOCKQUOTE_REGEX = Regex("^[ \\t]{0,3}> ?(.*)$")
private val BULLET_REGEX = Regex("^([ \\t]*)([-*+])[ \\t]+(.+)$")
private val ORDERED_REGEX = Regex("^([ \\t]*)(\\d{1,9})[.)][ \\t]+(.+)$")

private const val ASCII_PUNCTUATION = "!\"#\$%&'()*+,-./:;<=>?@[\\]^_`{|}~"

/**
 * Parses Markdown into structured blocks: ATX headings (H1–H6), nested unordered and ordered lists
 * with indented continuations, fenced code blocks, recursive blockquotes, horizontal rules, and
 * paragraphs with explicit hard breaks.
 */
internal fun parseMarkdownBlocks(markdown: String): List<MarkdownBlock> {
    val normalized = markdown.replace("\r\n", "\n").replace("\r", "\n")
    val lines = normalized.lines()
    val blocks = mutableListOf<MarkdownBlock>()
    val paragraphLines = mutableListOf<String>()

    fun flushParagraph() {
        if (paragraphLines.isNotEmpty()) {
            blocks.add(MarkdownBlock.Paragraph(joinLinesWithHardBreaks(paragraphLines)))
            paragraphLines.clear()
        }
    }

    var i = 0
    while (i < lines.size) {
        val rawLine = lines[i]
        if (rawLine.isBlank()) {
            flushParagraph()
            i++
            continue
        }

        val fenceOpen = matchFenceOpen(rawLine)
        if (fenceOpen != null) {
            flushParagraph()
            val (fenceIndent, fenceChar, fenceLen, language) = fenceOpen
            val codeLines = mutableListOf<String>()
            i++
            while (i < lines.size) {
                val candidate = lines[i]
                if (isFenceClose(candidate, fenceChar, fenceLen)) {
                    i++
                    break
                }
                codeLines.add(stripUpToIndent(candidate, fenceIndent))
                i++
            }
            blocks.add(MarkdownBlock.CodeBlock(codeLines.joinToString("\n"), language))
            continue
        }

        val headingMatch = HEADING_REGEX.matchEntire(rawLine)
        if (headingMatch != null) {
            flushParagraph()
            val level = headingMatch.groupValues[1].length
            val text = stripTrailingHashes(headingMatch.groupValues[2])
            if (text.isNotEmpty()) {
                blocks.add(MarkdownBlock.Heading(level, text))
            }
            i++
            continue
        }

        if (RULE_REGEX.matches(rawLine)) {
            flushParagraph()
            blocks.add(MarkdownBlock.Rule)
            i++
            continue
        }

        val quoteMatch = BLOCKQUOTE_REGEX.matchEntire(rawLine)
        if (quoteMatch != null) {
            flushParagraph()
            val quoteLines = mutableListOf<String>()
            while (i < lines.size) {
                val qm = BLOCKQUOTE_REGEX.matchEntire(lines[i]) ?: break
                quoteLines.add(qm.groupValues[1])
                i++
            }
            val innerBlocks = parseMarkdownBlocks(quoteLines.joinToString("\n"))
            if (innerBlocks.isNotEmpty()) {
                blocks.add(MarkdownBlock.Blockquote(innerBlocks))
            }
            continue
        }

        val bulletMatch = BULLET_REGEX.matchEntire(rawLine)
        if (bulletMatch != null) {
            flushParagraph()
            val indentLevel = indentLevelOf(bulletMatch.groupValues[1])
            val itemLines = mutableListOf(bulletMatch.groupValues[3])
            i++
            while (i < lines.size && isIndentedContinuation(lines[i])) {
                itemLines.add(lines[i])
                i++
            }
            blocks.add(MarkdownBlock.BulletItem(joinLinesWithHardBreaks(itemLines), indentLevel))
            continue
        }

        val orderedMatch = ORDERED_REGEX.matchEntire(rawLine)
        if (orderedMatch != null) {
            flushParagraph()
            val indentLevel = indentLevelOf(orderedMatch.groupValues[1])
            val number = orderedMatch.groupValues[2]
            val itemLines = mutableListOf(orderedMatch.groupValues[3])
            i++
            while (i < lines.size && isIndentedContinuation(lines[i])) {
                itemLines.add(lines[i])
                i++
            }
            blocks.add(MarkdownBlock.OrderedItem(number, joinLinesWithHardBreaks(itemLines), indentLevel))
            continue
        }

        paragraphLines.add(rawLine)
        i++
    }
    flushParagraph()
    return blocks
}

private data class FenceOpen(
    val indentWidth: Int,
    val char: Char,
    val length: Int,
    val language: String?,
)

private fun matchFenceOpen(line: String): FenceOpen? {
    val match = FENCE_OPEN_REGEX.matchEntire(line) ?: return null
    val indent = indentWidthOf(match.groupValues[1])
    val fence = match.groupValues[2]
    val info = match.groupValues[3].trim()
    // CommonMark: backtick fence info strings cannot contain backticks.
    if (fence[0] == '`' && info.contains('`')) return null
    val language = info.substringBefore(' ').substringBefore('\t').takeIf { it.isNotEmpty() }
    return FenceOpen(indent, fence[0], fence.length, language)
}

private fun isFenceClose(line: String, fenceChar: Char, minLength: Int): Boolean {
    val trimmed = line.trim()
    return trimmed.length >= minLength && trimmed.all { it == fenceChar }
}

private fun stripUpToIndent(line: String, maxSpaces: Int): String {
    if (maxSpaces <= 0) return line
    var removed = 0
    var idx = 0
    while (idx < line.length && removed < maxSpaces) {
        when (line[idx]) {
            ' ' -> {
                removed += 1
                idx++
            }
            '\t' -> {
                removed += 2
                idx++
            }
            else -> break
        }
    }
    return line.substring(idx)
}

private fun indentWidthOf(whitespace: String): Int {
    var width = 0
    for (ch in whitespace) {
        when (ch) {
            ' ' -> width += 1
            '\t' -> width += 2
        }
    }
    return width
}

private fun indentLevelOf(whitespace: String): Int =
    (indentWidthOf(whitespace) / 2).coerceAtMost(MAX_INDENT_LEVEL)

private fun isIndentedContinuation(line: String): Boolean {
    if (line.isBlank()) return false
    if (!line.startsWith(' ') && !line.startsWith('\t')) return false
    if (matchFenceOpen(line) != null) return false
    if (HEADING_REGEX.matches(line)) return false
    if (RULE_REGEX.matches(line)) return false
    if (BLOCKQUOTE_REGEX.matches(line)) return false
    if (BULLET_REGEX.matches(line)) return false
    if (ORDERED_REGEX.matches(line)) return false
    return true
}

private fun stripTrailingHashes(raw: String): String {
    val trimmed = raw.trimEnd()
    var end = trimmed.length
    while (end > 0 && trimmed[end - 1] == '#') {
        end--
    }
    return when {
        end == 0 -> ""
        end < trimmed.length && trimmed[end - 1].isWhitespace() -> trimmed.substring(0, end).trimEnd()
        else -> trimmed
    }
}

private fun joinLinesWithHardBreaks(lines: List<String>): String {
    if (lines.isEmpty()) return ""
    val sb = StringBuilder()
    for (idx in lines.indices) {
        val trimmedStart = lines[idx].trimStart()
        val isLast = idx == lines.lastIndex
        when {
            isLast -> sb.append(trimmedStart.trimEnd())
            trimmedStart.endsWith("  ") -> {
                sb.append(trimmedStart.trimEnd())
                sb.append('\n')
            }
            trimmedStart.endsWith("\\") && !trimmedStart.endsWith("\\\\") -> {
                sb.append(trimmedStart.dropLast(1).trimEnd())
                sb.append('\n')
            }
            else -> {
                sb.append(trimmedStart.trimEnd())
                sb.append(' ')
            }
        }
    }
    return sb.toString()
}

/** Returns true only for well-formed `http://` or `https://` URLs with a non-empty host portion. */
internal fun isSafeHttpUrl(url: String): Boolean {
    val trimmed = url.trim()
    if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.isISOControl() }) return false
    val lower = trimmed.lowercase()
    val afterScheme = when {
        lower.startsWith("https://") -> trimmed.substring(8)
        lower.startsWith("http://") -> trimmed.substring(7)
        else -> return false
    }
    return afterScheme.isNotEmpty() && !afterScheme.startsWith('/')
}

/**
 * Recursively parses inline Markdown spans into an [AnnotatedString]:
 * - backslash escapes (`\*`, `\_`, `` \` ``, `\[`, `\]`, `\\`, ...)
 * - single- and multi-backtick inline code spans
 * - `[label](url)` links with recursive formatting inside `label` and safe `http://`/`https://`
 *   [LinkAnnotation.Clickable] handling
 * - `***bold italic***` / `___bold italic___`
 * - `**bold**` / `__bold__`
 * - `*italic*` / `_italic_` (with intraword underscore guard)
 * - `~~strikethrough~~`
 */
internal fun renderInlineMarkdown(
    text: String,
    codeBackground: Color,
    linkColor: Color = Color(0xFF1A73E8),
    onLinkClick: ((String) -> Unit)? = null,
): AnnotatedString = buildAnnotatedString {
    appendInlineMarkdown(
        text = text,
        codeBackground = codeBackground,
        linkColor = linkColor,
        onLinkClick = onLinkClick,
        allowLinks = true,
    )
}

private fun AnnotatedString.Builder.appendInlineMarkdown(
    text: String,
    codeBackground: Color,
    linkColor: Color,
    onLinkClick: ((String) -> Unit)?,
    allowLinks: Boolean,
) {
    var i = 0
    while (i < text.length) {
        val ch = text[i]

        // 1. Backslash escape of ASCII punctuation.
        if (ch == '\\' && i + 1 < text.length && text[i + 1] in ASCII_PUNCTUATION) {
            append(text[i + 1])
            i += 2
            continue
        }

        // 2. Single- and multi-backtick inline code span (CommonMark matching).
        if (ch == '`') {
            val tickCount = countRun(text, i, '`')
            val closeStart = findMatchingBackticks(text, i + tickCount, tickCount)
            if (closeStart != -1) {
                val rawCode = text.substring(i + tickCount, closeStart).replace('\n', ' ')
                val code = if (
                    rawCode.length >= 2 &&
                    rawCode.startsWith(' ') &&
                    rawCode.endsWith(' ') &&
                    rawCode.any { it != ' ' }
                ) {
                    rawCode.substring(1, rawCode.length - 1)
                } else {
                    rawCode
                }
                withStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        background = codeBackground,
                        fontSize = 0.92.em,
                    ),
                ) {
                    append(code)
                }
                i = closeStart + tickCount
            } else {
                append(text.substring(i, i + tickCount))
                i += tickCount
            }
            continue
        }

        // 3. Markdown links [label](url) with recursive inline formatting in label.
        if (allowLinks && ch == '[') {
            val link = parseLinkAt(text, i)
            if (link != null) {
                val trimmedUrl = link.url.trim()
                if (isSafeHttpUrl(trimmedUrl)) {
                    val annotation = LinkAnnotation.Clickable(
                        tag = trimmedUrl,
                        styles = TextLinkStyles(
                            style = SpanStyle(
                                color = linkColor,
                                textDecoration = TextDecoration.Underline,
                            ),
                        ),
                        linkInteractionListener = { onLinkClick?.invoke(trimmedUrl) },
                    )
                    withLink(annotation) {
                        appendInlineMarkdown(
                            text = link.label,
                            codeBackground = codeBackground,
                            linkColor = linkColor,
                            onLinkClick = onLinkClick,
                            allowLinks = false,
                        )
                    }
                } else {
                    // Non-http(s) / relative / malformed URL: render label safely as styled non-clickable text.
                    withStyle(SpanStyle(color = linkColor)) {
                        appendInlineMarkdown(
                            text = link.label,
                            codeBackground = codeBackground,
                            linkColor = linkColor,
                            onLinkClick = onLinkClick,
                            allowLinks = false,
                        )
                    }
                }
                i = link.endIndex
                continue
            }
        }

        // 4. Bold + italic: ***...*** or ___...___
        if (text.startsWith("***", i) || text.startsWith("___", i)) {
            val marker = text.substring(i, i + 3)
            val isUnderscore = marker[0] == '_'
            if (canOpenDelimiter(text, i, 3, isUnderscore)) {
                val close = findClosingDelimiter(text, i + 3, marker, isUnderscore)
                if (close != -1) {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic)) {
                        appendInlineMarkdown(
                            text = text.substring(i + 3, close),
                            codeBackground = codeBackground,
                            linkColor = linkColor,
                            onLinkClick = onLinkClick,
                            allowLinks = allowLinks,
                        )
                    }
                    i = close + 3
                    continue
                }
            }
        }

        // 5. Bold: **...** or __...__
        if (text.startsWith("**", i) || text.startsWith("__", i)) {
            val marker = text.substring(i, i + 2)
            val isUnderscore = marker[0] == '_'
            if (canOpenDelimiter(text, i, 2, isUnderscore)) {
                val close = findClosingDelimiter(text, i + 2, marker, isUnderscore)
                if (close != -1) {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                        appendInlineMarkdown(
                            text = text.substring(i + 2, close),
                            codeBackground = codeBackground,
                            linkColor = linkColor,
                            onLinkClick = onLinkClick,
                            allowLinks = allowLinks,
                        )
                    }
                    i = close + 2
                    continue
                }
            }
            // Unmatched ** or __: emit literally so it cannot turn into spurious empty italics.
            append(marker)
            i += 2
            continue
        }

        // 6. Strikethrough: ~~...~~
        if (text.startsWith("~~", i)) {
            if (canOpenDelimiter(text, i, 2, isUnderscore = false)) {
                val close = findClosingDelimiter(text, i + 2, "~~", isUnderscore = false)
                if (close != -1) {
                    withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                        appendInlineMarkdown(
                            text = text.substring(i + 2, close),
                            codeBackground = codeBackground,
                            linkColor = linkColor,
                            onLinkClick = onLinkClick,
                            allowLinks = allowLinks,
                        )
                    }
                    i = close + 2
                    continue
                }
            }
            append("~~")
            i += 2
            continue
        }

        // 7. Italic: *...* or _..._
        if (ch == '*' || ch == '_') {
            val marker = ch.toString()
            val isUnderscore = ch == '_'
            if (canOpenDelimiter(text, i, 1, isUnderscore)) {
                val close = findClosingDelimiter(text, i + 1, marker, isUnderscore)
                if (close != -1) {
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                        appendInlineMarkdown(
                            text = text.substring(i + 1, close),
                            codeBackground = codeBackground,
                            linkColor = linkColor,
                            onLinkClick = onLinkClick,
                            allowLinks = allowLinks,
                        )
                    }
                    i = close + 1
                    continue
                }
            }
        }

        append(ch)
        i++
    }
}

private data class ParsedLink(
    val label: String,
    val url: String,
    val endIndex: Int,
)

private fun parseLinkAt(text: String, start: Int): ParsedLink? {
    if (start >= text.length || text[start] != '[') return null
    var i = start + 1
    var bracketDepth = 0
    var closeBracket = -1
    while (i < text.length) {
        when (text[i]) {
            '\\' -> i += if (i + 1 < text.length) 2 else 1
            '`' -> {
                val run = countRun(text, i, '`')
                val closeTicks = findMatchingBackticks(text, i + run, run)
                i = if (closeTicks != -1) closeTicks + run else i + run
            }
            '[' -> {
                bracketDepth++
                i++
            }
            ']' -> {
                if (bracketDepth == 0) {
                    closeBracket = i
                    break
                }
                bracketDepth--
                i++
            }
            else -> i++
        }
    }
    if (closeBracket == -1 || closeBracket + 1 >= text.length || text[closeBracket + 1] != '(') {
        return null
    }

    var pos = closeBracket + 2
    while (pos < text.length && (text[pos] == ' ' || text[pos] == '\t')) pos++
    if (pos >= text.length) return null

    val urlBuilder = StringBuilder()
    if (text[pos] == '<') {
        pos++
        var closedAngle = false
        while (pos < text.length) {
            val c = text[pos]
            if (c == '\n') return null
            if (c == '\\' && pos + 1 < text.length && text[pos + 1] in ASCII_PUNCTUATION) {
                urlBuilder.append(text[pos + 1])
                pos += 2
            } else if (c == '>') {
                pos++
                closedAngle = true
                break
            } else {
                urlBuilder.append(c)
                pos++
            }
        }
        if (!closedAngle) return null
    } else {
        var parenDepth = 0
        while (pos < text.length) {
            val c = text[pos]
            when {
                c == '\\' && pos + 1 < text.length && text[pos + 1] in ASCII_PUNCTUATION -> {
                    urlBuilder.append(text[pos + 1])
                    pos += 2
                }
                c == '(' -> {
                    parenDepth++
                    urlBuilder.append(c)
                    pos++
                }
                c == ')' -> {
                    if (parenDepth == 0) break
                    parenDepth--
                    urlBuilder.append(c)
                    pos++
                }
                c.isWhitespace() -> break
                else -> {
                    urlBuilder.append(c)
                    pos++
                }
            }
        }
        if (parenDepth != 0) return null
    }

    while (pos < text.length && text[pos].isWhitespace()) pos++
    if (pos < text.length && (text[pos] == '"' || text[pos] == '\'' || text[pos] == '(')) {
        val closeQuote = if (text[pos] == '(') ')' else text[pos]
        pos++
        var closedTitle = false
        while (pos < text.length) {
            val c = text[pos]
            if (c == '\\' && pos + 1 < text.length && text[pos + 1] in ASCII_PUNCTUATION) {
                pos += 2
            } else if (c == closeQuote) {
                pos++
                closedTitle = true
                break
            } else {
                pos++
            }
        }
        if (!closedTitle) return null
        while (pos < text.length && text[pos].isWhitespace()) pos++
    }

    if (pos >= text.length || text[pos] != ')') return null
    val label = text.substring(start + 1, closeBracket)
    return ParsedLink(label = label, url = urlBuilder.toString(), endIndex = pos + 1)
}

private fun countRun(text: String, start: Int, ch: Char): Int {
    var i = start
    while (i < text.length && text[i] == ch) i++
    return i - start
}

private fun findMatchingBackticks(text: String, fromIndex: Int, tickCount: Int): Int {
    var i = fromIndex
    while (i < text.length) {
        if (text[i] == '`') {
            val run = countRun(text, i, '`')
            if (run == tickCount) return i
            i += run
        } else {
            i++
        }
    }
    return -1
}

private fun canOpenDelimiter(text: String, start: Int, len: Int, isUnderscore: Boolean): Boolean {
    if (start + len >= text.length) return false
    if (text[start + len].isWhitespace()) return false
    if (isUnderscore && start > 0 && text[start - 1].isLetterOrDigit()) return false
    return true
}

private fun canCloseDelimiter(text: String, closeStart: Int, len: Int, isUnderscore: Boolean): Boolean {
    if (closeStart <= 0) return false
    if (text[closeStart - 1].isWhitespace()) return false
    val after = closeStart + len
    if (isUnderscore && after < text.length && text[after].isLetterOrDigit()) return false
    return true
}

private fun findClosingDelimiter(
    text: String,
    fromIndex: Int,
    marker: String,
    isUnderscore: Boolean,
): Int {
    val len = marker.length
    val markerChar = marker[0]
    var i = fromIndex
    while (i <= text.length - len) {
        val c = text[i]
        when {
            c == '\\' && i + 1 < text.length && text[i + 1] in ASCII_PUNCTUATION -> {
                i += 2
            }
            c == '`' -> {
                val run = countRun(text, i, '`')
                val closeTicks = findMatchingBackticks(text, i + run, run)
                i = if (closeTicks != -1) closeTicks + run else i + run
            }
            c == '[' -> {
                val link = parseLinkAt(text, i)
                i = link?.endIndex ?: (i + 1)
            }
            c == markerChar -> {
                val run = countRun(text, i, markerChar)
                if (len == 1 && run >= 2) {
                    // For single-char * or _, skip a double delimiter run so **bold** inside *italic*
                    // doesn't prematurely close the outer italic; if run is odd (e.g. ***), the last
                    // char of the run closes the single-char emphasis.
                    if (run % 2 == 1) {
                        val candidate = i + run - 1
                        if (candidate > fromIndex && canCloseDelimiter(text, candidate, 1, isUnderscore)) {
                            return candidate
                        }
                    }
                    i += run
                } else if (run >= len) {
                    // Match the trailing `len` characters of the run so `**bold *italic***` leaves
                    // the inner `*` for italic and closes `**` cleanly.
                    val candidate = i + run - len
                    if (candidate > fromIndex && canCloseDelimiter(text, candidate, len, isUnderscore)) {
                        return candidate
                    }
                    i += run
                } else {
                    i += run
                }
            }
            else -> i++
        }
    }
    return -1
}

/** Renders Markdown blocks using Material 3 typography, lists, code surfaces, blockquotes, and links. */
@Composable
internal fun MarkdownContent(
    markdown: String,
    modifier: Modifier = Modifier,
    onLinkClick: ((String) -> Unit)? = null,
) {
    val uriHandler = LocalUriHandler.current
    val safeOpenLink: (String) -> Unit = remember(uriHandler, onLinkClick) {
        onLinkClick ?: { url: String ->
            runCatching { uriHandler.openUri(url) }
            Unit
        }
    }
    val blocks = remember(markdown) { parseMarkdownBlocks(markdown) }
    val codeBackground = MaterialTheme.colorScheme.surfaceVariant
    val linkColor = MaterialTheme.colorScheme.primary

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        MarkdownBlocks(
            blocks = blocks,
            codeBackground = codeBackground,
            linkColor = linkColor,
            onLinkClick = safeOpenLink,
        )
    }
}

@Composable
private fun MarkdownBlocks(
    blocks: List<MarkdownBlock>,
    codeBackground: Color,
    linkColor: Color,
    onLinkClick: (String) -> Unit,
) {
    val accentColor = MaterialTheme.colorScheme.outlineVariant
    blocks.forEachIndexed { index, block ->
        when (block) {
            is MarkdownBlock.Heading -> {
                val (style, color, topPadding) = when (block.level) {
                    1 -> Triple(
                        MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        MaterialTheme.colorScheme.onSurface,
                        if (index == 0) 2.dp else 8.dp,
                    )
                    2 -> Triple(
                        MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        MaterialTheme.colorScheme.onSurface,
                        if (index == 0) 2.dp else 8.dp,
                    )
                    else -> Triple(
                        MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        MaterialTheme.colorScheme.onSurfaceVariant,
                        if (index == 0) 2.dp else 6.dp,
                    )
                }
                Text(
                    text = renderInlineMarkdown(block.text, codeBackground, linkColor, onLinkClick),
                    style = style,
                    color = color,
                    modifier = Modifier.padding(top = topPadding),
                )
            }
            is MarkdownBlock.BulletItem -> {
                val bullet = when (block.indentLevel % 3) {
                    0 -> "•"
                    1 -> "◦"
                    else -> "▪"
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(start = (4 + block.indentLevel * 14).dp),
                ) {
                    Text(text = bullet, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = renderInlineMarkdown(block.text, codeBackground, linkColor, onLinkClick),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            is MarkdownBlock.OrderedItem -> {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(start = (4 + block.indentLevel * 14).dp),
                ) {
                    Text(text = "${block.number}.", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = renderInlineMarkdown(block.text, codeBackground, linkColor, onLinkClick),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            is MarkdownBlock.CodeBlock -> {
                Surface(
                    color = codeBackground,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                ) {
                    Text(
                        text = block.code,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier
                            .horizontalScroll(rememberScrollState())
                            .padding(10.dp),
                    )
                }
            }
            is MarkdownBlock.Blockquote -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp)
                        .drawBehind {
                            val barWidth = 3.dp.toPx()
                            drawRoundRect(
                                color = accentColor,
                                topLeft = Offset.Zero,
                                size = Size(barWidth, size.height),
                                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
                            )
                        }
                        .padding(start = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    MarkdownBlocks(
                        blocks = block.blocks,
                        codeBackground = codeBackground,
                        linkColor = linkColor,
                        onLinkClick = onLinkClick,
                    )
                }
            }
            is MarkdownBlock.Paragraph -> {
                Text(
                    text = renderInlineMarkdown(block.text, codeBackground, linkColor, onLinkClick),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            MarkdownBlock.Rule -> {
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            }
        }
    }
}
