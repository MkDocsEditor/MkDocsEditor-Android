package de.markusressel.mkdocseditor.feature.main

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.CurrentScreen
import cafe.adriel.voyager.navigator.Navigator
import de.markusressel.mkdocseditor.feature.editor.ui.compose.CodeEditorScreen
import de.markusressel.mkdocseditor.feature.history.ui.compose.HistoryScreen
import de.markusressel.mkdocseditor.feature.main.data.MainNavigationRequests
import de.markusressel.mkdocseditor.feature.main.data.ShowRequestedFolder
import de.markusressel.mkdocseditor.feature.main.data.upToFolder
import de.markusressel.mkdocseditor.feature.resource.ui.compose.ResourceScreen
import de.markusressel.mkdocseditor.feature.uploads.domain.WikiRef
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Up from a document or a file goes to its folder in the file browser, also when it was opened on the dashboard;
 * Back goes to the previous screen.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
class UpNavigationTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val requests = MainNavigationRequests()

    private lateinit var navigator: Navigator

    /** the screens stay in the stack only; the pages need Hilt to be shown */
    private fun setStack(screens: List<Screen>) {
        composeRule.setContent {
            Navigator(screens) { navigator = it }
        }
        composeRule.waitForIdle()
    }

    @Test
    fun `Up from pages opened on the dashboard shows the folder and leaves the dashboard as it was before them`() {
        val editor = CodeEditorScreen("doc")
        setStack(listOf(TestScreen(DASHBOARD), TestScreen(ACTIVITY), editor, CodeEditorScreen("linked")))

        composeRule.runOnIdle { navigator.upToFolder(requests, "folder") }

        composeRule.runOnIdle {
            assertEquals(listOf(DASHBOARD, ACTIVITY), navigator.items.map { (it as TestScreen).text })
            assertEquals("folder", requests.sectionToShow.value)
            assertNotNull(requests.fileBrowserToRoot.value)
        }
    }

    @Test
    fun `Up from a file or the history takes all pages off the tab`() {
        setStack(listOf(TestScreen(DASHBOARD), ResourceScreen("file"), CodeEditorScreen("doc"), HistoryScreen(WikiRef(1, "", "a", switches = 1), "doc", canRestore = false)))

        composeRule.runOnIdle { navigator.upToFolder(requests, "folder") }

        composeRule.runOnIdle { assertEquals(listOf(DASHBOARD), navigator.items.map { (it as TestScreen).text }) }
    }

    @Test
    fun `while the folder is not known Up goes back`() {
        setStack(listOf(TestScreen(DASHBOARD), CodeEditorScreen("doc"), CodeEditorScreen("linked")))

        composeRule.runOnIdle { navigator.upToFolder(requests, null) }

        composeRule.runOnIdle {
            assertEquals(2, navigator.items.size)
            assertNull(requests.sectionToShow.value)
            assertNull(requests.fileBrowserToRoot.value)
        }
    }

    /** Regression: a folder linked on the dashboard opened behind a document that was open in the file browser */
    @Test
    fun `a folder to show takes the screens off the file browser`() {
        composeRule.setContent {
            Navigator(listOf(TestScreen(FILES), TestScreen(DOCUMENT))) {
                navigator = it
                ShowRequestedFolder(it, requests)
                CurrentScreen()
            }
        }
        composeRule.onNodeWithText(DOCUMENT).assertIsDisplayed()

        requests.showSection("folder")

        composeRule.onNodeWithText(FILES).assertIsDisplayed()
        composeRule.runOnIdle {
            assertEquals(1, navigator.items.size)
            assertNull(requests.fileBrowserToRoot.value)
            // the file browser's view model takes the folder itself
            assertEquals("folder", requests.sectionToShow.value)
        }
    }

    private data class TestScreen(val text: String) : Screen {
        @Composable
        override fun Content() {
            Text(text)
        }
    }

    private companion object {
        const val DASHBOARD = "dashboard"
        const val ACTIVITY = "activity"
        const val FILES = "files"
        const val DOCUMENT = "document"
    }
}
