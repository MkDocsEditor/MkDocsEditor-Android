package de.markusressel.mkdocseditor.feature.editor

import de.markusressel.mkdocseditor.feature.editor.ui.CodeEditorViewModel.Following
import de.markusressel.mkdocseditor.feature.editor.ui.CodeEditorViewModel.UiState
import de.markusressel.mkdocseditor.feature.editor.ui.compose.FollowPause
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FollowPauseTest {

    private var now = 0L
    private val pause = FollowPause { now }

    @Test
    fun `a move pauses following for 5 seconds, and a move soon after it resumed doubles the pause up to 40`() {
        pause.onManualMove()
        assertTrue(pause.paused)
        assertEquals(5_000, pause.pauseMs)

        val expected = listOf(10_000L, 20_000L, 40_000L, 40_000L)
        for (pauseMs in expected) {
            now += pause.pauseMs
            pause.resume()
            now += 3_000
            pause.onManualMove()
            assertEquals(pauseMs, pause.pauseMs)
        }
    }

    @Test
    fun `a move long after following resumed pauses for 5 seconds again`() {
        pause.onManualMove()
        now += 5_000
        pause.resume()
        now += 3_000
        pause.onManualMove()
        assertEquals(10_000, pause.pauseMs)

        now += 10_000
        pause.resume()
        now += 10_000
        pause.onManualMove()
        assertEquals(5_000, pause.pauseMs)
    }

    @Test
    fun `a move during a pause starts its time again but does not make it longer`() {
        pause.onManualMove()
        now += 2_000
        val moves = pause.moves
        pause.onManualMove()

        assertTrue(pause.paused)
        assertEquals(5_000, pause.pauseMs)
        assertEquals(moves + 1, pause.moves)
    }

    @Test
    fun `resuming without a pause changes nothing`() {
        pause.resume()
        now += 3_000
        pause.onManualMove()
        assertEquals(5_000, pause.pauseMs)
        assertFalse(FollowPause { now }.paused)
    }

    @Test
    fun `someone who may edit can start editing while following, and a reader can not`() {
        val following = UiState(following = Following("i", "anna"), readOnlyEditorShown = true, canEdit = true)
        assertTrue(following.editFabVisible)
        assertFalse(following.copy(canEdit = false).editFabVisible)
        // a read-only editor of a join link, without following, keeps its way to edit as before
        assertFalse(following.copy(following = null).editFabVisible)
        assertFalse(following.copy(editModeActive = true).editFabVisible)
        assertTrue(UiState(canEdit = true).editFabVisible)
    }
}
