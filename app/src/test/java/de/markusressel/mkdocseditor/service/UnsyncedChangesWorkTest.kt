package de.markusressel.mkdocseditor.service

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import de.markusressel.mkdocseditor.feature.editor.domain.CopyOfPage
import de.markusressel.mkdocseditor.feature.editor.domain.OpenDocuments
import de.markusressel.mkdocseditor.feature.editor.domain.TooLargeCopies
import de.markusressel.mkdocseditor.feature.uploads.data.PageKind
import de.markusressel.mkdocseditor.feature.uploads.data.PageState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPage
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocsrestclient.reservation.ReservationReason
import de.markusressel.mkdocsrestclient.sync.automerge.KeptText
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.StoredDocument
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The runs that upload the edits made offline, on a test WorkManager: the network is there only when a test says so */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
class UnsyncedChangesWorkTest {

    private lateinit var workManager: WorkManager
    private lateinit var work: WorkManagerUnsyncedChangesWork

    /** what the run that goes on right now ends with */
    private val outcome = CompletableDeferred<UploadUnsyncedChanges.Result>()

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val workers = object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters) =
                if (workerClassName == UnsyncedChangesWorker::class.java.name) UnsyncedChangesWorker(appContext, workerParameters, { outcome.await() }, work)
                else UnsyncedChangesRetryWorker(appContext, workerParameters, work)
        }
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context, Configuration.Builder().setExecutor(SynchronousExecutor()).setWorkerFactory(workers).build(),
        )
        workManager = WorkManager.getInstance(context)
        work = WorkManagerUnsyncedChangesWork { workManager }
    }

    private fun runs() = workManager.getWorkInfosForUniqueWork(WorkManagerUnsyncedChangesWork.WORK_NAME).get()

    private fun startRun(): UUID {
        work.ensure()
        val id = runs().single().id
        WorkManagerTestInitHelper.getTestDriver(ApplicationProvider.getApplicationContext())!!.setAllConstraintsMet(id)
        assertEquals(WorkInfo.State.RUNNING, workManager.getWorkInfoById(id).get()!!.state)
        return id
    }

    private suspend fun await(id: UUID, state: WorkInfo.State) = withTimeout(10_000) {
        while (workManager.getWorkInfoById(id).get()!!.state != state) delay(10)
    }

    @Test
    fun `a run asked for while one works for the wiki before follows it at once, also when that one has no connection`() = runBlocking {
        val running = startRun()
        work.request()
        work.request()
        val next = runs().single { it.id != running }.id

        outcome.complete(UploadUnsyncedChanges.Result.TryAgainLater)

        await(running, WorkInfo.State.SUCCEEDED)
        await(next, WorkInfo.State.ENQUEUED)
        assertEquals(0, runs().single { it.id == next }.runAttemptCount)
    }

    @Test
    fun `a run that breaks does not take the one after it along`() = runBlocking {
        val running = startRun()
        work.request()
        val next = runs().single { it.id != running }.id

        outcome.completeExceptionally(IllegalStateException("broken"))

        await(running, WorkInfo.State.SUCCEEDED)
        await(next, WorkInfo.State.ENQUEUED)
    }

    @Test
    fun `without a connection and without another request, the run waits for its next try`() = runBlocking {
        val running = startRun()

        outcome.complete(UploadUnsyncedChanges.Result.TryAgainLater)

        await(running, WorkInfo.State.ENQUEUED)
        assertEquals(1, runs().size)
    }

    @Test
    fun `text of a deleted page is sent once the server has the page again`() = runBlocking {
        val copies = Copies()
        fun page(state: PageState, reason: String? = null) =
            StagedPage("rose", UploadOwner("wiki:443", "anna"), PageKind.Page, "rose.md", state, reason)
        val records = MutableStateFlow(listOf(page(PageState.Rejected, ReservationReason.PAGE_DELETED)))
        val scheduler = UnsyncedChangesScheduler(copies, PendingUploads(copies, OpenDocuments(), TooLargeCopies()), work, pagesBack(records))
        val job = CoroutineScope(Dispatchers.Default + Job())
        try {
            copies.unsyncedIds.value = setOf("rose")
            scheduler.start(job)
            withTimeout(10_000) { while (runs().isEmpty() || records.subscriptionCount.value == 0) delay(10) }
            // the page is deleted, so the run has nothing to do
            val before = runs().single().id
            outcome.complete(UploadUnsyncedChanges.Result.Finished)
            WorkManagerTestInitHelper.getTestDriver(ApplicationProvider.getApplicationContext())!!.setAllConstraintsMet(before)
            await(before, WorkInfo.State.SUCCEEDED)

            records.value = listOf(page(PageState.Done))

            withTimeout(10_000) { while (runs().none { it.id != before }) delay(10) }
        } finally {
            job.cancel()
        }
    }

    /** the copies of the selected wiki, only [unsyncedIds] matters */
    private class Copies : LocalDocumentStore {
        override val unsyncedIds = MutableStateFlow(emptySet<String>())
        override val unregisteredIds = MutableStateFlow(emptySet<String>())
        override fun load(documentId: String): StoredDocument? = null
        override fun save(documentId: String, document: StoredDocument) = Unit
        override fun ids() = emptyList<String>()
        override fun keepAside(documentId: String) = Unit
        override fun discard(documentId: String) = Unit
        override fun keepText(text: KeptText) = Unit
        override fun keptTexts(documentId: String) = emptyList<KeptText>()
        override fun discardKeptTexts(documentId: String, only: List<KeptText>?) = Unit
    }

    @Test
    fun `edits in the wiki selected now do not sit out the waiting time of a run for the wiki before`() = runBlocking {
        val copies = Copies()
        val copiesScanned = MutableSharedFlow<Unit>()
        val scheduler = UnsyncedChangesScheduler(copies, PendingUploads(copies, OpenDocuments(), TooLargeCopies()), work, copiesScanned)
        val job = CoroutineScope(Dispatchers.Default + Job())
        try {
            copies.unsyncedIds.value = setOf("in-a")
            scheduler.start(job)
            withTimeout(10_000) { while (runs().isEmpty() || copiesScanned.subscriptionCount.value == 0) delay(10) }
            val waiting = runs().single().id

            // the user selects B: its edits are known, then the scan ends
            copies.unsyncedIds.value = setOf("in-b")
            delay(100)
            assertEquals("a changed list alone keeps the run", waiting, runs().single { !it.state.isFinished }.id)
            copiesScanned.emit(Unit)

            withTimeout(10_000) { while (runs().single { !it.state.isFinished }.id == waiting) delay(10) }
            assertNotEquals(waiting, runs().single { !it.state.isFinished }.id)

            // a wiki without edits needs none
            copies.unsyncedIds.value = emptySet()
            delay(100)
            val last = runs().single { !it.state.isFinished }.id
            copiesScanned.emit(Unit)
            delay(200)
            assertTrue(runs().any { it.id == last && !it.state.isFinished })
        } finally {
            job.cancel()
        }
    }

    @Test
    fun `a page open in the wiki before does not hold back the edits of the page with the same id`() = runBlocking {
        val before = Copies().also { it.unsyncedIds.value = setOf("index") }
        val selected = Copies().also { it.unsyncedIds.value = setOf("index") }
        val open = OpenDocuments().also {
            it.take(object : OpenDocuments.Holder {
                override val isEditor get() = true
                override suspend fun letGo() = Unit
                override fun onFree() = Unit
            }, CopyOfPage(before, "index"))
        }
        val tooLarge = TooLargeCopies().also { it.set(CopyOfPage(before, "index"), true) }

        val pending = PendingUploads(selected, open, tooLarge)

        assertEquals(setOf("index"), pending.current())
        assertEquals(emptySet<String>(), pending.of(before))
    }

    @Test
    fun `the text of a page the server does not know goes with its registration, not through a connection`() {
        val copies = Copies().also {
            it.unsyncedIds.value = setOf("index", "new")
            it.unregisteredIds.value = setOf("new")
        }

        assertEquals(setOf("index"), PendingUploads(copies, OpenDocuments(), TooLargeCopies()).of(copies))
    }
}
