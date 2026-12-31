package eu.wohlben.qits.landing.terminal

/** Visual text attributes parsed from ANSI SGR (`CSI ... m`) sequences. */
data class TerminalStyle(
    val fg: Int? = null,
    val bg: Int? = null,
    val bold: Boolean = false,
    val dim: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val reverse: Boolean = false,
) {
    companion object {
        val DEFAULT = TerminalStyle()
    }
}

/** One contiguous run of text sharing the same [TerminalStyle]. */
data class TerminalSpan(
    val text: String,
    val style: TerminalStyle = TerminalStyle.DEFAULT,
)

/** One immutable rendered terminal line ready for Compose `AnnotatedString` mapping. */
data class TerminalLine(
    val spans: List<TerminalSpan>,
) {
    val plainText: String
        get() = if (spans.isEmpty()) "" else buildString {
            for (span in spans) append(span.text)
        }
}

/** Standard ANSI 16-color, 256-color, and 24-bit RGB color palette tuned for dark terminals. */
object AnsiColors {
    const val DEFAULT_BG: Int = 0xFF111318.toInt()
    const val DEFAULT_FG: Int = 0xFFE6E8EE.toInt()

    val STANDARD_16: IntArray = intArrayOf(
        // Standard 0..7
        0xFF282C34.toInt(), // 0 Black
        0xFFE06C75.toInt(), // 1 Red
        0xFF98C379.toInt(), // 2 Green
        0xFFE5C07B.toInt(), // 3 Yellow
        0xFF61AFEF.toInt(), // 4 Blue
        0xFFC678DD.toInt(), // 5 Magenta
        0xFF56B6C2.toInt(), // 6 Cyan
        0xFFD0D5DD.toInt(), // 7 White
        // Bright 8..15
        0xFF6B7280.toInt(), // 8 Bright Black (Gray)
        0xFFFF6B6B.toInt(), // 9 Bright Red
        0xFF69DB7C.toInt(), // 10 Bright Green
        0xFFFFD43B.toInt(), // 11 Bright Yellow
        0xFF74C0FC.toInt(), // 12 Bright Blue
        0xFFE599F7.toInt(), // 13 Bright Magenta
        0xFF66D9E8.toInt(), // 14 Bright Cyan
        0xFFFFFFFF.toInt(), // 15 Bright White
    )

    private val CUBE_LEVELS = intArrayOf(0, 95, 135, 175, 215, 255)

    fun color256(index: Int): Int {
        val n = index.coerceIn(0, 255)
        return when {
            n < 16 -> STANDARD_16[n]
            n < 232 -> {
                val idx = n - 16
                val r = CUBE_LEVELS[idx / 36]
                val g = CUBE_LEVELS[(idx / 6) % 6]
                val b = CUBE_LEVELS[idx % 6]
                rgb(r, g, b)
            }
            else -> {
                val v = 8 + (n - 232) * 10
                rgb(v, v, v)
            }
        }
    }

    fun rgb(r: Int, g: Int, b: Int): Int {
        val cr = r.coerceIn(0, 255)
        val cg = g.coerceIn(0, 255)
        val cb = b.coerceIn(0, 255)
        return (0xFF shl 24) or (cr shl 16) or (cg shl 8) or cb
    }
}

/**
 * Pure-Kotlin incremental ANSI/VT terminal parser and bounded scrollback buffer (qits-6085).
 *
 * Handles escape sequences arbitrarily split across WebSocket text frames, SGR styling (standard,
 * bright, 256-color, 24-bit RGB, bold/dim/italic/underline/reverse/reset), carriage-return
 * overwrites, backspace/tabs, `CSI K`/`CSI J` erases, cursor movement within a bounded viewport,
 * alternate screen (`?1049h`/`?1049l`), and OSC/DCS/2-byte ESC consumption without leaking raw
 * escape sequences.
 */
class AnsiTerminalBuffer(
    val maxScrollbackLines: Int = DEFAULT_MAX_SCROLLBACK,
    val maxLineLength: Int = DEFAULT_MAX_LINE_LENGTH,
    virtualRows: Int = DEFAULT_VIRTUAL_ROWS,
) {
    val virtualRows: Int = virtualRows.coerceIn(1, maxScrollbackLines.coerceAtLeast(1))

    private data class Cell(val codePoint: Int, val style: TerminalStyle)

    private enum class ParseState {
        GROUND,
        ESC,
        ESC_INTERMEDIATE,
        CSI,
        OSC,
        OSC_ESC,
        STRING_SEQ,
        STRING_SEQ_ESC,
    }

    private var parseState = ParseState.GROUND
    private val csiBuffer = StringBuilder(32)
    private var pendingHighSurrogate: Char = '\u0000'

    private val scrollback = ArrayDeque<TerminalLine>()
    private var primaryViewport = newViewport()
    private var primaryRow = 0
    private var primaryCol = 0
    private var primaryStyle = TerminalStyle.DEFAULT
    private var savedPrimaryRow = 0
    private var savedPrimaryCol = 0

    private var altViewport = newViewport()
    private var altRow = 0
    private var altCol = 0
    private var altStyle = TerminalStyle.DEFAULT
    private var savedAltRow = 0
    private var savedAltCol = 0

    private var inAltScreen = false

    private val viewport: MutableList<MutableList<Cell>>
        get() = if (inAltScreen) altViewport else primaryViewport

    private var cursorRow: Int
        get() = if (inAltScreen) altRow else primaryRow
        set(value) {
            val clamped = value.coerceIn(0, virtualRows - 1)
            if (inAltScreen) altRow = clamped else primaryRow = clamped
        }

    private var cursorCol: Int
        get() = if (inAltScreen) altCol else primaryCol
        set(value) {
            val clamped = value.coerceIn(0, maxLineLength)
            if (inAltScreen) altCol = clamped else primaryCol = clamped
        }

    private var currentStyle: TerminalStyle
        get() = if (inAltScreen) altStyle else primaryStyle
        set(value) {
            if (inAltScreen) altStyle = value else primaryStyle = value
        }

    /** Clears scrollback, primary/alternate viewports, style, and parser state for a fresh replay. */
    fun reset() {
        parseState = ParseState.GROUND
        csiBuffer.setLength(0)
        pendingHighSurrogate = '\u0000'
        scrollback.clear()
        primaryViewport = newViewport()
        primaryRow = 0
        primaryCol = 0
        primaryStyle = TerminalStyle.DEFAULT
        savedPrimaryRow = 0
        savedPrimaryCol = 0
        altViewport = newViewport()
        altRow = 0
        altCol = 0
        altStyle = TerminalStyle.DEFAULT
        savedAltRow = 0
        savedAltCol = 0
        inAltScreen = false
    }

    /** Incrementally parses [text] (may split escape sequences across calls). */
    fun feed(text: String) {
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (pendingHighSurrogate != '\u0000') {
                val high = pendingHighSurrogate
                pendingHighSurrogate = '\u0000'
                if (Character.isLowSurrogate(ch)) {
                    processCodePoint(Character.toCodePoint(high, ch))
                    i++
                    continue
                } else {
                    processCodePoint(high.code)
                }
            }
            if (Character.isHighSurrogate(ch)) {
                if (i + 1 < text.length && Character.isLowSurrogate(text[i + 1])) {
                    processCodePoint(Character.toCodePoint(ch, text[i + 1]))
                    i += 2
                    continue
                } else {
                    pendingHighSurrogate = ch
                    i++
                    continue
                }
            }
            processCodePoint(ch.code)
            i++
        }
    }

    /** Returns an immutable list of styled lines, trimming trailing blank viewport rows. */
    fun snapshot(): List<TerminalLine> {
        val active = viewport
        var lastNonBlank = -1
        for (idx in active.lastIndex downTo 0) {
            if (active[idx].isNotEmpty()) {
                lastNonBlank = idx
                break
            }
        }

        if (inAltScreen) {
            if (lastNonBlank < 0) return emptyList()
            val out = ArrayList<TerminalLine>(lastNonBlank + 1)
            for (idx in 0..lastNonBlank) {
                out += freezeRow(active[idx])
            }
            return out
        }

        val viewportCount = if (lastNonBlank >= 0) lastNonBlank + 1 else 0
        val total = scrollback.size + viewportCount
        if (total == 0) return emptyList()

        val drop = (total - maxScrollbackLines).coerceAtLeast(0)
        val out = ArrayList<TerminalLine>(total - drop)
        var skipped = 0
        for (line in scrollback) {
            if (skipped < drop) {
                skipped++
            } else {
                out += line
            }
        }
        for (idx in 0 until viewportCount) {
            if (skipped < drop) {
                skipped++
            } else {
                out += freezeRow(active[idx])
            }
        }
        return out
    }

    private fun processCodePoint(cp: Int) {
        when (parseState) {
            ParseState.GROUND -> processGround(cp)
            ParseState.ESC -> processEsc(cp)
            ParseState.ESC_INTERMEDIATE -> {
                when (cp) {
                    0x1B -> parseState = ParseState.ESC
                    in 0x20..0x2F -> Unit // keep consuming intermediate bytes
                    in 0x30..0x7E -> parseState = ParseState.GROUND // final byte consumed
                    else -> parseState = ParseState.GROUND
                }
            }

            ParseState.CSI -> processCsi(cp)
            ParseState.OSC -> {
                when (cp) {
                    0x07 -> parseState = ParseState.GROUND // BEL terminates OSC
                    0x1B -> parseState = ParseState.OSC_ESC
                    else -> Unit // discard OSC payload in O(1) memory
                }
            }

            ParseState.OSC_ESC -> {
                when (cp) {
                    '\\'.code -> parseState = ParseState.GROUND // ST (ESC \) terminates OSC
                    0x1B -> Unit // remain in OSC_ESC
                    else -> {
                        // Malformed OSC followed by another ESC sequence: dispatch the new ESC.
                        parseState = ParseState.ESC
                        processEsc(cp)
                    }
                }
            }

            ParseState.STRING_SEQ -> {
                when (cp) {
                    0x07 -> parseState = ParseState.GROUND
                    0x1B -> parseState = ParseState.STRING_SEQ_ESC
                    else -> Unit // discard DCS/APC/PM/SOS payload in O(1) memory
                }
            }

            ParseState.STRING_SEQ_ESC -> {
                when (cp) {
                    '\\'.code -> parseState = ParseState.GROUND
                    0x1B -> Unit
                    else -> {
                        parseState = ParseState.ESC
                        processEsc(cp)
                    }
                }
            }
        }
    }

    private fun processGround(cp: Int) {
        when (cp) {
            0x1B -> parseState = ParseState.ESC
            '\n'.code -> lineFeed()
            '\r'.code -> cursorCol = 0
            '\b'.code -> cursorCol = (cursorCol - 1).coerceAtLeast(0)
            '\t'.code -> {
                val nextTabStop = (((cursorCol / TAB_WIDTH) + 1) * TAB_WIDTH).coerceAtMost(maxLineLength)
                cursorCol = nextTabStop
            }
            in 0x00..0x1F, 0x7F -> Unit // ignore other C0/DEL control bytes cleanly
            else -> putChar(cp)
        }
    }

    private fun processEsc(cp: Int) {
        when (cp) {
            '['.code -> {
                csiBuffer.setLength(0)
                parseState = ParseState.CSI
            }
            ']'.code -> parseState = ParseState.OSC
            'P'.code, '_'.code, '^'.code, 'X'.code -> parseState = ParseState.STRING_SEQ
            in 0x20..0x2F -> parseState = ParseState.ESC_INTERMEDIATE
            '7'.code -> {
                saveCursor()
                parseState = ParseState.GROUND
            }
            '8'.code -> {
                restoreCursor()
                parseState = ParseState.GROUND
            }
            'M'.code -> {
                // Reverse index: move cursor up one row.
                cursorRow = (cursorRow - 1).coerceAtLeast(0)
                parseState = ParseState.GROUND
            }
            'c'.code -> {
                // Full terminal reset (RIS).
                reset()
            }
            0x1B -> Unit // stay in ESC
            in 0x30..0x7E -> parseState = ParseState.GROUND // consume other 2-byte ESC sequences
            else -> parseState = ParseState.GROUND
        }
    }

    private fun processCsi(cp: Int) {
        when (cp) {
            0x1B -> {
                csiBuffer.setLength(0)
                parseState = ParseState.ESC
            }
            in 0x20..0x3F -> {
                if (csiBuffer.length < MAX_CSI_LENGTH) {
                    csiBuffer.append(cp.toChar())
                }
            }
            in 0x40..0x7E -> {
                val params = csiBuffer.toString()
                csiBuffer.setLength(0)
                parseState = ParseState.GROUND
                dispatchCsi(params, cp.toChar())
            }
            '\n'.code -> lineFeed()
            '\r'.code -> cursorCol = 0
            '\b'.code -> cursorCol = (cursorCol - 1).coerceAtLeast(0)
            in 0x00..0x1F, 0x7F -> Unit
            else -> {
                csiBuffer.setLength(0)
                parseState = ParseState.GROUND
            }
        }
    }

    private fun dispatchCsi(rawParams: String, finalByte: Char) {
        if (rawParams.startsWith('?')) {
            handlePrivateMode(rawParams.substring(1), finalByte)
            return
        }
        if (rawParams.isNotEmpty() && rawParams[0] in charArrayOf('>', '<', '=')) {
            // Secondary DA / kitty keyboard / private extensions: consume silently.
            return
        }
        when (finalByte) {
            'm' -> applySgr(rawParams)
            'K' -> eraseInLine(firstParam(rawParams, default = 0))
            'J' -> eraseInDisplay(firstParam(rawParams, default = 0))
            'H', 'f' -> {
                val (row, col) = twoParams(rawParams, default1 = 1, default2 = 1)
                cursorRow = (row - 1).coerceIn(0, virtualRows - 1)
                cursorCol = (col - 1).coerceIn(0, maxLineLength - 1)
            }
            'A' -> {
                val n = firstParam(rawParams, default = 1).coerceAtLeast(1)
                cursorRow = (cursorRow - n).coerceAtLeast(0)
            }
            'B' -> {
                val n = firstParam(rawParams, default = 1).coerceAtLeast(1)
                cursorRow = (cursorRow + n).coerceAtMost(virtualRows - 1)
            }
            'C' -> {
                val n = firstParam(rawParams, default = 1).coerceAtLeast(1)
                cursorCol = (cursorCol + n).coerceAtMost(maxLineLength - 1)
            }
            'D' -> {
                val n = firstParam(rawParams, default = 1).coerceAtLeast(1)
                cursorCol = (cursorCol - n).coerceAtLeast(0)
            }
            'E' -> {
                val n = firstParam(rawParams, default = 1).coerceAtLeast(1)
                cursorRow = (cursorRow + n).coerceAtMost(virtualRows - 1)
                cursorCol = 0
            }
            'F' -> {
                val n = firstParam(rawParams, default = 1).coerceAtLeast(1)
                cursorRow = (cursorRow - n).coerceAtLeast(0)
                cursorCol = 0
            }
            'G' -> {
                val col = firstParam(rawParams, default = 1).coerceAtLeast(1)
                cursorCol = (col - 1).coerceIn(0, maxLineLength - 1)
            }
            'd' -> {
                val row = firstParam(rawParams, default = 1).coerceAtLeast(1)
                cursorRow = (row - 1).coerceIn(0, virtualRows - 1)
            }
            's' -> saveCursor()
            'u' -> restoreCursor()
            else -> Unit // consume unknown CSI sequences without printing raw escape text
        }
    }

    private fun handlePrivateMode(modesRaw: String, finalByte: Char) {
        if (finalByte != 'h' && finalByte != 'l') return
        val enable = finalByte == 'h'
        for (part in modesRaw.split(';')) {
            when (part.trim()) {
                "1049", "1047", "47" -> {
                    if (enable) {
                        enterAltScreen(savePrimary = part.trim() == "1049")
                    } else {
                        leaveAltScreen(restorePrimary = part.trim() == "1049")
                    }
                }
                // ?25h/l (cursor visibility), ?2004h/l (bracketed paste), ?2026h/l (sync output), etc.: ignored cleanly.
                else -> Unit
            }
        }
    }

    private fun enterAltScreen(savePrimary: Boolean) {
        if (inAltScreen) return
        if (savePrimary) {
            savedPrimaryRow = primaryRow
            savedPrimaryCol = primaryCol
        }
        inAltScreen = true
        altViewport = newViewport()
        altRow = 0
        altCol = 0
        altStyle = TerminalStyle.DEFAULT
    }

    private fun leaveAltScreen(restorePrimary: Boolean) {
        if (!inAltScreen) return
        inAltScreen = false
        if (restorePrimary) {
            primaryRow = savedPrimaryRow.coerceIn(0, virtualRows - 1)
            primaryCol = savedPrimaryCol.coerceIn(0, maxLineLength)
        }
    }

    private fun saveCursor() {
        if (inAltScreen) {
            savedAltRow = altRow
            savedAltCol = altCol
        } else {
            savedPrimaryRow = primaryRow
            savedPrimaryCol = primaryCol
        }
    }

    private fun restoreCursor() {
        if (inAltScreen) {
            altRow = savedAltRow.coerceIn(0, virtualRows - 1)
            altCol = savedAltCol.coerceIn(0, maxLineLength)
        } else {
            primaryRow = savedPrimaryRow.coerceIn(0, virtualRows - 1)
            primaryCol = savedPrimaryCol.coerceIn(0, maxLineLength)
        }
    }

    private fun applySgr(rawParams: String) {
        if (rawParams.isEmpty()) {
            currentStyle = TerminalStyle.DEFAULT
            return
        }
        val tokens = rawParams.split(';')
        var style = currentStyle
        var i = 0
        while (i < tokens.size) {
            val token = tokens[i]
            if (':' in token) {
                style = applyColonSgr(style, token)
                i++
                continue
            }
            val code = if (token.isEmpty()) 0 else token.toIntOrNull()
            if (code == null) {
                i++
                continue
            }
            when (code) {
                0 -> style = TerminalStyle.DEFAULT
                1 -> style = style.copy(bold = true)
                2 -> style = style.copy(dim = true)
                3 -> style = style.copy(italic = true)
                4 -> style = style.copy(underline = true)
                7 -> style = style.copy(reverse = true)
                22 -> style = style.copy(bold = false, dim = false)
                23 -> style = style.copy(italic = false)
                24 -> style = style.copy(underline = false)
                27 -> style = style.copy(reverse = false)
                in 30..37 -> style = style.copy(fg = AnsiColors.STANDARD_16[code - 30])
                38 -> {
                    val (color, consumed) = parseExtendedColor(tokens, i)
                    if (color != null) style = style.copy(fg = color)
                    i += consumed
                }
                39 -> style = style.copy(fg = null)
                in 40..47 -> style = style.copy(bg = AnsiColors.STANDARD_16[code - 40])
                48 -> {
                    val (color, consumed) = parseExtendedColor(tokens, i)
                    if (color != null) style = style.copy(bg = color)
                    i += consumed
                }
                49 -> style = style.copy(bg = null)
                in 90..97 -> style = style.copy(fg = AnsiColors.STANDARD_16[code - 90 + 8])
                in 100..107 -> style = style.copy(bg = AnsiColors.STANDARD_16[code - 100 + 8])
            }
            i++
        }
        currentStyle = style
    }

    private fun applyColonSgr(style: TerminalStyle, token: String): TerminalStyle {
        val parts = token.split(':')
        val base = parts.firstOrNull()?.toIntOrNull() ?: return style
        if (base != 38 && base != 48) {
            return if (base == 4) style.copy(underline = parts.getOrNull(1)?.toIntOrNull() != 0) else style
        }
        val mode = parts.getOrNull(1)?.toIntOrNull() ?: return style
        val color = when (mode) {
            5 -> parts.getOrNull(2)?.toIntOrNull()?.let(AnsiColors::color256)
            2 -> {
                // ITU T.416 allows either 38:2:r:g:b (5 parts) or 38:2:colorspace:r:g:b (6 parts).
                val offset = if (parts.size >= 6) 3 else 2
                val r = parts.getOrNull(offset)?.toIntOrNull()
                val g = parts.getOrNull(offset + 1)?.toIntOrNull()
                val b = parts.getOrNull(offset + 2)?.toIntOrNull()
                if (r != null && g != null && b != null) AnsiColors.rgb(r, g, b) else null
            }
            else -> null
        } ?: return style
        return if (base == 38) style.copy(fg = color) else style.copy(bg = color)
    }

    private fun parseExtendedColor(tokens: List<String>, index: Int): Pair<Int?, Int> {
        val mode = tokens.getOrNull(index + 1)?.toIntOrNull() ?: return null to 0
        return when (mode) {
            5 -> {
                val colorIdx = tokens.getOrNull(index + 2)?.toIntOrNull() ?: return null to 1
                AnsiColors.color256(colorIdx) to 2
            }
            2 -> {
                val r = tokens.getOrNull(index + 2)?.toIntOrNull() ?: return null to 1
                val g = tokens.getOrNull(index + 3)?.toIntOrNull() ?: return null to 2
                val b = tokens.getOrNull(index + 4)?.toIntOrNull() ?: return null to 3
                AnsiColors.rgb(r, g, b) to 4
            }
            else -> null to 0
        }
    }

    private fun eraseInLine(mode: Int) {
        val row = viewport[cursorRow]
        when (mode) {
            0 -> {
                if (cursorCol < row.size) {
                    row.subList(cursorCol, row.size).clear()
                }
            }
            1 -> {
                val end = cursorCol.coerceAtMost(row.lastIndex)
                for (c in 0..end) {
                    row[c] = BLANK_CELL
                }
            }
            2 -> row.clear()
        }
    }

    private fun eraseInDisplay(mode: Int) {
        val active = viewport
        when (mode) {
            0 -> {
                eraseInLine(0)
                for (r in (cursorRow + 1) until virtualRows) {
                    active[r].clear()
                }
            }
            1 -> {
                for (r in 0 until cursorRow) {
                    active[r].clear()
                }
                eraseInLine(1)
            }
            2 -> {
                for (r in 0 until virtualRows) {
                    active[r].clear()
                }
            }
            3 -> {
                if (!inAltScreen) {
                    scrollback.clear()
                }
                for (r in 0 until virtualRows) {
                    active[r].clear()
                }
            }
        }
    }

    private fun lineFeed() {
        cursorCol = 0
        if (cursorRow < virtualRows - 1) {
            cursorRow++
        } else {
            val active = viewport
            val evicted = active.removeAt(0)
            active.add(ArrayList())
            if (!inAltScreen) {
                scrollback.addLast(freezeRow(evicted))
                while (scrollback.size > maxScrollbackLines) {
                    scrollback.removeFirst()
                }
            }
        }
    }

    private fun putChar(cp: Int) {
        val col = cursorCol
        if (col >= maxLineLength) return
        val row = viewport[cursorRow]
        while (row.size < col) {
            row.add(BLANK_CELL)
        }
        val cell = Cell(cp, currentStyle)
        if (col < row.size) {
            row[col] = cell
        } else {
            row.add(cell)
        }
        cursorCol = col + 1
    }

    private fun freezeRow(row: List<Cell>): TerminalLine {
        if (row.isEmpty()) return TerminalLine(emptyList())
        val spans = ArrayList<TerminalSpan>()
        val text = StringBuilder(row.size)
        var style = row[0].style
        for (cell in row) {
            if (cell.style != style) {
                spans += TerminalSpan(text.toString(), style)
                text.setLength(0)
                style = cell.style
            }
            text.appendCodePoint(cell.codePoint)
        }
        if (text.isNotEmpty()) {
            spans += TerminalSpan(text.toString(), style)
        }
        return TerminalLine(spans)
    }

    private fun firstParam(raw: String, default: Int): Int {
        if (raw.isEmpty()) return default
        val first = raw.substringBefore(';')
        return if (first.isEmpty()) default else first.toIntOrNull() ?: default
    }

    private fun twoParams(raw: String, default1: Int, default2: Int): Pair<Int, Int> {
        if (raw.isEmpty()) return default1 to default2
        val parts = raw.split(';')
        val p1 = parts.getOrNull(0)?.takeIf { it.isNotEmpty() }?.toIntOrNull() ?: default1
        val p2 = parts.getOrNull(1)?.takeIf { it.isNotEmpty() }?.toIntOrNull() ?: default2
        return p1 to p2
    }

    private fun newViewport(): MutableList<MutableList<Cell>> =
        MutableList(virtualRows) { ArrayList() }

    companion object {
        const val DEFAULT_MAX_SCROLLBACK = 1_000
        const val DEFAULT_MAX_LINE_LENGTH = 512
        const val DEFAULT_VIRTUAL_ROWS = 40
        private const val TAB_WIDTH = 8
        private const val MAX_CSI_LENGTH = 256
        private val BLANK_CELL = Cell(' '.code, TerminalStyle.DEFAULT)
    }
}
