package de.markusressel.mkdocseditor.feature.search

import de.markusressel.kodehighlighter.core.rule.LanguageRule
import de.markusressel.mkdocseditor.feature.editor.ui.compose.highlight.MarkdownRules
import de.markusressel.mkdocseditor.feature.search.domain.ExcerptHighlighter
import de.markusressel.mkdocseditor.feature.search.domain.SearchExcerpts
import de.markusressel.mkdocseditor.feature.search.domain.SearchResultItem.Document.ExcerptData
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ExcerptHighlighterTest {

    private val highlighter = ExcerptHighlighter()

    private suspend fun excerpts(content: String, term: String): List<ExcerptData> =
        highlighter.highlight(content, SearchExcerpts.find(content, term).excerpts)

    private fun ExcerptData.of(rule: LanguageRule) = tokens.filter { it.rule === rule }.map { text.substring(it.range) }

    @Test
    fun `an excerpt knows where it is in the page`() {
        val content = "# Top\n\nfirst needle\n\n- " + "x".repeat(40) + " needle " + "y".repeat(100) + "\n"
        SearchExcerpts.find(content, "needle").excerpts.forEach {
            assertEquals(it.text, content.substring(it.offset, it.offset + it.text.length))
        }
    }

    @Test
    fun `a line in a code block is code, although the fence is not in the excerpt`() = runTest {
        val excerpt = excerpts("text\n\n```\nval needle = **1**\n```\n", "needle").single()
        assertEquals(listOf("val needle = **1**"), excerpt.of(MarkdownRules.FencedCode))
        assertEquals(emptyList(), excerpt.of(MarkdownRules.Bold))
    }

    @Test
    fun `bold that starts before the cut is bold up to its end`() = runTest {
        val excerpt = excerpts("**" + "x".repeat(60) + " needle bold** plain", "needle").single()
        assertTrue(excerpt.truncatedStart)
        assertEquals(listOf(excerpt.text.substringBefore(" plain")), excerpt.of(MarkdownRules.Bold))
    }

    @Test
    fun `the tokens are the same when the page comes from the cache`() = runTest {
        val content = "a ==needle== b\n"
        assertEquals(excerpts(content, "needle"), excerpts(content, "needle"))
        assertEquals(listOf("==needle=="), excerpts(content, "needle").single().of(MarkdownRules.Mark))
    }

    @Test
    fun `a long page stays plain`() = runTest {
        val content = "**needle**\n" + "x".repeat(ExcerptHighlighter.MAX_CONTENT_LENGTH)
        assertEquals(emptyList(), excerpts(content, "needle").single().tokens)
    }
}
