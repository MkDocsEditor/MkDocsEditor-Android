package de.markusressel.mkdocseditor.feature.uploads

import androidx.work.ExistingWorkPolicy
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDelete
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDeleteState
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.service.QueuedDeletesScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class QueuedDeletesSchedulerTest {

    private val anna = UploadOwner("wiki:443", "anna")
    private val store = FakeQueuedDeleteStore()
    // the check for waiting deletes runs on Dispatchers.IO
    private val enqueued = java.util.concurrent.CopyOnWriteArrayList<ExistingWorkPolicy>()
    private val retriggers = MutableSharedFlow<Unit>()
    private val scheduler = QueuedDeletesScheduler(store, owner = { anna }, work = { policy, delay -> enqueued += policy.also { assertEquals(0, delay) } }, retriggers = retriggers)

    private fun delete(resourceId: String) = QueuedDelete(
        owner = anna, resourceId = resourceId, path = "$resourceId.jpg", name = "$resourceId.jpg", sha256 = null,
        modtime = Date(1), filesize = 1, seenPages = null,
    )

    @Test
    fun `a new delete starts the work, the worker's own changes do not`() = runTest {
        scheduler.start(kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)))

        val first = store.add(delete("r1"))
        assertEquals(1, enqueued.size)

        store.update(first) { it.failed(0) }
        store.update(first) { it.copy(state = QueuedDeleteState.MoreLinks) }
        assertEquals(1, enqueued.size, "starting it again would cancel the run that made these changes")

        store.add(delete("r2"))
        assertEquals(2, enqueued.size)
        assertTrue(enqueued.all { it == ExistingWorkPolicy.APPEND_OR_REPLACE }, "a new trigger must not cancel a running run")

        // the user deletes it anyway: due again
        store.update(first) { it.deletedAnyway() }
        assertEquals(3, enqueued.size)
    }

    @Test
    fun `a new network starts the work only while deletes wait`() = runTest {
        scheduler.start(kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)))

        retriggers.emit(Unit)
        assertEquals(0, enqueued.size)

        store.add(delete("r1"))
        retriggers.emit(Unit)
        withContext(Dispatchers.Default) { withTimeout(5_000) { while (enqueued.size < 2) delay(10) } }
        assertEquals(2, enqueued.size)
    }
}
