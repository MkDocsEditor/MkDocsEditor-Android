package de.markusressel.mkdocseditor.feature.editor.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NewDocumentCursorTest {

    @Test
    fun `a new document gets the cursor on the empty line after its front matter`() {
        val text = "---\ntitle: Beet\n---\n\n"
        assertEquals(text.length, newDocumentCursor(text))
        assertEquals("---\ntitle: Beet\n---\n".length + 1, newDocumentCursor(text))
    }

    @Test
    fun `a title with spaces and umlauts is still the generated front matter`() {
        val text = "---\ntitle: Tomaten gießen im Mai\n---\n\n"
        assertEquals(text.length, newDocumentCursor(text))
    }

    @Test
    fun `a document someone already wrote in keeps the cursor where it is`() {
        assertNull(newDocumentCursor("---\ntitle: Beet\n---\n\nTomaten"))
        assertNull(newDocumentCursor("---\ntitle: Beet\ntags: garten\n---\n\n"))
        assertNull(newDocumentCursor("# Beet\n"))
        assertNull(newDocumentCursor(""))
    }
}
