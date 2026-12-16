package de.markusressel.mkdocseditor.feature.editor.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReferenceLinksTest {

    private val url = "https://example.com/buch"

    /** pastes [url] over [selected] in [text] and applies the result */
    private fun paste(text: String, selected: String, url: String = this.url): String {
        val start = text.indexOf(selected)
        val pasted = text.replaceRange(start, start + selected.length, url)
        val reference = ReferenceLinks.create(pasted, start, start + url.length, selected, url)
        val withDefinition = reference.definition?.let { pasted.replaceRange(reference.definitionAt, reference.definitionAt, it) } ?: pasted
        return withDefinition.replaceRange(start, start + url.length, reference.link)
    }

    @Test
    fun `the definition goes below the table`() {
        val text = "| Sylvia | Buch |\n|---|---|\n| Leon | x |\n\nNext paragraph"
        assertEquals(
            "| Sylvia | [Buch][buch] |\n|---|---|\n| Leon | x |\n\n[buch]: $url\n\nNext paragraph",
            paste(text, "Buch"),
        )
    }

    @Test
    fun `the definition joins the definitions below the block`() {
        val text = "Ein gutes Buch hier\n\n[other]: https://other.example\n\nmore"
        assertEquals(
            "Ein [gutes Buch][gutes-buch] hier\n\n[other]: https://other.example\n[gutes-buch]: $url\n\nmore",
            paste(text, "gutes Buch"),
        )
    }

    @Test
    fun `a name defined with the same URL is reused, with another URL it gets a number`() {
        val same = "Buch\n\n[buch]: $url"
        assertEquals("[Buch][buch]\n\n[buch]: $url", paste(same, "Buch"))

        val other = "Buch\n\n[buch]: https://other.example\n[buch-2]: https://third.example"
        assertEquals(
            "[Buch][buch-3]\n\n[buch]: https://other.example\n[buch-2]: https://third.example\n[buch-3]: $url",
            paste(other, "Buch"),
        )
    }

    @Test
    fun `colons are dropped from the name`() {
        assertEquals("[a: b][a-b]\n\n[a-b]: $url", paste("a: b", "a: b"))
    }

    @Test
    fun `in an admonition or a quote the definition keeps the prefix of the block`() {
        assertEquals(
            "!!! note\n\n    Ein [Buch][buch]\n\n    [buch]: $url\n\n    more",
            paste("!!! note\n\n    Ein Buch\n\n    more", "Buch"),
        )
        assertEquals("> Ein [Buch][buch]\n>\n> [buch]: $url\n>\n> more", paste("> Ein Buch\n>\n> more", "Buch"))
    }

    @Test
    fun `only a URL pasted over one line of text outside of code links it`() {
        assertTrue(ReferenceLinks.isLinkPaste("a Buch", 2, "Buch", url))
        assertFalse(ReferenceLinks.isLinkPaste("a Buch", 2, "Buch", "not a url"))
        assertFalse(ReferenceLinks.isLinkPaste("a $url", 2, url, "https://new.example"))
        assertFalse(ReferenceLinks.isLinkPaste("a\nb", 0, "a\nb", url))
        assertFalse(ReferenceLinks.isLinkPaste("[x](url)", 4, "url", url))
        assertFalse(ReferenceLinks.isLinkPaste("`a Buch`", 3, "Buch", url))
        assertFalse(ReferenceLinks.isLinkPaste("```\nBuch\n```", 4, "Buch", url))
        assertTrue(ReferenceLinks.isLinkPaste("```\nx\n```\nBuch", 10, "Buch", url))
        assertFalse(ReferenceLinks.isLinkPaste("> ```\n> Buch\n> ```", 8, "Buch", url))
    }

    @Test
    fun `no link over brackets, attribute values, front matter or a definition`() {
        // also what an undo of a made link looks like
        assertFalse(ReferenceLinks.isLinkPaste("a [Buch][buch]", 2, "[Buch][buch]", url))
        assertFalse(ReferenceLinks.isLinkPaste("a]b", 0, "a]b", url))
        assertFalse(ReferenceLinks.isLinkPaste("<a href=\"TODO\">", 9, "TODO", url))
        assertFalse(ReferenceLinks.isLinkPaste("---\nhomepage: TBD\n---\n", 14, "TBD", url))
        assertTrue(ReferenceLinks.isLinkPaste("---\nx: y\n---\nBuch", 14, "Buch", url))
        assertFalse(ReferenceLinks.isLinkPaste("[x]: placeholder", 5, "placeholder", url))
    }
}
