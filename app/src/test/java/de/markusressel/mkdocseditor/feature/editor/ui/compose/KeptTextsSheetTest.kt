package de.markusressel.mkdocseditor.feature.editor.ui.compose

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme
import de.markusressel.mkdocsrestclient.sync.automerge.KeptText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.Calendar
import kotlin.test.assertEquals

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
class KeptTextsSheetTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun day(day: Int) = Calendar.getInstance().apply { set(2020, Calendar.MARCH, day, 12, 0) }.timeInMillis

    @Test
    fun `each text shows with its date and is copied by itself, sharing takes all`() {
        val typed = KeptText("page", "typed text", keptAt = day(20), typedAt = day(12))
        val kept = KeptText("page", "kept text", keptAt = day(11))
        val copied = mutableListOf<KeptText>()
        var shared = 0
        composeRule.setContent {
            MkDocsEditorTheme { KeptTextsContent(listOf(typed, kept), onCopy = { copied += it }, onShare = { shared++ }) }
        }

        composeRule.onNodeWithText("Your 2 kept versions").assertExists()
        composeRule.onNodeWithText("Typed on Mar 12", substring = true).assertExists()
        composeRule.onNodeWithText("Kept on Mar 11", substring = true).assertExists()
        composeRule.onNodeWithText("typed text").assertExists()
        composeRule.onNodeWithText("kept text").assertExists()
        composeRule.onAllNodesWithText("Copy")[1].performClick()
        assertEquals(listOf(kept), copied)
        composeRule.onNodeWithText("Share").performClick()
        assertEquals(1, shared)
    }

    @Test
    fun `the question before discarding says how many texts go`() {
        var confirmed = 0
        composeRule.setContent { MkDocsEditorTheme { DiscardKeptTextsDialog(count = 3, onConfirm = { confirmed++ }, onDismiss = {}) } }
        composeRule.onNodeWithText("Delete all 3 kept versions of this page from this device?").assertExists()
        composeRule.onNodeWithText("Discard").performClick()
        assertEquals(1, confirmed)
    }

    @Test
    fun `a whole page shows`() {
        val text = "Eine Zeile Text im Garten\n".repeat(8_000)
        composeRule.setContent { MkDocsEditorTheme { KeptTextsContent(listOf(KeptText("page", text, keptAt = 1)), onCopy = {}, onShare = {}) } }
        composeRule.onNodeWithText("Your kept version").assertExists()
        composeRule.onNodeWithText(text).assertExists()
    }
}
