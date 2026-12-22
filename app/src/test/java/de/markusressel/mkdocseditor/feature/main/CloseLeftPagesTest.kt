package de.markusressel.mkdocseditor.feature.main

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.CurrentScreen
import cafe.adriel.voyager.navigator.Navigator
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.WikiSelection
import de.markusressel.mkdocseditor.feature.editor.ui.compose.CodeEditorScreen
import de.markusressel.mkdocseditor.feature.main.data.CloseLeftPages
import de.markusressel.mkdocseditor.feature.main.data.WikiPage
import de.markusressel.mkdocseditor.feature.main.data.WikiPages
import de.markusressel.mkdocseditor.feature.search.ui.compose.SearchScreen
import de.markusressel.mkdocseditor.feature.uploads.domain.WikiRef
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
class CloseLeftPagesTest {

    @get:Rule
    val composeRule = createComposeRule()

    private var selected = MutableStateFlow(WikiSelection("a", switches = 1))
    private var pages = WikiPages(selected) {}
    private lateinit var navigator: Navigator

    @Before
    fun setUp() = shownPages.clear()

    private fun select(scope: String) = composeRule.runOnIdle {
        selected.value = WikiSelection(scope, selected.value.switches + 1)
    }

    private fun wiki(scope: String = selected.value.scope) = WikiRef(1, "", scope, selected.value.switches)

    private fun page(name: String, wiki: WikiRef? = wiki()) = TestPage(name).also { it.wiki = wiki }

    private fun setStack(vararg screens: Screen) {
        composeRule.setContent { Stack(screens.toList()) }
        composeRule.waitForIdle()
    }

    @Composable
    private fun Stack(screens: List<Screen>) {
        Navigator(screens) {
            navigator = it
            CloseLeftPages(it, pages) { CurrentScreen() }
        }
    }

    private fun stack() = composeRule.runOnIdle {
        navigator.items.map {
            when (it) {
                is TestPage -> it.name
                is TestScreen -> it.name
                else -> it::class.simpleName
            }
        }
    }

    @Test
    fun `another wiki takes all pages of the one before off the stack`() {
        setStack(TestScreen(ROOT), page("one"), page("two"))
        composeRule.onNodeWithText("two").assertIsDisplayed()

        select("b")

        assertEquals(listOf<String?>(ROOT), stack())
        composeRule.onNodeWithText(ROOT).assertIsDisplayed()
    }

    @Test
    fun `a page of the new wiki opened by a link stays, and Back does not lead into the wiki before`() {
        setStack(TestScreen(ROOT), page("one"))

        composeRule.runOnIdle {
            selected.value = WikiSelection("b", switches = 2)
            navigator.push(page("linked"))
        }

        assertEquals(listOf<String?>(ROOT, "linked"), stack())
        composeRule.onNodeWithText("linked").assertIsDisplayed()
    }

    @Test
    fun `a sign-in on top of a page stays`() {
        setStack(TestScreen(ROOT), page("one"), TestScreen("sign-in"))
        select("b")
        assertEquals(listOf<String?>(ROOT, "sign-in"), stack())
    }

    @Test
    fun `search results of the wiki before go too`() {
        composeRule.setContent {
            Navigator(listOf(TestScreen(ROOT), SearchScreen, page("found"))) {
                navigator = it
                // the search needs Hilt to be shown
                CloseLeftPages(it, pages) { }
            }
        }
        select("b")
        assertEquals(listOf<String?>(ROOT), stack())
    }

    @Test
    fun `a page that has to stay keeps its place`() {
        val kept = page("unsaved")
        pages.opened(kept.key, kept.wiki!!, object : WikiPages.Unsaved {
            override val title = "unsaved"
            override fun leave() = false
        })
        setStack(TestScreen(ROOT), page("one"), kept)

        select("b")

        assertEquals(listOf<String?>(ROOT, "unsaved"), stack())
        composeRule.onNodeWithText("unsaved").assertIsDisplayed()
    }

    /** Regression: the wiki of a page is only known once it is open, which can be after the switch */
    @Test
    fun `a page that opens in the wiki before after the switch closes`() {
        val slow = page("slow", wiki = null)
        val before = wiki()
        setStack(TestScreen(ROOT), slow)
        select("b")
        assertEquals(listOf<String?>(ROOT, "slow"), stack())

        composeRule.runOnIdle { pages.assign(slow, before) }

        assertEquals(listOf<String?>(ROOT), stack())
    }

    @Test
    fun `the stack of a tab that is not shown is cleaned up before it shows a page of the wiki before`() {
        var visible by mutableStateOf(true)
        composeRule.setContent {
            // keeps the stack of a hidden tab, like the tab navigator
            val tabs = rememberSaveableStateHolder()
            if (visible) tabs.SaveableStateProvider("tab") { Stack(listOf(TestScreen(ROOT), page("one"))) }
        }
        composeRule.onNodeWithText("one").assertIsDisplayed()
        composeRule.runOnIdle { visible = false }
        select("b")
        composeRule.runOnIdle { shownPages.clear(); visible = true }

        assertEquals(listOf<String?>(ROOT), stack())
        assertEquals(emptyList(), shownPages)
    }

    /** Regression: a page restored after Android killed the app opened in the wiki selected by then */
    @Test
    fun `a page restored in another wiki never shows`() {
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent { Stack(listOf(TestScreen(ROOT), page("one"))) }
        composeRule.onNodeWithText("one").assertIsDisplayed()

        // a new process counts from 1 again
        composeRule.runOnIdle {
            shownPages.clear()
            selected = MutableStateFlow(WikiSelection("b", switches = 1))
            pages = WikiPages(selected) {}
        }
        restoration.emulateSavedInstanceStateRestore()

        assertEquals(listOf<String?>(ROOT), stack())
        assertEquals(emptyList(), shownPages)
    }

    @Test
    fun `a page restored in its own wiki stays`() {
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent { Stack(listOf(TestScreen(ROOT), page("one"))) }
        restoration.emulateSavedInstanceStateRestore()
        assertEquals(listOf<String?>(ROOT, "one"), stack())
    }

    private fun editor(wiki: WikiRef = wiki()) = CodeEditorScreen(INDEX).also { it.wiki = wiki }

    private fun keep(editor: CodeEditorScreen) = pages.opened(editor.key, editor.wiki!!, object : WikiPages.Unsaved {
        override val title = INDEX
        override fun leave() = false
    })

    /**
     * real editors; what is on top shows the wiki it is of, as an editor needs Hilt to be shown
     *
     * @param linked the page of a link that waits for the tab
     */
    @Composable
    private fun Editors(vararg editors: CodeEditorScreen, linked: CodeEditorScreen? = null) {
        Navigator(listOf(TestScreen(ROOT)) + editors) {
            navigator = it
            LaunchedEffect(linked) { linked?.let(it::push) }
            CloseLeftPages(it, pages) { ShownWiki(it) }
        }
    }

    @Composable
    private fun ShownWiki(navigator: Navigator) = Text("wiki " + (navigator.lastItem as? CodeEditorScreen)?.wiki?.scope)

    private fun assertStack(vararg editors: CodeEditorScreen) =
        assertEquals(editors.map { it.key }, composeRule.runOnIdle { navigator.items.drop(1).map { it.key } })

    /** a link to a page of [scope] with the same id as the one that is open */
    private fun openLinkTo(scope: String) = composeRule.runOnIdle {
        selected.value = WikiSelection(scope, selected.value.switches + 1)
        editor().also { navigator.push(it) }
    }

    /** Regression: the ids come from the path, so the start page of each wiki has the same one, and both closed */
    @Test
    fun `a link to the page with the same id in another wiki shows that page`() {
        composeRule.setContent { Editors(editor()) }
        composeRule.onNodeWithText("wiki a").assertIsDisplayed()

        val linked = openLinkTo("b")

        assertStack(linked)
        composeRule.onNodeWithText("wiki b").assertIsDisplayed()
    }

    @Test
    fun `a link to the page with the same id in another wiki shows that page once its tab is shown`() {
        var visible by mutableStateOf(true)
        var linked by mutableStateOf<CodeEditorScreen?>(null)
        composeRule.setContent {
            val tabs = rememberSaveableStateHolder()
            if (visible) tabs.SaveableStateProvider("tab") { Editors(editor(), linked = linked) }
        }
        composeRule.onNodeWithText("wiki a").assertIsDisplayed()
        composeRule.runOnIdle { visible = false }
        select("b")
        composeRule.runOnIdle {
            linked = editor()
            visible = true
        }

        assertStack(linked!!)
        composeRule.onNodeWithText("wiki b").assertIsDisplayed()
    }

    /** Regression: the text that could not be written was lost with the other editor of its page */
    @Test
    fun `of two editors of the same page, the one whose text can't be written stays`() {
        val kept = editor()
        keep(kept)
        composeRule.setContent { Editors(kept, editor()) }

        select("b")

        assertStack(kept)
    }

    @Test
    fun `a link shows its page on top of an editor of the same id that had to stay`() {
        val kept = editor()
        keep(kept)
        composeRule.setContent { Editors(kept) }
        composeRule.onNodeWithText("wiki a").assertIsDisplayed()

        val linked = openLinkTo("b")

        assertStack(kept, linked)
        composeRule.onNodeWithText("wiki b").assertIsDisplayed()
    }

    private data class TestScreen(val name: String) : Screen {
        @Composable
        override fun Content() = Text(name)
    }

    private data class TestPage(val name: String) : Screen, WikiPage {
        override val key = "page-$name"
        override var wiki: WikiRef? = null

        @Composable
        override fun Content() {
            shownPages += name
            Text(name)
        }
    }

    private companion object {
        const val ROOT = "root"
        const val INDEX = "index"
        val shownPages = mutableListOf<String>()
    }
}
