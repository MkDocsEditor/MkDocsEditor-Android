package de.markusressel.mkdocseditor.feature.resource

import android.app.Application
import androidx.compose.runtime.Composable
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.Navigator
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasScrollAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTreeTest.Companion.res
import de.markusressel.mkdocseditor.feature.filebrowser.ui.ItemAction
import de.markusressel.mkdocseditor.feature.resource.domain.ResourceLookup
import de.markusressel.mkdocseditor.feature.resource.domain.TextPreview
import de.markusressel.mkdocseditor.feature.resource.ui.ResourceViewModel.Preview
import de.markusressel.mkdocseditor.feature.resource.ui.ResourceViewModel.UiEvent
import de.markusressel.mkdocseditor.feature.resource.ui.ResourceViewModel.UiState
import de.markusressel.mkdocseditor.feature.resource.ui.ResourceViewModel.UsedBy
import de.markusressel.mkdocseditor.feature.resource.ui.compose.ResourceScreenContent
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme
import de.markusressel.mkdocsrestclient.reference.BacklinkModel
import de.markusressel.mkdocsrestclient.reference.ItemRefModel
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

private class TestScreen(private val content: @Composable () -> Unit) : Screen {
    @Composable
    override fun Content() = content()
}

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36], qualifiers = "w411dp-h891dp")
class ResourceScreenContentTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val events = mutableListOf<UiEvent>()

    private val notes = ResourceLookup.Found(res("r-notes", "notes.txt").copy(filesize = 2048), path = "Garten/notes.txt", folder = "Garten")

    private val backlink = BacklinkModel(
        source = ItemRefModel("document", "d-beet", "Garten/Beet.md", "Beet"),
        kind = "link",
        line = 3,
        column = 1,
        destination = "notes.txt",
        anchor = "",
        target = ItemRefModel("resource", "r-notes", "Garten/notes.txt", "notes.txt"),
    )

    private fun show(state: UiState) = composeRule.setContent {
        MkDocsEditorTheme {
            Navigator(TestScreen { ResourceScreenContent(uiState = state, onUiEvent = { events += it }, onBack = {}) })
        }
    }

    @Test
    fun `a text file shows its start, its facts and the pages that use it`() {
        show(UiState(lookup = notes, preview = Preview.Text(TextPreview("Tomaten gießen", truncated = true)), usedBy = UsedBy.Loaded(listOf(backlink))))

        composeRule.onNodeWithTag("resource-title").assertIsDisplayed()
        composeRule.onNodeWithTag("resource-text").assertIsDisplayed()
        composeRule.onNodeWithText("Only the first 200 KB are shown.").assertIsDisplayed()
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("resource-path"))
        composeRule.onNodeWithText("Garten/notes.txt").assertIsDisplayed()
        composeRule.onNodeWithText("Text").assertIsDisplayed()

        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("backlink"))
        composeRule.onNodeWithText("Garten/Beet.md").performClick()
        assertEquals(listOf<UiEvent>(UiEvent.DocumentClicked("d-beet")), events)
    }

    @Test
    fun `the buttons open the file elsewhere and change it with the dialogs of the file browser`() {
        show(UiState(lookup = notes, usedBy = UsedBy.Loaded(emptyList())))

        listOf("resource-open", "resource-share", "resource-copy-path", "resource-rename", "resource-move", "resource-delete").forEach {
            composeRule.onNodeWithTag(it).performClick()
        }
        assertEquals(
            listOf(
                UiEvent.OpenWithClicked,
                UiEvent.ShareClicked,
                UiEvent.CopyPathClicked,
                UiEvent.ActionClicked(ItemAction.Rename),
                UiEvent.ActionClicked(ItemAction.Move),
                UiEvent.ActionClicked(ItemAction.Delete),
            ),
            events,
        )
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("backlinks-none"))
        composeRule.onNodeWithTag("backlinks-none").assertIsDisplayed()
    }

    @Test
    fun `an OpenSCAD file the server could not render shows the message of OpenSCAD`() {
        val scad = ResourceLookup.Found(res("r-halter", "halter.scad"), path = "Teile/halter.scad", folder = "Teile")
        show(UiState(lookup = scad, preview = Preview.RenderFailed("ERROR: Parser error, line 3")))
        composeRule.onNodeWithText("The server could not render this model:").assertIsDisplayed()
        composeRule.onNodeWithTag("resource-render-error").assertIsDisplayed()
        composeRule.onNodeWithText("ERROR: Parser error, line 3").assertIsDisplayed()
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("resource-path"))
        composeRule.onNodeWithText("3D model (OpenSCAD)").assertIsDisplayed()
    }

    @Test
    fun `a file that is gone says so`() {
        show(UiState(lookup = ResourceLookup.Missing))
        composeRule.onNodeWithTag("resource-not-found").assertIsDisplayed()
    }

    @Test
    fun `a file too large or unreadable for the page can still be opened elsewhere`() {
        show(UiState(lookup = notes, preview = Preview.TooLarge))
        composeRule.onNodeWithText("This file is too large to show here. Another app may open it.").assertIsDisplayed()
        composeRule.onNodeWithTag("resource-open").assertIsDisplayed()
    }
}
