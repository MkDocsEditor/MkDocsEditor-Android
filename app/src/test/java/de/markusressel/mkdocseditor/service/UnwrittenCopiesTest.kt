package de.markusressel.mkdocseditor.service

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class UnwrittenCopiesTest {

    @Test
    fun `copies are written again when the app goes to the background, and after a while`() = runTest {
        val foreground = MutableStateFlow(true)
        var tries = 0
        UnwrittenCopies(foreground, write = { tries++ }, io = EmptyCoroutineContext).start(backgroundScope)
        runCurrent()
        assertEquals(1, tries)

        foreground.value = false
        runCurrent()
        assertEquals(2, tries)

        advanceTimeBy(2 * UnwrittenCopies.INTERVAL_MS + 1)
        assertEquals(4, tries)
    }
}
