package de.markusressel.mkdocseditor.feature.editor.domain

/**
 * Lines up the pipes of Markdown tables in a monospace editor. MkDocsEditor-Web formats tables by the same rules, so
 * both clients leave the same text.
 *
 * A table is a row with a pipe, a delimiter row and the rows with a pipe below. Pipes that are escaped (`\|`) or inside
 * inline code are part of a cell, and tables in fenced code are left alone.
 */
internal object MarkdownTables {

    /** a table in a text: from the start of its first row to the end of its last, without the line break */
    data class TableRange(val start: Int, val end: Int) {
        operator fun contains(offset: Int) = offset in start..end
    }

    private enum class Alignment { None, Left, Center, Right }

    /** a column is at least as wide as `---`, so that `:-:` fits */
    private const val MIN_WIDTH = 3

    private val delimiterCell = Regex(":?-+:?")

    /** what goes before the rows of a table in a list, an admonition or a quote */
    private val linePrefix = Regex("^[ \\t>]*")

    private fun prefixOf(line: String) = linePrefix.find(line)!!.value

    /** the cells of a row that starts with [prefix], or null if it does not or has no pipe that separates cells */
    private fun cellsOf(line: String, prefix: String) = if (line.startsWith(prefix)) splitRow(line.substring(prefix.length)) else null

    fun findTables(text: String): List<TableRange> {
        val lines = lines(text)
        val tables = mutableListOf<TableRange>()
        var fence: String? = null
        var i = 0
        while (i < lines.size) {
            val line = lines[i].text(text)
            val fenceMarker = fenceMarker(line)
            if (fence != null) {
                if (fenceMarker != null && fenceMarker.startsWith(fence) &&
                    line.substring(prefixOf(line).length).trimEnd().length == fenceMarker.length
                ) fence = null
                i++
                continue
            }
            if (fenceMarker != null) {
                fence = fenceMarker
                i++
                continue
            }
            val prefix = prefixOf(line)
            val header = cellsOf(line, prefix)
            val delimiter = lines.getOrNull(i + 1)?.text(text)?.let { cellsOf(it, prefix) }
            if (header == null || delimiter == null || header.isEmpty() || delimiter.size != header.size ||
                !delimiter.all { delimiterCell.matches(it.trim()) }
            ) {
                i++
                continue
            }
            var last = i + 1
            while (last + 1 < lines.size) {
                val row = lines[last + 1].text(text)
                // a row with another prefix belongs to the table, but leaves it as it is
                val rowPrefix = prefixOf(row)
                if (row.length == rowPrefix.length || fenceMarker(row) != null || cellsOf(row, rowPrefix) == null) break
                last++
            }
            tables += TableRange(lines[i].start, lines[last].end)
            i = last + 1
        }
        return tables
    }

    /** the table that holds [offset], counting the ends of its rows */
    fun tableAt(text: String, offset: Int): TableRange? = findTables(text).firstOrNull { offset in it }

    /**
     * @return the text of [table] with its pipes lined up, or null if it can't be formatted: a row with more cells than
     * the header would lose them
     */
    fun format(text: String, table: TableRange): String? {
        val rawLines = text.substring(table.start, table.end).split('\n')
        // a page with CRLF keeps them
        val lineBreak = if (rawLines.first().endsWith('\r')) "\r\n" else "\n"
        val lines = rawLines.map { it.removeSuffix("\r") }
        val indent = prefixOf(lines.first())
        val rows = lines.map { line -> (cellsOf(line, indent) ?: return null).map { it.trim() } }
        val columns = rows.first().size
        if (rows.any { it.size > columns }) return null
        val alignments = rows[1].map { alignment(it) }
        val widths = IntArray(columns) { column ->
            rows.filterIndexed { index, _ -> index != 1 }
                .maxOf { row -> row.getOrNull(column)?.let(::displayWidth) ?: 0 }
                .coerceAtLeast(MIN_WIDTH)
        }
        return rows.mapIndexed { index, row ->
            val cells = (0 until columns).map { column ->
                val width = widths[column]
                if (index == 1) delimiter(alignments[column], width + 2)
                else " " + pad(row.getOrNull(column).orEmpty(), width, alignments[column]) + " "
            }
            cells.joinToString(separator = "|", prefix = "$indent|", postfix = "|")
        }.joinToString(lineBreak) + if (rawLines.last().endsWith('\r')) "\r" else ""
    }

    /** [text] with every table formatted */
    fun formatAll(text: String): String {
        val result = StringBuilder(text)
        findTables(text).asReversed().forEach { table ->
            format(text, table)?.let { result.replace(table.start, table.end, it) }
        }
        return result.toString()
    }

    private fun alignment(delimiter: String) = when {
        delimiter.startsWith(':') && delimiter.endsWith(':') && delimiter.length > 1 -> Alignment.Center
        delimiter.endsWith(':') -> Alignment.Right
        delimiter.startsWith(':') -> Alignment.Left
        else -> Alignment.None
    }

    private fun delimiter(alignment: Alignment, length: Int) = when (alignment) {
        Alignment.None -> "-".repeat(length)
        Alignment.Left -> ":" + "-".repeat(length - 1)
        Alignment.Right -> "-".repeat(length - 1) + ":"
        Alignment.Center -> ":" + "-".repeat(length - 2) + ":"
    }

    private fun pad(cell: String, width: Int, alignment: Alignment): String {
        val missing = width - displayWidth(cell)
        return when (alignment) {
            Alignment.Right -> " ".repeat(missing) + cell
            Alignment.Center -> " ".repeat(missing / 2) + cell + " ".repeat(missing - missing / 2)
            else -> cell + " ".repeat(missing)
        }
    }

    /**
     * The cells of a table row, untrimmed, or null if [line] has no pipe that separates cells. One pipe at the start and
     * one at the end are the border of the row.
     */
    fun splitRow(line: String): List<String>? {
        val row = line.trim()
        val cells = mutableListOf<String>()
        val cell = StringBuilder()
        var separators = 0
        var endsWithSeparator = false
        var i = 0
        while (i < row.length) {
            val c = row[i]
            endsWithSeparator = false
            when {
                c == '\\' && i + 1 < row.length -> {
                    cell.append(c).append(row[i + 1])
                    i += 2
                }

                c == '`' -> {
                    val run = row.runLength(i, '`')
                    val close = closingRun(row, i + run, run)
                    val end = if (close >= 0) close + run else i + run
                    cell.append(row, i, end)
                    i = end
                }

                c == '|' -> {
                    cells += cell.toString()
                    cell.clear()
                    separators++
                    endsWithSeparator = true
                    i++
                }

                else -> {
                    cell.append(c)
                    i++
                }
            }
        }
        if (separators == 0) return null
        cells += cell.toString()
        if (row.startsWith('|')) cells.removeAt(0)
        if (endsWithSeparator && cells.isNotEmpty()) cells.removeAt(cells.lastIndex)
        return cells
    }

    /** where the run of exactly [length] backticks that closes a code span starts, or -1 */
    private fun closingRun(row: String, from: Int, length: Int): Int {
        var i = from
        while (i < row.length) {
            if (row[i] == '`') {
                val run = row.runLength(i, '`')
                if (run == length) return i
                i += run
            } else {
                i++
            }
        }
        return -1
    }

    private fun String.runLength(from: Int, c: Char): Int {
        var end = from
        while (end < length && this[end] == c) end++
        return end - from
    }

    /** the backticks or tildes that open or close a fenced code block, or null */
    private fun fenceMarker(line: String): String? {
        // a fence in a quote or an admonition has a prefix too
        val trimmed = line.substring(prefixOf(line).length)
        val c = trimmed.firstOrNull()?.takeIf { it == '`' || it == '~' } ?: return null
        val run = trimmed.runLength(0, c)
        return if (run >= 3) trimmed.substring(0, run) else null
    }

    private class Line(val start: Int, val end: Int) {
        fun text(text: String) = text.substring(start, end)
    }

    private fun lines(text: String): List<Line> {
        val lines = mutableListOf<Line>()
        var start = 0
        while (true) {
            val end = text.indexOf('\n', start)
            if (end < 0) {
                lines += Line(start, text.length)
                return lines
            }
            lines += Line(start, end)
            start = end + 1
        }
    }

    /**
     * How many columns [text] takes in a monospace font: 2 for wide characters such as emoji and CJK (East Asian Width
     * W or F), 0 for combining marks, variation selectors and joiners, 1 for the rest. The emoji selector U+FE0F makes
     * a narrow character before it wide, like ❤️.
     */
    fun displayWidth(text: String): Int {
        var width = 0
        var previous = 0
        var i = 0
        while (i < text.length) {
            val codePoint = text.codePointAt(i)
            val codePointWidth = if (codePoint == EMOJI_SELECTOR) (if (previous == 1) 1 else 0) else codePointWidth(codePoint)
            width += codePointWidth
            previous = codePointWidth
            i += Character.charCount(codePoint)
        }
        return width
    }

    private const val EMOJI_SELECTOR = 0xFE0F

    private fun codePointWidth(codePoint: Int): Int = when {
        Character.getType(codePoint).let {
            it == Character.NON_SPACING_MARK.toInt() || it == Character.ENCLOSING_MARK.toInt() || it == Character.FORMAT.toInt()
        } -> 0

        isWide(codePoint) -> 2
        else -> 1
    }

    private fun isWide(codePoint: Int): Boolean {
        if (codePoint < WIDE_RANGES[0]) return false
        var low = 0
        var high = WIDE_RANGES.size / 2 - 1
        while (low <= high) {
            val middle = (low + high) ushr 1
            when {
                codePoint < WIDE_RANGES[middle * 2] -> high = middle - 1
                codePoint > WIDE_RANGES[middle * 2 + 1] -> low = middle + 1
                else -> return true
            }
        }
        return false
    }

    /** first and last code point of each range with East Asian Width W or F, from Unicode 16 */
    private val WIDE_RANGES = intArrayOf(
        0x1100, 0x115F, 0x231A, 0x231B, 0x2329, 0x232A, 0x23E9, 0x23EC, 0x23F0, 0x23F0, 0x23F3, 0x23F3,
        0x25FD, 0x25FE, 0x2614, 0x2615, 0x2630, 0x2637, 0x2648, 0x2653, 0x267F, 0x267F, 0x268A, 0x268F,
        0x2693, 0x2693, 0x26A1, 0x26A1, 0x26AA, 0x26AB, 0x26BD, 0x26BE, 0x26C4, 0x26C5, 0x26CE, 0x26CE,
        0x26D4, 0x26D4, 0x26EA, 0x26EA, 0x26F2, 0x26F3, 0x26F5, 0x26F5, 0x26FA, 0x26FA, 0x26FD, 0x26FD,
        0x2705, 0x2705, 0x270A, 0x270B, 0x2728, 0x2728, 0x274C, 0x274C, 0x274E, 0x274E, 0x2753, 0x2755,
        0x2757, 0x2757, 0x2795, 0x2797, 0x27B0, 0x27B0, 0x27BF, 0x27BF, 0x2B1B, 0x2B1C, 0x2B50, 0x2B50,
        0x2B55, 0x2B55, 0x2E80, 0x2E99, 0x2E9B, 0x2EF3, 0x2F00, 0x2FD5, 0x2FF0, 0x303E, 0x3041, 0x3096,
        0x3099, 0x30FF, 0x3105, 0x312F, 0x3131, 0x318E, 0x3190, 0x31E5, 0x31EF, 0x321E, 0x3220, 0x3247,
        0x3250, 0xA48C, 0xA490, 0xA4C6, 0xA960, 0xA97C, 0xAC00, 0xD7A3, 0xF900, 0xFAFF, 0xFE10, 0xFE19,
        0xFE30, 0xFE52, 0xFE54, 0xFE66, 0xFE68, 0xFE6B, 0xFF01, 0xFF60, 0xFFE0, 0xFFE6, 0x16FE0, 0x16FE4,
        0x16FF0, 0x16FF1, 0x17000, 0x187F7, 0x18800, 0x18CD5, 0x18CFF, 0x18D08, 0x1AFF0, 0x1AFF3, 0x1AFF5, 0x1AFFB,
        0x1AFFD, 0x1AFFE, 0x1B000, 0x1B122, 0x1B132, 0x1B132, 0x1B150, 0x1B152, 0x1B155, 0x1B155, 0x1B164, 0x1B167,
        0x1B170, 0x1B2FB, 0x1D300, 0x1D356, 0x1D360, 0x1D376, 0x1F004, 0x1F004, 0x1F0CF, 0x1F0CF, 0x1F18E, 0x1F18E,
        0x1F191, 0x1F19A, 0x1F200, 0x1F202, 0x1F210, 0x1F23B, 0x1F240, 0x1F248, 0x1F250, 0x1F251, 0x1F260, 0x1F265,
        0x1F300, 0x1F320, 0x1F32D, 0x1F335, 0x1F337, 0x1F37C, 0x1F37E, 0x1F393, 0x1F3A0, 0x1F3CA, 0x1F3CF, 0x1F3D3,
        0x1F3E0, 0x1F3F0, 0x1F3F4, 0x1F3F4, 0x1F3F8, 0x1F43E, 0x1F440, 0x1F440, 0x1F442, 0x1F4FC, 0x1F4FF, 0x1F53D,
        0x1F54B, 0x1F54E, 0x1F550, 0x1F567, 0x1F57A, 0x1F57A, 0x1F595, 0x1F596, 0x1F5A4, 0x1F5A4, 0x1F5FB, 0x1F64F,
        0x1F680, 0x1F6C5, 0x1F6CC, 0x1F6CC, 0x1F6D0, 0x1F6D2, 0x1F6D5, 0x1F6D7, 0x1F6DC, 0x1F6DF, 0x1F6EB, 0x1F6EC,
        0x1F6F4, 0x1F6FC, 0x1F7E0, 0x1F7EB, 0x1F7F0, 0x1F7F0, 0x1F90C, 0x1F93A, 0x1F93C, 0x1F945, 0x1F947, 0x1F9FF,
        0x1FA70, 0x1FA7C, 0x1FA80, 0x1FA89, 0x1FA8F, 0x1FAC6, 0x1FACE, 0x1FADC, 0x1FADF, 0x1FAE9, 0x1FAF0, 0x1FAF8,
        0x20000, 0x2FFFD, 0x30000, 0x3FFFD,
    )
}
