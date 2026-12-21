package de.markusressel.mkdocseditor.service

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.UUID

/** The runs of the upload on a test WorkManager, with a worker that sends until the test ends it */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
class UploadWorkTest {

    private lateinit var workManager: WorkManager
    private lateinit var work: WorkManagerUploadWork
    private val upload = CompletableDeferred<ListenableWorker.Result>()

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val workers = object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters) =
                object : CoroutineWorker(appContext, workerParameters) {
                    override suspend fun doWork() = upload.await()
                }
        }
        val configuration = Configuration.Builder().setExecutor(SynchronousExecutor()).setWorkerFactory(workers).build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, configuration)
        workManager = WorkManager.getInstance(context)
        work = WorkManagerUploadWork { workManager }
    }

    private fun infos(name: String = WorkManagerUploadWork.WORK_NAME) = workManager.getWorkInfosForUniqueWork(name).get()
    private fun state(id: UUID) = workManager.getWorkInfoById(id).get()!!.state

    /** a run that sends right now */
    private fun startRun(): UUID {
        runBlocking { work.request() }
        val id = infos().single().id
        WorkManagerTestInitHelper.getTestDriver(ApplicationProvider.getApplicationContext())!!.setAllConstraintsMet(id)
        assertEquals(WorkInfo.State.RUNNING, state(id))
        return id
    }

    @Test
    fun `triggers during an upload never cancel it, and lead to one more run`() = runBlocking {
        val running = startRun()

        repeat(5) { work.request() }

        assertEquals(WorkInfo.State.RUNNING, state(running))
        assertEquals(WorkInfo.State.BLOCKED, infos().single { it.id != running }.state)
        assertTrue(work.hasFollowUp())
    }

    @Test
    fun `changes an upload makes itself plan no other run`() = runBlocking {
        val running = startRun()

        work.requestUnlessRunning()
        work.ensure()

        assertEquals(listOf(running), infos().map { it.id })
        assertEquals(WorkInfo.State.RUNNING, state(running))
        assertFalse(work.hasFollowUp())
    }

    @Test
    fun `a trigger replaces a run that waits, so it starts at once`() = runBlocking {
        work.request()
        val waiting = infos().single().id

        work.ensure()
        assertEquals(waiting, infos().single { !it.state.isFinished }.id)

        work.request()
        val second = infos().single { !it.state.isFinished }.id
        assertNotEquals(waiting, second)

        work.requestUnlessRunning()
        assertNotEquals(second, infos().single { !it.state.isFinished }.id)
    }

    @Test
    fun `an upload out of time leaves the next start to a separate work`() = runBlocking {
        val running = startRun()

        repeat(3) { work.requestAfter(60_000) }

        assertEquals(listOf(running), infos().map { it.id })
        val retry = infos(WorkManagerUploadWork.RETRY_WORK_NAME).single { !it.state.isFinished }
        assertEquals(60_000, retry.initialDelayMillis)
    }
}
