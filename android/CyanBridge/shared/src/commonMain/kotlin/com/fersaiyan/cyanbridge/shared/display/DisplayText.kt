package com.fersaiyan.cyanbridge.shared.display

/** Wrapping and pagination of plain text for a [DisplayProfile]. */
object DisplayText {
    private const val ELLIPSIS = "…"

    /**
     * Word-wraps [text] to [columns]: explicit line breaks are kept, whitespace runs collapse, empty
     * lines are dropped (the screens are a few lines tall) and words longer than a line are split.
     */
    fun wrap(text: String, columns: Int): List<String> = lines(text, columns).map { it.text }

    /** A line, and what stood between it and the next one: a break, a space, or nothing inside a split word. */
    private class Line(val text: String, val after: String)

    private fun lines(text: String, columns: Int): List<Line> {
        require(columns > 0) { "columns must be positive" }
        val lines = mutableListOf<Line>()
        text.replace("\r\n", "\n").replace('\r', '\n').split('\n').forEach { paragraph ->
            var line = StringBuilder()
            var lineWidth = 0
            fun flush(after: String) {
                if (line.isNotEmpty()) lines += Line(line.toString(), after)
                line = StringBuilder()
                lineWidth = 0
            }
            paragraph.split(' ', '\t').filter { it.isNotEmpty() }.forEach { word ->
                val wordWidth = width(word)
                val needed = if (lineWidth == 0) wordWidth else lineWidth + 1 + wordWidth
                when {
                    needed <= columns -> {
                        if (lineWidth > 0) line.append(' ')
                        line.append(word)
                        lineWidth = needed
                    }
                    wordWidth <= columns -> {
                        flush(" ")
                        line.append(word)
                        lineWidth = wordWidth
                    }
                    else -> {
                        flush(" ")
                        // Every piece but the last fills its own line; the last one stays open.
                        splitWord(word, columns).forEachIndexed { index, piece ->
                            if (index > 0) flush("")
                            line.append(piece)
                            lineWidth = width(piece)
                        }
                    }
                }
            }
            flush("\n")
        }
        return lines
    }

    /** Glasses that wrap text themselves get the paragraphs whole. */
    private fun join(lines: List<Line>, profile: DisplayProfile): String {
        if (!profile.wrapsText) return lines.joinToString("\n") { it.text }
        return lines.withIndex().joinToString("") { (index, line) -> if (index < lines.lastIndex) line.text + line.after else line.text }
    }

    /** [text] as screens of at most [DisplayProfile.lines] lines and [DisplayProfile.maxBytes] bytes. */
    fun pages(text: String, profile: DisplayProfile): List<String> {
        val pages = mutableListOf<String>()
        val page = mutableListOf<Line>()
        var pageBytes = 0
        lines(text, profile.columns).forEach { line ->
            val lineBytes = line.text.encodeToByteArray().size
            val bytesWithLine = if (page.isEmpty()) lineBytes else pageBytes + 1 + lineBytes
            if (page.isNotEmpty() && (page.size == profile.lines || bytesWithLine > profile.maxBytes)) {
                pages += join(page, profile)
                page.clear()
                pageBytes = 0
            }
            pageBytes = if (page.isEmpty()) lineBytes else pageBytes + 1 + lineBytes
            page += line
        }
        if (page.isNotEmpty()) pages += join(page, profile)
        return pages
    }

    /** The last lines of [text] that fit one screen: running captions show their end. */
    fun tail(text: String, profile: DisplayProfile): String {
        val lines = ArrayDeque<Line>()
        var bytes = 0
        for (line in lines(text, profile.columns).asReversed()) {
            bytes += line.text.encodeToByteArray().size + 1
            if (lines.size == profile.lines || (lines.isNotEmpty() && bytes - 1 > profile.maxBytes)) break
            lines.addFirst(line)
        }
        return join(lines, profile)
    }

    /** [text] cut to [maxBytes] of UTF-8 without splitting a character; a cut text ends in "…". */
    fun cutToBytes(text: String, maxBytes: Int): String {
        if (text.encodeToByteArray().size <= maxBytes) return text
        val room = maxBytes - ELLIPSIS.encodeToByteArray().size
        var bytes = 0
        var end = 0
        while (end < text.length) {
            val next = if (text[end].isHighSurrogate() && end + 1 < text.length) end + 2 else end + 1
            bytes += text.substring(end, next).encodeToByteArray().size
            if (bytes > room) break
            end = next
        }
        return if (room < 0) "" else text.substring(0, end) + ELLIPSIS
    }

    /** How long a page stays before the next one replaces it: a reading pace, within 3 to 12 s. */
    fun dwellMs(page: String): Long = readingMs(page).coerceIn(3_000L, 12_000L)

    /** Time to read [text] once. */
    fun readingMs(text: String): Long = 2_000L + 55L * text.length

    private fun splitWord(word: String, columns: Int): List<String> {
        val pieces = mutableListOf<String>()
        var piece = StringBuilder()
        var pieceWidth = 0
        var index = 0
        while (index < word.length) {
            // Keep surrogate pairs together.
            val end = if (word[index].isHighSurrogate() && index + 1 < word.length) index + 2 else index + 1
            val unit = word.substring(index, end)
            val unitWidth = width(unit)
            if (pieceWidth + unitWidth > columns && piece.isNotEmpty()) {
                pieces += piece.toString()
                piece = StringBuilder()
                pieceWidth = 0
            }
            piece.append(unit)
            pieceWidth += unitWidth
            index = end
        }
        if (piece.isNotEmpty()) pieces += piece.toString()
        return pieces
    }

    private fun width(text: String): Int = text.sumOf { if (isWide(it)) 2 else 1 }

    /** East Asian wide characters, which the display fonts draw about twice as wide as Latin. */
    private fun isWide(char: Char): Boolean {
        val code = char.code
        return code in 0x1100..0x115F ||
            code in 0x2E80..0xA4CF ||
            code in 0xAC00..0xD7A3 ||
            code in 0xF900..0xFAFF ||
            code in 0xFE30..0xFE4F ||
            code in 0xFF00..0xFF60 ||
            code in 0xFFE0..0xFFE6
    }
}
