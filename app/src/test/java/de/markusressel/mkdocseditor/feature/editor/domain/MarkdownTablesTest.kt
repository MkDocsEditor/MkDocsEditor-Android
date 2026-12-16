package de.markusressel.mkdocseditor.feature.editor.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MarkdownTablesTest {

    @Test
    fun `cells are padded so that the pipes line up`() {
        val text = """
            | Person | Geschenk |
            |---|---|
            | Karl-Heinz | Buch |
            | Rita | |
        """.trimIndent()
        assertEquals(
            """
            | Person     | Geschenk |
            |------------|----------|
            | Karl-Heinz | Buch     |
            | Rita       |          |
            """.trimIndent(),
            MarkdownTables.formatAll(text),
        )
    }

    @Test
    fun `emoji and CJK take two columns, a narrow column still three`() {
        val text = "| Person | ✅ |\n|-|-|\n| Leon | ✅ |\n| 漢字 | |"
        assertEquals(
            "| Person | ✅  |\n|--------|-----|\n| Leon   | ✅  |\n| 漢字   |     |",
            MarkdownTables.formatAll(text),
        )
    }

    @Test
    fun `variation selectors and combining marks take no column`() {
        assertEquals(2, MarkdownTables.displayWidth("❤️"))
        assertEquals(1, MarkdownTables.displayWidth("é"))
        assertEquals(2, MarkdownTables.displayWidth("😀"))
        // the emoji selector makes a narrow character wide, but not a wide one wider
        assertEquals(2, MarkdownTables.displayWidth("✅️"))
    }

    @Test
    fun `alignment markers stay and align the cells`() {
        val text = "| a | b | c |\n|:-|:-:|-:|\n| long text | x | 1 |"
        assertEquals(
            "| a         |  b  |   c |\n|:----------|:---:|----:|\n| long text |  x  |   1 |",
            MarkdownTables.formatAll(text),
        )
    }

    @Test
    fun `escaped pipes and pipes in inline code are part of the cell`() {
        val text = "a | b\n--|--\n`x | y` | c \\| d"
        assertEquals(
            "| a       | b      |\n|---------|--------|\n| `x | y` | c \\| d |",
            MarkdownTables.formatAll(text),
        )
    }

    @Test
    fun `missing cells are added, but a row with more cells than the header stays as it is`() {
        assertEquals("| a   | b   |\n|-----|-----|\n| x   |     |", MarkdownTables.formatAll("| a | b |\n|--|--|\n| x |"))
        val tooMany = "| a | b |\n|--|--|\n| x | y | z |"
        assertEquals(tooMany, MarkdownTables.formatAll(tooMany))
    }

    @Test
    fun `tables in fenced code stay as they are`() {
        val text = "```\n| a | b |\n|-|-|\n```\n\n~~~~\n| a |\n|-|\n~~~~"
        assertEquals(text, MarkdownTables.formatAll(text))
    }

    @Test
    fun `a table ends at a blank line or a line without a pipe, and keeps its indentation`() {
        val text = "!!! note\n\n    | a | b |\n    |-|-|\n    | x | y |\n\ntext | after"
        assertEquals(
            "!!! note\n\n    | a   | b   |\n    |-----|-----|\n    | x   | y   |\n\ntext | after",
            MarkdownTables.formatAll(text),
        )
        val table = MarkdownTables.findTables("| a |\n|---|\n| b |\nplain\n").single()
        assertEquals(MarkdownTables.TableRange(0, 17), table)
    }

    @Test
    fun `a table in a quote keeps the quote, a row without it leaves the table as it is`() {
        assertEquals("> | a   |\n> |-----|\n> | x   |", MarkdownTables.formatAll("> | a |\n> |-|\n> | x |"))
        val mixed = "    | a |\n    |-|\n  | x |"
        assertEquals(mixed, MarkdownTables.formatAll(mixed))
    }

    @Test
    fun `a line of dashes without a pipe is no delimiter row`() {
        val text = "a | b\n---\n"
        assertEquals(emptyList(), MarkdownTables.findTables(text))
        assertNull(MarkdownTables.tableAt(text, 0))
    }

    @Test
    fun `a table in fenced code in a quote stays as it is`() {
        val text = "> ```\n> | a | b |\n> |-|-|\n> ```"
        assertEquals(text, MarkdownTables.formatAll(text))
    }

    @Test
    fun `a table with CRLF keeps them`() {
        assertEquals("| a   |\r\n|-----|\r\n| x   |\r\n", MarkdownTables.formatAll("| a |\r\n|-|\r\n| x |\r\n"))
    }

    @Test
    fun `a formatted table stays the same`() {
        val formatted = "| Person     | Geschenk |\n|------------|----------|\n| Karl-Heinz | Buch     |"
        assertEquals(formatted, MarkdownTables.formatAll(formatted))
    }
}
