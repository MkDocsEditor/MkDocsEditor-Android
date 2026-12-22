package de.markusressel.mkdocseditor.feature.main

import de.markusressel.mkdocseditor.feature.editor.ui.compose.CodeEditorScreen
import de.markusressel.mkdocseditor.feature.main.data.editorOf
import de.markusressel.mkdocseditor.feature.main.data.resourcePageOf
import de.markusressel.mkdocseditor.feature.resource.ui.compose.ResourceScreen
import de.markusressel.mkdocseditor.feature.uploads.domain.WikiRef
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertSame

class EditorOfTest {

    @Test
    fun `a join link goes to the editor of its document nearest to the top`() {
        val lower = CodeEditorScreen("doc").apply { wiki = WikiRef(1, "", "a", switches = 1) }
        val other = CodeEditorScreen("other").apply { wiki = WikiRef(1, "", "a", switches = 1) }
        val upper = CodeEditorScreen("doc").apply { wiki = WikiRef(1, "", "a", switches = 1) }

        assertSame(upper, listOf(lower, other, upper).editorOf("doc", backendId = 1))
        assertSame(lower, listOf(lower, other).editorOf("doc", backendId = 1))
    }

    @Test
    fun `without an editor of the document the link opens a new one`() {
        assertNull(listOf(CodeEditorScreen("other").apply { wiki = WikiRef(1, "", "a", switches = 1) }).editorOf("doc", backendId = 1))
    }

    @Test
    fun `a page or file with the same id in another wiki is not brought up`() {
        val editor = CodeEditorScreen("index").apply { wiki = WikiRef(1, "", "a", switches = 1) }
        val file = ResourceScreen("photo").apply { wiki = WikiRef(1, "", "a", switches = 1) }

        assertNull(listOf(editor).editorOf("index", backendId = 2))
        assertNull(listOf(file).resourcePageOf("photo", backendId = 2))
        assertSame(editor, listOf(editor).editorOf("index", backendId = 1))
        assertSame(file, listOf(file).resourcePageOf("photo", backendId = 1))
    }
}
