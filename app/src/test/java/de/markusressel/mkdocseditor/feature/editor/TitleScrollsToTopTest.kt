package de.markusressel.mkdocseditor.feature.editor

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextRange
import androidx.test.ext.junit.runners.AndroidJUnit4
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.Navigator
import de.markusressel.kodeeditor.library.compose.state.KodeEditorState
import de.markusressel.mkdocseditor.feature.common.ui.compose.topbar.TOP_APP_BAR_TITLE_TAG
import de.markusressel.mkdocseditor.feature.editor.ui.CodeEditorViewModel
import de.markusressel.mkdocseditor.feature.editor.ui.compose.CodeEditorScreenContent
import de.markusressel.mkdocseditor.feature.editor.ui.compose.SplitMode
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36], qualifiers = "w411dp-h891dp")
class TitleScrollsToTopTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val text = (1..300).joinToString("\n") { "Line $it" }
    private val cursor = TextRange(text.length - 3)
    private val editorState = KodeEditorState(text).apply { setSelection(cursor) }
    private var editorTop: Double? = null

    private inner class EditorScreen(private val uiState: CodeEditorViewModel.UiState) : Screen {
        @Composable
        override fun Content() {
            CodeEditorScreenContent(
                uiState = uiState,
                editorState = editorState,
                onUiEvent = {},
                onViewMoved = { top, _, _ -> editorTop = top },
            )
        }
    }

    @Test
    fun `a tap on the title scrolls the editor to the top and leaves the cursor where it is`() {
        val uiState = CodeEditorViewModel.UiState(
            title = "Garten",
            editModeActive = true,
            splitMode = SplitMode.Off,
            jumpRequest = CodeEditorViewModel.JumpRequest(cursor.start),
        )
        composeRule.setContent { MkDocsEditorTheme { Navigator(EditorScreen(uiState)) } }
        composeRule.waitUntil(5_000) { (editorTop ?: 0.0) > 100.0 }

        composeRule.onNodeWithTag(TOP_APP_BAR_TITLE_TAG).performClick()

        composeRule.waitUntil(5_000) { editorTop == 0.0 }
        composeRule.runOnIdle {
            assertEquals(cursor, editorState.selection)
            assertEquals(text, editorState.text)
        }
    }

    @Test
    fun `a tap on the title while following pauses following, like a move by hand`() {
        val uiState = CodeEditorViewModel.UiState(
            title = "Garten",
            readOnlyEditorShown = true,
            following = CodeEditorViewModel.Following("instance", "Anna"),
            splitMode = SplitMode.Off,
        )
        composeRule.setContent { MkDocsEditorTheme { Navigator(EditorScreen(uiState)) } }
        composeRule.onNodeWithText("Following Anna").assertIsDisplayed()

        composeRule.onNodeWithTag(TOP_APP_BAR_TITLE_TAG).performClick()

        composeRule.onNodeWithText("Following Anna (paused)").assertIsDisplayed()
    }
}
