package de.markusressel.mkdocseditor.feature.search.domain

import de.markusressel.mkdocseditor.feature.editor.domain.Headings

/**
 * The lines of a page that match a search, short enough to show the match at a glance
 */
internal object SearchExcerpts {

    private const val CHARS_BEFORE_MATCH = 20
    private const val CHARS_AFTER_MATCH = 70

    /** list, quote and heading markers, which say nothing about the content */
    private val lineMarker = Regex("^\\s*(#{1,6}\\s+|[-*+]\\s+|>\\s*|\\d+\\.\\s+)?")

    data class Result(
        val matchCount: Int,
        val excerpts: List<SearchResultItem.Document.ExcerptData>,
    )

    /** the web client ranks the lines the same way: the whole term, then the most words, then the first line */
    private class Ranked(val excerpt: SearchResultItem.Document.ExcerptData, val phrase: Boolean, val wordCount: Int)

    /** @return the matching lines, the best first */
    fun find(content: String, searchTerm: String): Result {
        val query = SearchQuery(searchTerm)
        // only when a line matches: finding the headings is the expensive part
        val headings by lazy(LazyThreadSafetyMode.NONE) { Headings.of(content) }

        var matchCount = 0
        var lineStart = 0
        val ranked = content.split('\n').mapIndexedNotNull { index, line ->
            val offset = lineStart
            lineStart += line.length + 1
            val occurrences = query.occurrencesIn(line)
            if (occurrences.isEmpty()) return@mapIndexedNotNull null
            matchCount += occurrences.size

            val lineNumber = index + 1
            val phrase = query.phraseIn(line)
            val matches = SearchQuery.merged(occurrences)
            val excerpt = excerpt(
                line = line,
                lineOffset = offset,
                matches = matches,
                // the whole term, when it is there
                anchor = phrase?.takeIf { query.hasSeveralWords } ?: matches.first(),
                heading = headings.takeUnless { it.any { heading -> heading.line == lineNumber } }
                    ?.lastOrNull { it.line < lineNumber }?.text,
            )
            Ranked(excerpt, phrase != null, query.wordCountIn(line))
        }
        // the lines with the whole term first, so a page does not seem to miss it when its first lines have one word
        val excerpts = ranked
            .sortedWith(compareByDescending<Ranked> { it.phrase }.thenByDescending { it.wordCount })
            .map { it.excerpt }
        return Result(matchCount, excerpts)
    }

    private fun excerpt(
        line: String,
        lineOffset: Int,
        matches: List<IntRange>,
        anchor: IntRange,
        heading: String?,
    ): SearchResultItem.Document.ExcerptData {
        val contentStart = lineMarker.find(line)?.range?.last?.plus(1) ?: 0
        val contentEnd = line.trimEnd().length

        var start = (anchor.first - CHARS_BEFORE_MATCH).coerceAtLeast(contentStart.coerceAtMost(anchor.first))
        var end = (anchor.last + 1 + CHARS_AFTER_MATCH).coerceAtMost(contentEnd).coerceAtLeast(anchor.last + 1)
        // never cut an emoji in half
        if (start > 0 && line[start].isLowSurrogate()) start--
        if (end < line.length && line[end - 1].isHighSurrogate()) end++

        return SearchResultItem.Document.ExcerptData(
            text = line.substring(start, end),
            matches = matches
                .filter { it.first >= start && it.last < end }
                .map { (it.first - start)..(it.last - start) },
            heading = heading,
            truncatedStart = start > contentStart,
            truncatedEnd = end < contentEnd,
            offset = lineOffset + start,
        )
    }
}

/**
 * the best matches first: the name before the content, the whole name before a part of it. A page's title and its file
 * name both count as its name.
 */
internal fun List<SearchResultItem>.sortedByRelevance(searchTerm: String): List<SearchResultItem> {
    val query = SearchQuery(searchTerm)
    return sortedWith(
        compareBy<SearchResultItem> { item ->
            listOfNotNull(item.name, (item as? SearchResultItem.Document)?.fileName).minOf(query::nameRank)
        }
            .thenByDescending { (it as? SearchResultItem.Document)?.matchCount ?: 0 }
            .thenBy { it.name.lowercase() }
    )
}
