package de.markusressel.mkdocseditor.feature.common.ui.compose.topbar

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocseditor.feature.avatar.data.ProfileBadge
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
class ProfileActionTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `the button shows the own account and opens the profile`() {
        var clicks = 0
        composeRule.setContent {
            MaterialTheme {
                ProfileAction(
                    badge = ProfileBadge(name = "Markus", username = "markus", color = "#1971C2", avatar = null),
                    onClick = { clicks++ },
                )
            }
        }
        composeRule.onNodeWithText("M").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Account").performClick()
        assertEquals(1, clicks)
    }
}
