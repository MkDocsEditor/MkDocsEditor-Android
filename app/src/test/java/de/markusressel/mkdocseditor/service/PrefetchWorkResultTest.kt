package de.markusressel.mkdocseditor.service

import androidx.work.ListenableWorker
import de.markusressel.mkdocseditor.storage.PrefetchOutcome
import kotlin.test.Test
import kotlin.test.assertEquals

class PrefetchWorkResultTest {

    @Test
    fun `only failed downloads are tried again, a few times`() {
        assertEquals(ListenableWorker.Result.retry(), PrefetchOutcome.SomeFailed.toWorkResult(0))
        assertEquals(ListenableWorker.Result.success(), PrefetchOutcome.SomeFailed.toWorkResult(MAX_PREFETCH_ATTEMPTS - 1))
        for (outcome in listOf(PrefetchOutcome.Complete, PrefetchOutcome.Full, PrefetchOutcome.Skipped)) {
            assertEquals(ListenableWorker.Result.success(), outcome.toWorkResult(0), outcome.name)
        }
    }
}
