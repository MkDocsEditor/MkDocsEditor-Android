package de.markusressel.mkdocseditor.service

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import de.markusressel.mkdocseditor.feature.uploads.domain.QueuedDeletesOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.UUID

/** The runs of the queued deletes on a test WorkManager: the network is there only when a test says so */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
class QueuedDeletesWorkTest {

    private lateinit var workManager: WorkManager
    private lateinit var work: WorkManagerDeleteWork
    private var now = 1_000_000L

    /** what the run that goes on right now ends with */
    private val outcome = CompletableDeferred<QueuedDeletesOutcome>()

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val workers = object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters) =
                if (workerClassName == QueuedDeletesWorker::class.java.name) QueuedDeletesWorker(appContext, workerParameters, send = { outcome.await() }, work = work)
                else QueuedDeletesRetryWorker(appContext, workerParameters, work)
        }
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context, Configuration.Builder().setExecutor(SynchronousExecutor()).setWorkerFactory(workers).build(),
        )
        workManager = WorkManager.getInstance(context)
        work = WorkManagerDeleteWork({ workManager }, { now })
    }

    private fun main() = workManager.getWorkInfosForUniqueWork(WorkManagerDeleteWork.WORK_NAME).get()
    private fun retries() = workManager.getWorkInfosForUniqueWork(WorkManagerDeleteWork.RETRY_WORK_NAME).get()

    @Test
    fun `repeated triggers while a delete keeps failing leave one run and one retry`() = runTest {
        repeat(5) {
            work.request()
            work.requestAt(now + 60_000)
        }

        assertEquals(1, main().count { !it.state.isFinished })
        assertEquals(1, retries().count { !it.state.isFinished })
        assertEquals(60_000, retries().single { !it.state.isFinished }.initialDelayMillis)
    }

    @Test
    fun `a trigger replaces a run that waits, so it starts at once`() = runTest {
        work.request()
        val waiting = main().single().id

        work.request()

        val current = main().single { !it.state.isFinished }
        assertNotEquals(waiting, current.id)
        assertEquals(0, current.initialDelayMillis)
    }

    private fun startRun(): UUID {
        runBlocking { work.request() }
        val id = main().single().id
        WorkManagerTestInitHelper.getTestDriver(ApplicationProvider.getApplicationContext())!!.setAllConstraintsMet(id)
        assertEquals(WorkInfo.State.RUNNING, workManager.getWorkInfoById(id).get()!!.state)
        return id
    }

    private suspend fun await(id: UUID, state: WorkInfo.State) = withTimeout(10_000) {
        while (workManager.getWorkInfoById(id).get()!!.state != state) delay(10)
    }

    @Test
    fun `without a connection, the run a trigger asked for does not wait behind the next try`() = runBlocking {
        val running = startRun()
        work.request()
        val next = main().single { it.id != running }.id

        outcome.complete(QueuedDeletesOutcome.Unreachable)

        await(running, WorkInfo.State.SUCCEEDED)
        await(next, WorkInfo.State.ENQUEUED)
        assertEquals(0, main().single { it.id == next }.runAttemptCount)
    }

    @Test
    fun `without a connection and without another trigger, the run waits for its next try, also when it broke`() = runBlocking {
        val running = startRun()

        outcome.completeExceptionally(IllegalStateException("broken"))

        await(running, WorkInfo.State.ENQUEUED)
    }

    @Test
    fun `a trigger while a run ends gets a run of its own after it`() = runBlocking {
        val running = startRun()
        assertFalse(work.endRun(running))

        work.request()

        assertEquals(listOf(running), main().map { it.id })
        assertEquals(NEXT_RUN_DELAY_MS, retries().single { !it.state.isFinished }.initialDelayMillis)
    }

    @Test
    fun `when the runs can not be read, a run that may work is left alone`() = runBlocking {
        val policies = mutableListOf<ExistingWorkPolicy>()
        val runs = UniqueRuns({ throw IllegalStateException("no database") }, "work", { policies += it }, requestSoon = {})

        runs.request()

        assertEquals(listOf(ExistingWorkPolicy.KEEP), policies)
    }

    @Test
    fun `a running run is never cancelled, and gets exactly one follow-up`() {
        // a run that waits, also in the backoff after no connection: replaced, it starts at once
        assertEquals(ExistingWorkPolicy.REPLACE, policyForRequest(emptyList()))
        assertEquals(ExistingWorkPolicy.REPLACE, policyForRequest(listOf(WorkInfo.State.ENQUEUED)))
        assertEquals(ExistingWorkPolicy.REPLACE, policyForRequest(listOf(WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED)))
        assertEquals(ExistingWorkPolicy.REPLACE, policyForRequest(listOf(WorkInfo.State.SUCCEEDED)))
        // running: one follow-up, then nothing more however many triggers come
        assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, policyForRequest(listOf(WorkInfo.State.RUNNING)))
        assertNull(policyForRequest(listOf(WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED)))
    }
}

class QueuedDeletesFollowUpTest {

    private val calls = mutableListOf<String>()
    private val work = object : DeleteWork {
        override suspend fun request() { calls += "now" }
        override fun requestAt(time: Long) { calls += "at $time" }
        override suspend fun endRun(id: UUID) = error("not asked for")
    }

    @Test
    fun `a delete due already gets a run right after, one that waits gets a run when it is due`() = kotlinx.coroutines.test.runTest {
        followUp(work, nextDueAt = 1_000, now = 1_000)
        followUp(work, nextDueAt = 5_000, now = 1_000)

        assertEquals(listOf("now", "at 5000"), calls)
    }
}
