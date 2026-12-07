package de.markusressel.mkdocseditor.feature.filebrowser.ui

import android.app.Application
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTreeTest.Companion.section
import de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.dialog.FeedAudienceSheetContent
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
class FeedAudienceSheetTest {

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
            FeedAudienceSheetContent(state = state, onChoice = { choices += it })
        }
    }

    private fun sheet(
        choice: AudienceChoice,
        accounts: List<FeedAuthorModel> = this.accounts,
        settings: List<FeedAudienceModel> = listOf(orga),
    ) = DialogState.FeedAudienceSetting(
        item = WikiItem.Section(section("s-team", "Team")),
        path = "Orga/Team",
        audiences = FeedAudiencesModel(settings, accounts),
        choice = choice,
        ownAccountId = "a2",
    )

    @Test
    fun `the sheet names what a subfolder inherits, and where from`() {
        show(sheet(AudienceChoice.Inherit))
        composeRule.onNodeWithText("Orga / Team").assertExists()
        composeRule.onNodeWithTag("feed-audience-inherit").assertIsSelected()
        composeRule.onNodeWithText("From Orga: Anna, Ben").assertExists()
    }

    @Test
    fun `People starts with the inherited accounts`() {
        show(sheet(AudienceChoice.Inherit))
        composeRule.onNodeWithTag("feed-audience-only").performClick()
        assertEquals(listOf<AudienceChoice>(AudienceChoice.Only(setOf("a1", "a2"))), choices)
    }

    @Test
    fun `People starts with the own account when the folder above has everyone`() {
        show(sheet(AudienceChoice.Inherit, settings = emptyList()))
        composeRule.onNodeWithText("Without a setting above: everyone").assertExists()
        composeRule.onNodeWithTag("feed-audience-only").performClick()
        assertEquals(listOf<AudienceChoice>(AudienceChoice.Only(setOf("a2"))), choices)
    }

    @Test
    fun `a person is checked and unchecked with a tap, and nobody is said plainly`() {
        show(sheet(AudienceChoice.Only(setOf("a1"))))
        composeRule.onNodeWithText("Ben").performClick()
        composeRule.onNodeWithText("Anna").performClick()
        assertEquals(listOf<AudienceChoice>(AudienceChoice.Only(setOf("a1", "a2")), AudienceChoice.Only(emptySet())), choices)
    }

    @Test
    fun `no person checked means nobody`() {
        show(sheet(AudienceChoice.Only(emptySet())))
        composeRule.onNodeWithText("Nobody sees the activity of this folder.").assertExists()
    }

    @Test
    fun `a reader sees how many people see the activity, without names, and can not change it`() {
        show(sheet(AudienceChoice.Inherit, accounts = emptyList()))
        composeRule.onNodeWithText("From Orga: 2 people").assertExists()
        composeRule.onNodeWithText("Only editors and admins can change this.").assertExists()
        composeRule.onNodeWithTag("feed-audience-everyone").assertIsNotEnabled()
    }
}
