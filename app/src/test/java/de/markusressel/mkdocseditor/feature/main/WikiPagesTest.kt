package de.markusressel.mkdocseditor.feature.main

import de.markusressel.mkdocseditor.feature.backendconfig.common.data.WikiSelection
import de.markusressel.mkdocseditor.feature.main.data.WikiPages
import de.markusressel.mkdocseditor.feature.uploads.domain.WikiRef
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CoroutineScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.launch

@OptIn(ExperimentalCoroutinesApi::class)
class WikiPagesTest {

    private val selected = MutableStateFlow(WikiSelection("a", switches = 1))
    private val toldKept = mutableListOf<String>()
    private val pages = WikiPages(selected) { toldKept += it }

    private class Page(override val title: String, var storable: Boolean = true) : WikiPages.Unsaved {
        var attempts = 0
        var left = 0

        override fun leave(): Boolean {
            attempts++
            if (storable) left++
            return storable
        }
    }

    private fun select(scope: String) {
        selected.value = WikiSelection(scope, selected.value.switches + 1)
    }

    private fun selectedWiki() = WikiRef(1, "anna", selected.value.scope, selected.value.switches)

    private fun test(block: TestScope.() -> Unit) = runTest {
        pages.start(CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)))
        block()
    }

    @Test
    fun `the pages of the wiki before are written and closed, also those of tabs that are not shown`() = test {
        val wiki = selectedWiki()
        val shown = Page("shown").also { pages.opened("1", wiki, it) }
        val hidden = Page("hidden").also { pages.opened("2", wiki, it) }

        select("b")

        assertEquals(listOf(1, 1), listOf(shown.left, hidden.left))
        assertTrue(pages.closes("1", wiki))
        assertEquals(emptyList(), toldKept)

        // the next switch does not write them again
        select("c")
        assertEquals(1, shown.attempts)
    }

    @Test
    fun `selecting the selected wiki again closes nothing`() = test {
        val wiki = selectedWiki()
        val page = Page("page").also { pages.opened("1", wiki, it) }

        selected.value = selected.value.copy()
        pages.leaveOthers()

        assertEquals(0, page.attempts)
        assertFalse(pages.closes("1", wiki))
    }

    @Test
    fun `a page whose text can't be written stays open, and the user is told once`() = test {
        val wiki = selectedWiki()
        val page = Page("Garden", storable = false).also { pages.opened("1", wiki, it) }
        val other = Page("Kitchen").also { pages.opened("2", wiki, it) }

        select("b")
        pages.leaveOthers()

        assertEquals(listOf("Garden"), toldKept)
        assertFalse(pages.closes("1", wiki))
        assertTrue(pages.closes("2", wiki))
        assertEquals(1, other.left)
    }

    @Test
    fun `a page that stayed open closes with the next switch once its text can be written`() = test {
        val wiki = selectedWiki()
        val page = Page("Garden", storable = false).also { pages.opened("1", wiki, it) }
        select("b")

        page.storable = true
        select("c")

        assertEquals(1, page.left)
        assertTrue(pages.closes("1", wiki))
    }

    @Test
    fun `a page that stayed open goes on when its wiki is selected again`() = test {
        val wiki = selectedWiki()
        val page = Page("Garden", storable = false).also { pages.opened("1", wiki, it) }
        select("b")
        page.storable = true

        select("a")

        assertEquals(0, page.left)
        assertFalse(pages.closes("1", wiki))
    }

    @Test
    fun `a page is only one of another wiki while it stays open there`() = test {
        val wiki = selectedWiki()
        Page("Garden", storable = false).also { pages.opened("1", wiki, it) }
        val states = mutableListOf<Boolean>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { pages.keptOfOther("1", wiki).collect { states += it } }

        select("b")
        select("a")

        assertEquals(listOf(false, true, false), states)
    }

    @Test
    fun `coming back to a wiki does not bring its closed pages back`() = test {
        val wiki = selectedWiki()
        val page = Page("page").also { pages.opened("1", wiki, it) }

        select("b")
        select("a")

        assertEquals(1, page.left)
        assertTrue(pages.closes("1", wiki))
        assertFalse(pages.closes("2", selectedWiki()))
    }

    @Test
    fun `a page restored after process death only closes when another wiki is selected`() = test {
        val restored = WikiRef(1, "anna", "a", WikiRef.NOT_KNOWN)
        assertFalse(pages.closes("1", restored))
        select("b")
        assertTrue(pages.closes("1", restored))
    }

    @Test
    fun `a page the user closed is not written again`() = test {
        val page = Page("page").also { pages.opened("1", selectedWiki(), it) }
        pages.closed(page)
        select("b")
        assertEquals(0, page.attempts)
    }
}
