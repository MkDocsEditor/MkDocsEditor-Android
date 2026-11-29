package de.markusressel.mkdocseditor.feature.activity

import android.app.Application
import androidx.compose.runtime.Composable
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.Navigator
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocseditor.feature.activity.ui.ActivityViewModel
import de.markusressel.mkdocseditor.feature.activity.ui.compose.ActivityScreenContent
import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedFilters
import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedWho
import de.markusressel.mkdocseditor.feature.dashboard.ui.DashboardViewModel
import de.markusressel.mkdocseditor.feature.dashboard.ui.compose.DashboardScreenContent
import de.markusressel.mkdocseditor.feature.dashboard.ui.compose.FEED_ROW_TAG
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme
import de.markusressel.mkdocsrestclient.dashboard.FeedEntryModel
import de.markusressel.mkdocsrestclient.dashboard.FeedKind
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.Date
import kotlin.test.assertEquals

private class TestScreen(private val content: @Composable () -> Unit) : Screen {
    @Composable
    override fun Content() = content()
}

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36], qualifiers = "w411dp-h891dp")
class ActivityScreenContentTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val gone = FeedEntryModel(id = "e1", time = Date(), kind = FeedKind.DELETED, itemType = "document", path = "Garten/Beet.md")
    private val there = FeedEntryModel(id = "e2", time = Date(), kind = FeedKind.CREATED, itemType = "document", documentId = "d2", path = "Garten/Kräuter.md")

    private val clickable = SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick)
    private fun row(name: String) = hasTestTag(FEED_ROW_TAG) and hasText(name, substring = true)

    @Test
    fun `the activity shows pages that are gone, but only those still there open`() {
        val events = mutableListOf<ActivityViewModel.UiEvent>()
        composeRule.setContent {
            MkDocsEditorTheme {
                Navigator(TestScreen {
                    ActivityScreenContent(
                        uiState = ActivityViewModel.UiState(loading = false, entries = listOf(gone, there)),
                        onUiEvent = { events += it },
                        onBack = {},
                    )
                })
            }
        }

        composeRule.onNode(row("Beet")).assert(!clickable)
        composeRule.onNode(row("Kräuter")).performClick()
        assertEquals(listOf<ActivityViewModel.UiEvent>(ActivityViewModel.UiEvent.EntryClicked(there)), events)
    }

    private fun showDashboard(state: DashboardViewModel.UiState, events: MutableList<DashboardViewModel.UiEvent>) = composeRule.setContent {
        MkDocsEditorTheme { Navigator(TestScreen { DashboardScreenContent(uiState = state, onUiEvent = { events += it }) }) }
    }

    @Test
    fun `the dashboard has filters for a server that takes them, and leads to all activity`() {
        val events = mutableListOf<DashboardViewModel.UiEvent>()
        showDashboard(DashboardViewModel.UiState(feed = listOf(there), feedFiltered = true, pinsSupported = false), events)

        // everyone's changes have the external ones anyway
        composeRule.onNodeWithTag("feed-external").assertIsNotEnabled()
        composeRule.onNodeWithTag("feed-who-Me").performClick()
        composeRule.onNodeWithTag("feed-kind-${FeedKind.MOVED}").performClick()
        composeRule.onNodeWithTag("feed-all-activity").performClick()

        assertEquals(
            listOf(
                DashboardViewModel.UiEvent.FeedWhoChosen(FeedWho.Me),
                DashboardViewModel.UiEvent.FeedKindToggled(FeedKind.MOVED),
                DashboardViewModel.UiEvent.ShowAllActivityClicked,
            ),
            events,
        )
    }

    @Test
    fun `the external changes can be added to my own`() {
        val events = mutableListOf<DashboardViewModel.UiEvent>()
        showDashboard(DashboardViewModel.UiState(feedFiltered = true, feedFilters = FeedFilters(who = FeedWho.Me), pinsSupported = false), events)

        composeRule.onNodeWithTag("feed-external").performClick()
        assertEquals(listOf<DashboardViewModel.UiEvent>(DashboardViewModel.UiEvent.FeedExternalToggled), events)
    }

    @Test
    fun `a server without filters shows no filters`() {
        showDashboard(DashboardViewModel.UiState(feed = listOf(there), feedFiltered = false, pinsSupported = false), mutableListOf())
        composeRule.onNodeWithTag("feed-who-All").assertDoesNotExist()
        composeRule.onNodeWithTag("feed-all-activity").assertExists()
    }
}
