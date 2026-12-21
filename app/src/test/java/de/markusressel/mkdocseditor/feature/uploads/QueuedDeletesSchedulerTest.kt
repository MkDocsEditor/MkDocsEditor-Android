package de.markusressel.mkdocseditor.feature.uploads

import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDelete
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDeleteState
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.service.DeleteWork
import de.markusressel.mkdocseditor.service.QueuedDeletesScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class QueuedDeletesSchedulerTest {

    private val anna = UploadOwner("wiki:443", "anna")
    private val store = FakeQueuedDeleteStore()
    private val enqueued = mutableListOf<String>()
    private val retriggers = MutableSharedFlow<Unit>()
    private val work = object : DeleteWork {
        override suspend fun request() { enqueued += "now" }
        override fun requestAt(time: Long) { enqueued += "at $time" }
        override suspend fun endRun(id: java.util.UUID) = error("only a run ends itself")
    }

    private fun TestScope.startScheduler() {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        QueuedDeletesScheduler(store, owner = { anna }, work = work, retriggers = retriggers, io = dispatcher)
            .start(CoroutineScope(backgroundScope.coroutineContext + dispatcher))
    }

    private fun delete(resourceId: String) = QueuedDelete(
        owner = anna, resourceId = resourceId, path = "$resourceId.jpg", name = "$resourceId.jpg", sha256 = null,
        modtime = Date(1), filesize = 1, seenPages = null,
    )

    @Test
    fun `a new delete starts the work, the worker's own changes do not`() = runTest {
        startScheduler()

        val first = store.add(delete("r1"))
        assertEquals(1, enqueued.size)

        store.update(first) { it.failed(0) }
        store.update(first) { it.copy(state = QueuedDeleteState.MoreLinks) }
        assertEquals(1, enqueued.size, "starting it again would cancel the run that made these changes")

        store.add(delete("r2"))
        assertEquals(2, enqueued.size)

        // the user deletes it anyway: due again
        store.update(first) { it.deletedAnyway() }
        assertEquals(3, enqueued.size)
    }

    @Test
    fun `a new network starts the work only while deletes wait`() = runTest {
        startScheduler()

        retriggers.emit(Unit)
        assertEquals(0, enqueued.size)

        store.add(delete("r1"))
        retriggers.emit(Unit)
        assertEquals(2, enqueued.size)
    }
}
