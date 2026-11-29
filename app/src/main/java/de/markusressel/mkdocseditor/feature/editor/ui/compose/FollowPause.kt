package de.markusressel.mkdocseditor.feature.editor.ui.compose

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import de.markusressel.mkdocseditor.feature.editor.domain.FOLLOW_PAUSE_MIN_MS
import de.markusressel.mkdocseditor.feature.editor.domain.nextFollowPauseMs

/**
 * Moving the view by hand only pauses following, like in the navigation of a map. So does a scroll the user asks the
 * app for, like a tap on the title: following would undo it at once.
 *
 * @param now a monotonic clock in milliseconds
 */
internal class FollowPause(private val now: () -> Long = SystemClock::uptimeMillis) {

    var paused by mutableStateOf(false)
        private set

    /** how long the pause lasts after the last move, see [nextFollowPauseMs] */
    var pauseMs = FOLLOW_PAUSE_MIN_MS
        private set

    /** counts the moves, so that a move during a pause starts its time again */
    var moves by mutableIntStateOf(0)
        private set

    private var resumedAt: Long? = null

    fun onManualMove() {
        moves++
        if (paused) return
        pauseMs = nextFollowPauseMs(pauseMs, resumedAt?.let { now() - it })
        paused = true
    }

    /** the pause is over: following goes on */
    fun resume() {
        if (!paused) return
        paused = false
        resumedAt = now()
    }
}
