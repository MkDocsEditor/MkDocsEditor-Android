package de.markusressel.mkdocseditor.feature.editor

import de.markusressel.mkdocseditor.feature.editor.ui.compose.scrollToTopPanes
import kotlin.test.Test
import kotlin.test.assertEquals

class ScrollToTopTest {

    @Test
    fun `reading scrolls the page, editing alone the editor`() {
        assertEquals(false to true, scrollToTopPanes(editorShown = false, previewShown = true, previewFollowsEditor = true))
        assertEquals(true to false, scrollToTopPanes(editorShown = true, previewShown = false, previewFollowsEditor = false))
    }

    @Test
    fun `in a split the page scrolls itself only when it does not follow the editor`() {
        assertEquals(true to false, scrollToTopPanes(editorShown = true, previewShown = true, previewFollowsEditor = true))
        assertEquals(true to true, scrollToTopPanes(editorShown = true, previewShown = true, previewFollowsEditor = false))
    }
}
