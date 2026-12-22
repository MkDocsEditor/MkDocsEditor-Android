package de.markusressel.mkdocseditor.feature.main

import de.markusressel.mkdocseditor.feature.backendconfig.common.data.WikiSelection
import de.markusressel.mkdocseditor.feature.editor.ui.compose.CodeEditorScreen
import de.markusressel.mkdocseditor.feature.main.data.WikiPages
import de.markusressel.mkdocseditor.feature.main.data.editorOf
import de.markusressel.mkdocseditor.feature.main.data.resourcePageOf
import de.markusressel.mkdocseditor.feature.resource.ui.compose.ResourceScreen
import de.markusressel.mkdocseditor.feature.uploads.domain.WikiRef
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertSame

class EditorOfTest {

    private val selected = MutableStateFlow(WikiSelection("server 1, anna", switches = 1))
    private val pages = WikiPages(selected) {}

    private fun select(scope: String) {
        selected.value = WikiSelection(scope, selected.value.switches + 1)
    }

    private fun selectedWiki() = WikiRef(1, "", selected.value.scope, selected.value.switches)

    private fun editor(id: String, wiki: WikiRef? = selectedWiki()) = CodeEditorScreen(id).also { it.wiki = wiki }

    private fun file(id: String) = ResourceScreen(id).also { it.wiki = selectedWiki() }

    @Test
    fun `a join link goes to the editor of its document nearest to the top`() {
        val lower = editor("doc")
        val other = editor("other")
        val upper = editor("doc")

        assertSame(upper, listOf(lower, other, upper).editorOf("doc", pages))
        assertSame(lower, listOf(lower, other).editorOf("doc", pages))
    }

    @Test
    fun `without an editor of the document the link opens a new one`() {
        assertNull(listOf(editor("other")).editorOf("doc", pages))
    }

    @Test
    fun `an editor that was not shown yet takes the link`() {
        val editor = editor("doc", wiki = null)
        assertSame(editor, listOf(editor).editorOf("doc", pages))
    }

    @Test
    fun `a page or file with the same id in another wiki, or of another account, is not brought up`() {
        val editor = editor("index")
        val file = file("photo")
        assertSame(editor, listOf(editor).editorOf("index", pages))
        assertSame(file, listOf(file).resourcePageOf("photo", pages))

        for (scope in listOf("server 2, anna", "server 1, ben")) {
            select(scope)
            assertNull(listOf(editor).editorOf("index", pages))
            assertNull(listOf(file).resourcePageOf("photo", pages))
        }
    }

    /** Regression: such a page closed right after the link brought it up, and nothing was open then */
    @Test
    fun `a page that is about to close is not brought up when its wiki is selected again`() {
        val editor = editor("index")
        val file = file("photo")
        select("server 2, anna")
        select("server 1, anna")

        assertNull(listOf(editor).editorOf("index", pages))
        assertNull(listOf(file).resourcePageOf("photo", pages))
    }

    @Test
    fun `a page that had to stay open only takes links of its own wiki`() {
        val editor = editor("index")
        pages.opened(editor.key, editor.wiki!!, object : WikiPages.Unsaved {
            override val title = "index"
            override fun leave() = false
        })
        select("server 1, ben")
        pages.leaveOthers()
        assertNull(listOf(editor).editorOf("index", pages))

        select("server 1, anna")
        assertSame(editor, listOf(editor).editorOf("index", pages))
    }
}
