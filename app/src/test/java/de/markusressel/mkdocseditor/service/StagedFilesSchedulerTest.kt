package de.markusressel.mkdocseditor.service

import androidx.work.ListenableWorker
import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.feature.uploads.FakeStagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocsrestclient.reservation.ReservationModel
import de.markusressel.mkdocsrestclient.reservation.ReservationState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class StagedFilesSchedulerTest {

    private val owner = UploadOwner("wiki:443", "anna")
    private val store = FakeStagedUploadStore()
    private val work = FakeUploadWork()
    private val retriggers = MutableSharedFlow<Unit>()
    private val reservationsChanged = MutableSharedFlow<Unit>()
    private var reservations: Result<List<ReservationModel>, FuelError> = Result.success(emptyList())
    private var resets = 0

    private class FakeUploadWork : UploadWork {
        val calls = mutableListOf<String>()
        var followUp = false
        override suspend fun request() { calls += NOW }
        override suspend fun requestUnlessRunning() { calls += UNLESS_RUNNING }
        override fun ensure() { calls += ENSURE }
        override fun requestAfter(delayMs: Long) { calls += "after $delayMs" }
        override suspend fun hasFollowUp() = followUp
    }

    private companion object {
        const val NOW = "now"
        const val UNLESS_RUNNING = "unless running"
        const val ENSURE = "ensure"
    }

    @AfterEach
    fun cleanUp() {
        store.close()
    }

    private fun TestScope.scheduler(): StagedFilesScheduler {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        return StagedFilesScheduler(
            store = store,
            owner = { owner },
            work = work,
            resetGate = { resets++ },
            retriggers = retriggers,
            reservationsChanged = reservationsChanged,
            listReservations = { reservations },
            io = dispatcher,
        ).also { it.start(kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + dispatcher)) }
    }

    private fun stage(id: String, state: StagedState = StagedState.Staged, reason: String? = null): StagedUpload =
        store.add(StagedUpload(reservationId = id, owner = owner, path = id, sha256 = "", size = 0, mimeType = "image/png", state = state, reason = reason), content = id.toByteArray())

    @Test
    fun `a new file asks for a run, also one after a run that is past it`() = runTest {
        scheduler()

        stage("a")
        stage("b")

        assertEquals(listOf(NOW, NOW), work.calls)
    }

    @Test
    fun `files a run stages again do not ask for another run after it`() = runTest {
        stage("full", StagedState.Rejected, reason = "quota")
        stage("lost", StagedState.Registered)
        scheduler()
        work.calls.clear()

        store.update("full") { it.restaged() }
        store.update("lost") { it.restaged() }

        assertEquals(setOf(UNLESS_RUNNING), work.calls.toSet())
    }

    @Test
    fun `try now asks for a run at once`() = runTest {
        stage("a", StagedState.Registered)
        val scheduler = scheduler()
        work.calls.clear()

        scheduler.sendNow()

        assertEquals(listOf(NOW), work.calls)
        assertEquals(1, resets)
    }

    @Test
    fun `registered files keep a run that waits`() = runTest {
        stage("a", StagedState.Registered)

        scheduler()

        assertEquals(listOf(ENSURE), work.calls)
    }

    @Test
    fun `a new network or session resets the gate and starts the files that wait at once`() = runTest {
        stage("rejected", StagedState.Rejected, reason = "too-large")
        scheduler()

        retriggers.emit(Unit)
        assertEquals(1, resets)
        assertTrue(work.calls.isEmpty(), "a file rejected for good does not wait for the server")

        stage("full", StagedState.Rejected, reason = "quota")
        work.calls.clear()
        retriggers.emit(Unit)
        assertEquals(listOf(NOW), work.calls)
    }

    @Test
    fun `the server's reservations re-key registered files by reservation id, and expired ones register again`() = runTest {
        stage("moved", StagedState.Registered)
        stage("expired", StagedState.Registered)
        stage("staged")
        scheduler()
        work.calls.clear()
        reservations = Result.success(
            listOf(
                ReservationModel("moved", path = "neu/moved", id = "id-neu", state = ReservationState.REGISTERED),
                ReservationModel("expired", path = "expired", id = "id-expired", state = ReservationState.EXPIRED),
                ReservationModel("staged", path = "elsewhere", id = "id-elsewhere", state = ReservationState.REGISTERED),
            )
        )

        reservationsChanged.emit(Unit)

        assertEquals("neu/moved", store.get("moved")!!.finalPath)
        assertEquals("id-neu", store.get("moved")!!.finalId)
        assertEquals(StagedState.Staged, store.get("expired")!!.state)
        assertEquals(1, store.get("expired")!!.revision)
        assertEquals(null, store.get("staged")!!.finalPath, "only registered files follow the list")
        assertTrue(NOW in work.calls)
    }

    @Test
    fun `without an answer of the server nothing changes`() = runTest {
        stage("a", StagedState.Registered)
        scheduler()
        reservations = Result.error(FuelError.wrap(IOException("no network")))

        reservationsChanged.emit(Unit)

        assertEquals(null, store.get("a")!!.finalPath)
        assertEquals(StagedState.Registered, store.get("a")!!.state)
    }

    @Test
    fun `a run out of time is followed by a fresh one, after it ended`() = runTest {
        scheduler().continueLater()

        assertEquals(listOf("after 1000"), work.calls)
    }

    @Test
    fun `a failed run waits for its next try, unless a trigger during it asked for another one`() = runTest {
        assertEquals(ListenableWorker.Result.retry(), retryOrFollowUp(work))

        work.followUp = true
        assertEquals(ListenableWorker.Result.success(), retryOrFollowUp(work))
    }

    @Test
    fun `the start sweeps what a cancel or a crash left`() = runTest {
        val kept = stage("a")
        val stray = File(store.directory, "0".repeat(64)).apply { writeText("x") }
        val temporary = File(store.directory, ".cancelled.tmp").apply { writeText("x") }

        scheduler()

        assertFalse(stray.exists())
        assertFalse(temporary.exists())
        assertTrue(store.bytesOf(kept).isFile)
    }
}
