package de.markusressel.mkdocseditor.service

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The runs of the queued deletes on a test WorkManager: the network is never there, so nothing runs */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
class QueuedDeletesWorkTest {

    private lateinit var workManager: WorkManager
    private lateinit var work: WorkManagerDeleteWork
    private var now = 1_000_000L

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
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
    }

    @Test
    fun `a delete due already gets a run right after, one that waits gets a run when it is due`() = kotlinx.coroutines.test.runTest {
        followUp(work, nextDueAt = 1_000, now = 1_000)
        followUp(work, nextDueAt = 5_000, now = 1_000)

        assertEquals(listOf("now", "at 5000"), calls)
    }
}
