package de.markusressel.mkdocseditor.feature.search.domain

import de.markusressel.kodehighlighter.core.RuleMatches
import de.markusressel.mkdocseditor.feature.editor.ui.compose.highlight.MkDocsMarkdownRuleBook
import de.markusressel.mkdocseditor.feature.search.domain.SearchResultItem.Document.ExcerptData
import de.markusressel.mkdocseditor.feature.search.domain.SearchResultItem.Document.ExcerptToken
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Colors the excerpts of a page like the editor does. It highlights the whole page and keeps the part of each excerpt,
 * as an excerpt alone misses the code block or the bold text it is in.
 */
@Singleton
internal class ExcerptHighlighter @Inject constructor() {

    /** the last pages, as the search runs again with every letter typed */
    private val cache = object : LinkedHashMap<String, List<RuleMatches>>(CACHE_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<RuleMatches>>) = size > CACHE_SIZE
    }

    /** @return [excerpts] with their tokens, or unchanged for a page too long to highlight while typing */
    suspend fun highlight(content: String, excerpts: List<ExcerptData>): List<ExcerptData> {
        if (excerpts.isEmpty() || content.length > MAX_CONTENT_LENGTH) return excerpts
        val highlighting = synchronized(cache) { cache[content] }
            // a rule book per page, as pages are highlighted at the same time
            ?: MkDocsMarkdownRuleBook().createHighlighting(content).also { synchronized(cache) { cache[content] = it } }
        return excerpts.map { it.copy(tokens = tokensOf(highlighting, it)) }
    }

    /** in the order of the rules, so the later ones win as in the editor */
    private fun tokensOf(highlighting: List<RuleMatches>, excerpt: ExcerptData): List<ExcerptToken> {
        val start = excerpt.offset
        val end = start + excerpt.text.length
        return highlighting.flatMap { found ->
            found.matches.mapNotNull { match ->
                val from = maxOf(match.startIndex, start)
                val to = minOf(match.endIndex, end)
                if (from < to) ExcerptToken(found.rule, (from - start) until (to - start)) else null
            }
        }
    }

    internal companion object {
        /** longer pages show their excerpts plain */
        const val MAX_CONTENT_LENGTH = 100_000
        private const val CACHE_SIZE = 32
    }
}
