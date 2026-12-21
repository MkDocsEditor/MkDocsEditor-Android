package de.markusressel.mkdocseditor.feature.uploads

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Modifier
import androidx.test.ext.junit.runners.AndroidJUnit4
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.Navigator
import androidx.compose.runtime.Composable
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme
import de.markusressel.mkdocseditor.feature.uploads.data.KeptVersion
import de.markusressel.mkdocseditor.feature.uploads.data.LinkingSource
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceNotice
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceNoticeKind
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceTarget
import de.markusressel.mkdocseditor.feature.uploads.data.ServerVersion
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.NoticeDetails
import de.markusressel.mkdocseditor.feature.uploads.domain.VersionDetails
import de.markusressel.mkdocseditor.feature.uploads.domain.uploadsBadgeOf
import de.markusressel.mkdocseditor.feature.uploads.ui.ShownNotice
import de.markusressel.mkdocseditor.feature.uploads.ui.compose.NoticeChoice
import de.markusressel.mkdocseditor.feature.uploads.ui.compose.ReplaceNoticeCard
import de.markusressel.mkdocseditor.feature.uploads.ui.compose.UploadsScreenContent
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

private class ShownScreen(private val content: @Composable () -> Unit) : Screen {
    @Composable
    override fun Content() = content()
}

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36], qualifiers = "w411dp-h891dp")
class ReplaceNoticeCardTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val owner = UploadOwner("wiki:443", "anna")
    private val mine = ServerVersion("m", "garten/beet-2.jpg", "a", 2_000_000, 1)
    private val both = ReplaceNotice(
        1, owner, ReplaceNoticeKind.KeptBoth, "garten/beet.jpg", mine, other = ServerVersion("o", "garten/beet.jpg", "b", 1_000_000, 2), changedBy = "Bob",
    )
    private val choices = mutableListOf<NoticeChoice>()
    private val opened = mutableListOf<String>()

    private fun show(notice: ShownNotice) = composeRule.setContent {
        MkDocsEditorTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) { ReplaceNoticeCard(notice, onChoice = { choices += it }, onOpenPage = { opened += it }) }
        }
    }

    @Test
    fun `two versions show who made them, where they are used, and what each choice does`() {
        val pages = listOf(LinkingSource("p1", "garten/index.md"), LinkingSource("p2", "keller.md"))
        show(ShownNotice(both, NoticeDetails(VersionDetails(emptyList()), VersionDetails(pages), "Pixel 8")))

        composeRule.onNodeWithText("You, Pixel 8").assertIsDisplayed()
        composeRule.onNodeWithText("Bob").assertIsDisplayed()
        composeRule.onNodeWithText("The 2 pages linking beet.jpg will show your version, and the copy beet-2.jpg goes.").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("The pages keep showing beet.jpg, yours stays as beet-2.jpg.").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("keller").performScrollTo().performClick()
        listOf("notice-use-mine", "notice-keep", "notice-discard-mine").forEach { composeRule.onNodeWithTag(it).performScrollTo().performClick() }

        assertEquals(listOf("p2"), opened)
        assertEquals(listOf(NoticeChoice.UseMine, NoticeChoice.Keep, NoticeChoice.DiscardMine), choices)
    }

    @Test
    fun `a file the wiki had before is not offered for deletion`() {
        show(ShownNotice(both.copy(mineShared = true)))

        composeRule.onNodeWithTag("notice-discard-mine").assertDoesNotExist()
        composeRule.onNodeWithText("Pages linking beet.jpg will show your version. The wiki had it already as garten/beet-2.jpg, that file stays.")
            .performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `a file brought back can stay or go again, also before its details are known`() {
        show(ShownNotice(both.copy(kind = ReplaceNoticeKind.Recreated, other = null)))

        composeRule.onNodeWithText("beet.jpg is back").assertIsDisplayed()
        listOf("notice-keep", "notice-delete-again").forEach { composeRule.onNodeWithTag(it).performScrollTo().performClick() }

        assertEquals(listOf(NoticeChoice.Keep, NoticeChoice.DeleteAgain), choices)
    }

    @Test
    fun `the uploads screen lists notices, and says where a new version goes`() {
        val upload = StagedUpload(
            "u", owner, "garten/beet.jpg", "a", 1, "image/jpeg", state = StagedState.Registered, finalPath = "garten/beet-2.jpg",
            replace = ReplaceTarget("o", "b"), keptBoth = KeptVersion("o", "garten/beet.jpg", "b", 1, 1),
        )
        composeRule.setContent {
            MkDocsEditorTheme {
                Navigator(ShownScreen {
                    UploadsScreenContent(
                        uploads = listOf(upload), onBack = {}, onRetry = {}, onTryNow = {}, onDiscard = {}, onSaveElsewhere = {}, onOpenPage = {},
                        notices = listOf(ShownNotice(both)), onNoticeChoice = { _, choice -> choices += choice },
                    )
                })
            }
        }

        composeRule.onNodeWithTag("replace-notice-1").assertIsDisplayed()
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("upload-u"))
        composeRule.onNodeWithText("New version of beet.jpg").assertIsDisplayed()
        composeRule.onNodeWithText("Someone changed the file meanwhile. Both versions are kept, yours as beet-2.jpg.").assertIsDisplayed()
        composeRule.onNodeWithText("No page links to it.").assertDoesNotExist()
    }

    @Test
    fun `a notice counts as something the user can decide`() {
        val badge = uploadsBadgeOf(emptyList(), notices = 2)!!
        assertEquals(2, badge.count)
        assertEquals(2, badge.failed)
    }
}
