package de.markusressel.mkdocseditor.service

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import de.markusressel.mkdocseditor.feature.uploads.FakeStagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.FakeReservationApi
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadTarget
import de.markusressel.mkdocseditor.feature.uploads.domain.SendStagedFiles
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID
import kotlin.test.fail

/** The runs of the real workers on a test WorkManager, with an upload that goes on until the test ends it */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
class UploadWorkTest {

    /** the time of the test: the workers go on when [settle] lets them, and nothing waits for the real time */
    private val dispatcher = StandardTestDispatcher()

    private lateinit var workManager: WorkManager
    private lateinit var work: WorkManagerUploadWork
    private val driver get() = WorkManagerTestInitHelper.getTestDriver(ApplicationProvider.getApplicationContext())!!

    private val store = FakeStagedUploadStore()
    private val target = UploadTarget(UploadOwner("wiki:443", "anna"), store, FakeReservationApi(), { _, _, _ -> true })

    /** the uploads in the order they start */
    private val uploads = Channel<CompletableDeferred<SendStagedFiles.Result>>(Channel.UNLIMITED)

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val workers = object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters) =
                when (workerClassName) {
                    StagedFilesWorker::class.java.name -> StagedFilesWorker(
                        appContext, workerParameters,
                        target = { target },
                        send = { CompletableDeferred<SendStagedFiles.Result>().also { uploads.send(it) }.await() },
                        work = work,
                    )
                    else -> StagedFilesRetryWorker(appContext, workerParameters, work)
                }
        }
        val configuration = Configuration.Builder().setExecutor(SynchronousExecutor())
            .setWorkerCoroutineContext(dispatcher).setWorkerFactory(workers).build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, configuration)
        workManager = WorkManager.getInstance(context)
        work = WorkManagerUploadWork({ workManager }, io = dispatcher)
    }

    private fun infos(name: String = WorkManagerUploadWork.WORK_NAME) = workManager.getWorkInfosForUniqueWork(name).get()
    private fun state(id: UUID) = workManager.getWorkInfoById(id).get()!!.state

    /** a run that sends right now */
    private suspend fun startRun(): UUID {
        work.request()
        val id = infos().single().id
        driver.setAllConstraintsMet(id)
        assertState(id, WorkInfo.State.RUNNING)
        return id
    }

    /** Lets the workers and the main thread go on until both wait. Each can have something for the other. */
    private fun settle() = repeat(5) {
        dispatcher.scheduler.runCurrent()
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** the upload of the run that was started last */
    private fun nextUpload(): CompletableDeferred<SendStagedFiles.Result> {
        settle()
        return uploads.tryReceive().getOrNull() ?: fail("no upload started")
    }

    private fun assertState(id: UUID, state: WorkInfo.State) {
        settle()
        assertEquals(state, state(id))
    }

    /** WorkManager forgets the last try on the main thread, a bit after its end is recorded; until then it starts no other */
    private fun startNextTry(id: UUID) {
        settle()
        driver.setAllConstraintsMet(id)
        assertState(id, WorkInfo.State.RUNNING)
    }

    private fun unfinishedRetry() = infos(WorkManagerUploadWork.RETRY_WORK_NAME).singleOrNull { !it.state.isFinished }

    @Test
    fun `triggers during an upload never cancel it, and lead to one more run`() = runTest(dispatcher) {
        val running = startRun()

        repeat(5) { work.request() }

        assertEquals(WorkInfo.State.RUNNING, state(running))
        assertEquals(WorkInfo.State.BLOCKED, infos().single { it.id != running }.state)
        assertTrue(work.endRun(running))
    }

    @Test
    fun `changes an upload makes itself plan no other run`() = runTest(dispatcher) {
        val running = startRun()

        work.ensure()

        assertEquals(listOf(running), infos().map { it.id })
        assertEquals(WorkInfo.State.RUNNING, state(running))
        assertFalse(work.endRun(running))
    }

    @Test
    fun `a trigger replaces a run that waits, so it starts at once`() = runTest(dispatcher) {
        work.request()
        val waiting = infos().single().id

        work.ensure()
        assertEquals(waiting, infos().single { !it.state.isFinished }.id)

        work.request()
        val second = infos().single { !it.state.isFinished }.id
        assertNotEquals(waiting, second)
    }

    @Test
    fun `an upload out of time leaves the next start to a separate work`() = runTest(dispatcher) {
        val running = startRun()

        repeat(3) { work.requestAfter(60_000) }

        assertEquals(listOf(running), infos().map { it.id })
        val retry = infos(WorkManagerUploadWork.RETRY_WORK_NAME).single { !it.state.isFinished }
        assertEquals(60_000, retry.initialDelayMillis)
    }

    @Test
    fun `the run a trigger asked for starts after an upload that fails, broken or without an answer`() = runTest(dispatcher) {
        for (end in listOf<(CompletableDeferred<SendStagedFiles.Result>) -> Unit>(
            { it.completeExceptionally(IllegalStateException("broken")) },
            { it.complete(SendStagedFiles.Result.TryAgainLater) },
        )) {
            val running = startRun()
            work.request()
            val next = infos().single { it.state == WorkInfo.State.BLOCKED }.id

            end(nextUpload())

            assertState(running, WorkInfo.State.SUCCEEDED)
            assertState(next, WorkInfo.State.ENQUEUED)
            driver.setAllConstraintsMet(next)
            nextUpload().complete(SendStagedFiles.Result.Finished)
            assertState(next, WorkInfo.State.SUCCEEDED)
        }
    }

    @Test
    fun `an upload that fails without another trigger waits for its next try`() = runTest(dispatcher) {
        val running = startRun()

        nextUpload().completeExceptionally(IllegalStateException("broken"))

        assertState(running, WorkInfo.State.ENQUEUED)
        assertEquals(1, infos().single().runAttemptCount)
    }

    @Test
    fun `a trigger while a run ends does not wait behind its next try`() = runTest(dispatcher) {
        val running = startRun()
        assertFalse(work.endRun(running))

        work.request()

        assertEquals("nothing may wait behind the run", listOf(running), infos().map { it.id })
        assertEquals(NEXT_RUN_DELAY_MS, unfinishedRetry()!!.initialDelayMillis)

        // the run is recorded as waiting for its next try, then the trigger replaces it
        nextUpload().complete(SendStagedFiles.Result.TryAgainLater)
        assertState(running, WorkInfo.State.ENQUEUED)
        val retry = unfinishedRetry()!!.id
        driver.setInitialDelayMet(retry)
        assertState(retry, WorkInfo.State.SUCCEEDED)
        val next = infos().single { !it.state.isFinished }
        assertNotEquals(running, next.id)
        assertEquals(0, next.runAttemptCount)
    }

    @Test
    fun `a next try of the same run takes triggers like any other`() = runTest(dispatcher) {
        val running = startRun()
        nextUpload().complete(SendStagedFiles.Result.TryAgainLater)
        assertState(running, WorkInfo.State.ENQUEUED)

        startNextTry(running)
        nextUpload()
        work.request()

        assertEquals(WorkInfo.State.BLOCKED, infos().single { it.id != running }.state)
        assertNull(unfinishedRetry())
    }

    @Test
    fun `an upload out of time plans the next start only if no trigger did`() = runTest(dispatcher) {
        val running = startRun()
        nextUpload().complete(SendStagedFiles.Result.GoOn)
        assertState(running, WorkInfo.State.SUCCEEDED)
        val retry = unfinishedRetry()!!.id
        driver.setInitialDelayMet(retry)
        assertState(retry, WorkInfo.State.SUCCEEDED)

        val second = infos().single { !it.state.isFinished }.id
        driver.setAllConstraintsMet(second)
        work.request()
        nextUpload().complete(SendStagedFiles.Result.GoOn)
        assertState(second, WorkInfo.State.SUCCEEDED)
        assertNull(unfinishedRetry())
        assertEquals(1, infos().count { !it.state.isFinished })
    }
}
