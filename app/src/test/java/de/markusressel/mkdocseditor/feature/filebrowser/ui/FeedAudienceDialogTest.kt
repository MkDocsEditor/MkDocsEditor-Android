package de.markusressel.mkdocseditor.feature.filebrowser.ui

import android.app.Application
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTreeTest.Companion.section
import de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.dialog.ItemDialogs
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme
import de.markusressel.mkdocsrestclient.dashboard.FeedAudienceModel
import de.markusressel.mkdocsrestclient.dashboard.FeedAudiencesModel
import de.markusressel.mkdocsrestclient.dashboard.FeedAuthorModel
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36], qualifiers = "w411dp-h891dp")
class FeedAudienceDialogTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val accounts = listOf(
        FeedAuthorModel(accountId = "a1", username = "anna", displayName = "Anna", color = "#1971c2"),
        FeedAuthorModel(accountId = "a2", username = "ben", displayName = "Ben", color = "#2f9e44"),
    )
    private val orga = FeedAudienceModel("s-orga", "Orga", accountIds = listOf("a1", "a2"))
    private val choices = mutableListOf<AudienceChoice>()

    private fun show(state: DialogState.FeedAudienceSetting) = composeRule.setContent {
        MkDocsEditorTheme {
            ItemDialogs(
                dialogState = state,
                onAction = { _, _ -> },
                onMovePreview = { _, _ -> },
                onMoveBack = {},
                onMoveApply = {},
                onBacklinkClicked = {},
                onDeleteConfirmed = {},
                onDismissRequest = {},
                onAudienceChosen = { choices += it },
            )
        }
    }

    private fun dialog(choice: AudienceChoice, accounts: List<FeedAuthorModel> = this.accounts) = DialogState.FeedAudienceSetting(
        item = WikiItem.Section(section("s-team", "Team")),
        path = "Orga/Team",
        audiences = FeedAudiencesModel(listOf(orga), accounts),
        choice = choice,
    )

    @Test
    fun `the dialog names what a subfolder inherits, and where from`() {
        show(dialog(AudienceChoice.Inherit))
        composeRule.onNodeWithText("Orga/Team").assertExists()
        composeRule.onNodeWithText("Inherited from Orga: only Anna, Ben").assertExists()
        composeRule.onNodeWithTag("feed-audience-save").assertIsEnabled()
    }

    @Test
    fun `choosing only these accounts starts with the inherited ones`() {
        show(dialog(AudienceChoice.Inherit))
        composeRule.onNodeWithTag("feed-audience-only").performClick()
        assertEquals(listOf<AudienceChoice>(AudienceChoice.Only(setOf("a1", "a2"))), choices)
    }

    @Test
    fun `without an account checked the dialog asks for one and can not be saved`() {
        show(dialog(AudienceChoice.Only(emptySet())))
        composeRule.onNodeWithText("Anna").assertExists()
        composeRule.onNodeWithText("Choose at least one account.").assertExists()
        composeRule.onNodeWithTag("feed-audience-save").assertIsNotEnabled()
    }

    @Test
    fun `a reader sees how many accounts see the changes, without names`() {
        show(dialog(AudienceChoice.Inherit, accounts = emptyList()))
        composeRule.onNodeWithText("Inherited from Orga: only 2 accounts").assertExists()
        composeRule.onNodeWithText("Only editors and admins can change this.").assertExists()
        composeRule.onNodeWithTag("feed-audience-save").assertDoesNotExist()
    }
}
