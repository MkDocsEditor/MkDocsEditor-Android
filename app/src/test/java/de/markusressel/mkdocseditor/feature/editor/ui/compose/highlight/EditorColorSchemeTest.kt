package de.markusressel.mkdocseditor.feature.editor.ui.compose.highlight

import de.markusressel.kodehighlighter.core.rule.LanguageRule
import de.markusressel.kodehighlighter.core.rule.RuleMatch
import de.markusressel.kodehighlighter.core.rule.TokenType
import kotlin.test.Test
import kotlin.test.assertEquals

class EditorColorSchemeTest {

    private val scheme = EditorColorScheme(EditorPalette.Dark)

    private fun backgroundOf(rule: LanguageRule) = scheme.getStyles(rule).single()().background

    @Test
    fun `marked text gets the mark background, in markdown and in embedded languages`() {
        assertEquals(EditorPalette.Dark.mark, backgroundOf(MarkdownRules.Mark))
        val embedded = object : LanguageRule {
            override val tokenType = TokenType.HIGHLIGHT
            override fun findMatches(text: CharSequence) = emptyList<RuleMatch>()
        }
        assertEquals(EditorPalette.Dark.mark, backgroundOf(embedded))
    }
}
