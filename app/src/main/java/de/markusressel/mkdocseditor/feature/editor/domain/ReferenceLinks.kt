package de.markusressel.mkdocseditor.feature.editor.domain

/**
 * Turns a URL pasted over selected text into a reference link: `[text][name]` in place of the selection, and
 * `[name]: URL` below the paragraph or table. That keeps table columns narrow. MkDocsEditor-Web does the same.
 */
internal object ReferenceLinks {

    private val url = Regex("https?://\\S+")

    /** a reference definition, also indented in a list or an admonition, or in a quote */
    private val definition = Regex("^[ \\t>]*\\[([^\\]]+)]:[ \\t]*<?([^\\s>]+)>?")

    private val linePrefix = Regex("^[ \\t>]*")

    private val removedFromName = Regex("[\\[\\]:\\p{Cc}]")

    private val whitespace = Regex("\\s+")

    /**
     * The edit that makes a reference link out of a URL pasted over a selection.
     *
     * @param link replaces the pasted URL
     * @param definitionAt where [definition] goes, an offset in the text before [link] replaces the URL; it is after the
     * URL
     * @param definition the inserted definition with its line breaks, or null if an existing one is reused
     */
    data class ReferenceLink(val link: String, val definitionAt: Int, val definition: String?)

    fun isUrl(text: String) = url.matches(text)

    /**
     * Whether the user pasted [inserted] over [replaced] at [start] of [textBefore] to link it: a URL over one line of
     * prose. Not in code, front matter or a reference definition, not as the value of a link target or an attribute,
     * and not over text with brackets, which would break the link. An undo of a link made here replaces `[text][name]`
     * with the URL again, and must not make a new link.
     */
    fun isLinkPaste(textBefore: String, start: Int, replaced: String, inserted: String): Boolean {
        if (replaced.isBlank() || '\n' in replaced || isUrl(replaced.trim())) return false
        if ('[' in replaced || ']' in replaced) return false
        if (!isUrl(inserted.trim())) return false
        // the target of `[text](...)` or `<...>`, or a value like `href="..."`
        if (textBefore.getOrNull(start - 1) in VALUE_OPENERS) return false
        val lineStart = textBefore.lastIndexOf('\n', start - 1) + 1
        val lineEnd = textBefore.indexOf('\n', start).let { if (it < 0) textBefore.length else it }
        if (definition.containsMatchIn(textBefore.substring(lineStart, lineEnd))) return false
        return !inFrontMatter(textBefore, start) && !inCode(textBefore, start)
    }

    private val VALUE_OPENERS = setOf('(', '<', '"', '\'', '=')

    /** whether [offset] is in the YAML front matter at the start of [text] */
    private fun inFrontMatter(text: String, offset: Int): Boolean {
        if (!text.startsWith("---\n") && !text.startsWith("---\r\n")) return false
        val close = Regex("^---[ \\t]*\\r?$", RegexOption.MULTILINE).findAll(text).drop(1).firstOrNull()
        return close == null || offset < close.range.last + 1
    }

    /**
     * @param text the text with the URL in it
     * @param start where the URL starts
     * @param end where the URL ends
     * @param label the text that was selected
     */
    fun create(text: String, start: Int, end: Int, label: String, target: String): ReferenceLink {
        val lines = text.split('\n')
        val definitions = lines.mapNotNull { line ->
            definition.find(line)?.let { it.groupValues[1].lowercase() to it.groupValues[2] }
        }.toMap()

        val base = label.trim().lowercase().replace(removedFromName, "").trim().replace(whitespace, "-").ifEmpty { "link" }
        var name = base
        var suffix = 1
        while (definitions[name] != null && definitions[name] != target) name = "$base-${++suffix}"
        val link = "[$label][$name]"
        if (definitions[name] == target) return ReferenceLink(link, end, null)

        val lineStarts = IntArray(lines.size)
        for (i in 1 until lines.size) lineStarts[i] = lineStarts[i - 1] + lines[i - 1].length + 1
        fun lineEnd(index: Int) = lineStarts[index] + lines[index].length
        fun isDefinition(index: Int) = lines.getOrNull(index)?.let { definition.containsMatchIn(it) } == true

        var blockLast = lineStarts.indexOfLast { it <= end }
        // a blank line ends the block, in a quote too
        while (blockLast + 1 < lines.size && lines[blockLast + 1].trim().let { it.isNotEmpty() && it != ">" }) blockLast++
        // inside an admonition, a list or a quote the definition keeps the prefix, else it would end that block
        val prefix = linePrefix.find(lines[blockLast])!!.value
        val line = "$prefix[$name]: $target"
        return when {
            isDefinition(blockLast) -> ReferenceLink(link, lineEnd(blockLast), "\n$line")
            lines.getOrNull(blockLast + 1)?.let { it.isBlank() || it.trim() == ">" } == true && isDefinition(blockLast + 2) -> {
                var last = blockLast + 2
                while (isDefinition(last + 1)) last++
                ReferenceLink(link, lineEnd(last), "\n$line")
            }

            else -> ReferenceLink(link, lineEnd(blockLast), "\n${prefix.trimEnd()}\n$line")
        }
    }

    /** whether [offset] is in a fenced code block or in inline code of its line */
    private fun inCode(text: String, offset: Int): Boolean {
        var fence: String? = null
        var lineStart = 0
        while (lineStart <= offset) {
            val lineEnd = text.indexOf('\n', lineStart).let { if (it < 0) text.length else it }
            val line = text.substring(lineStart, lineEnd)
            if (offset <= lineEnd) {
                if (fence != null) return true
                // an odd number of backticks before the offset opens inline code
                return line.substring(0, offset - lineStart).count { it == '`' } % 2 == 1
            }
            // a fence in a quote or an admonition has a prefix too
            val trimmed = line.substring(linePrefix.find(line)!!.value.length).trimEnd()
            val marker = trimmed.takeWhile { it == '`' }.ifEmpty { trimmed.takeWhile { it == '~' } }.takeIf { it.length >= 3 }
            if (fence != null) {
                if (marker != null && marker.startsWith(fence) && trimmed.length == marker.length) fence = null
            } else if (marker != null) {
                fence = marker
            }
            lineStart = lineEnd + 1
        }
        return false
    }
}
