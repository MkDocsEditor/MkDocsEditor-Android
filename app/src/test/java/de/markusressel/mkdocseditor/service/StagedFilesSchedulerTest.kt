package de.markusressel.mkdocseditor.service

import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.feature.uploads.FakeReservationApi
import de.markusressel.mkdocseditor.feature.uploads.FakeStagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.data.LinkingPage
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.di.uploadRetriggers
import de.markusressel.mkdocseditor.feature.uploads.domain.OwnStagedFiles
import de.markusressel.mkdocseditor.feature.uploads.domain.StagingListener
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadTarget
import de.markusressel.mkdocsrestclient.reservation.ReservationModel
import de.markusressel.mkdocsrestclient.reservation.ReservationState
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.CopyLineage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import java.io.File
import java.io.IOException
import java.util.UUID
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
        override suspend fun request() { calls += NOW }
        override fun ensure() { calls += ENSURE }
        override fun requestAfter(delayMs: Long) { calls += "after $delayMs" }
        override suspend fun endRun(id: UUID) = error("only a run ends itself")
    }

    private companion object {
        const val NOW = "now"
        const val ENSURE = "ensure"
    }

    @AfterEach
    fun cleanUp() {
        store.close()
    }

    private fun TestScope.scheduler(
        retriggers: Flow<Unit> = this@StagedFilesSchedulerTest.retriggers,
        owner: () -> UploadOwner? = { this@StagedFilesSchedulerTest.owner },
    ): StagedFilesScheduler {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        return StagedFilesScheduler(
            store = store,
            owner = { owner() },
            work = work,
            resetGate = { resets++ },
            retriggers = retriggers,
            reservationsChanged = reservationsChanged,
            listReservations = { reservations },
            io = dispatcher,
        ).also { it.start(CoroutineScope(backgroundScope.coroutineContext + dispatcher)) }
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

        assertEquals(setOf(ENSURE), work.calls.toSet())
    }

    @Test
    fun `a rejected file the user tries again asks for a run, also one after a run that is past it`() = runTest {
        stage("a", StagedState.Rejected, reason = "invalid-name")
        val scheduler = scheduler()
        val files = OwnStagedFiles(
            store, { owner }, { scheduler.sendNow() }, { UploadTarget(owner, store, FakeReservationApi(), { _, _, _ -> true }) },
        )
        work.calls.clear()

        files.retry("a")

        assertTrue(NOW in work.calls)
        assertEquals(1, resets)
    }

    @Test
    fun `files of a page with a new lineage ask for a run, also one after a run that is past them`() = runTest {
        val linked = stage("a", StagedState.Registered)
        store.update(linked.reservationId) { it.copy(documents = listOf(LinkingPage("page", "actor-1", "index.md", "a"))) }
        val scheduler = scheduler()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val listener = StagingListener(
            listener = object : AutomergeDocumentSyncManager.Listener {}, documentId = "page", 
            onNewLineage = { lineage, _ -> store.onLineageChanged(owner, "page", lineage) }, onNewActor = { false },
            onRestaged = { scheduler.sendNow() }, scope = CoroutineScope(backgroundScope.coroutineContext + dispatcher), io = dispatcher,
        )
        work.calls.clear()

        listener.onLineageChanged(CopyLineage("actor-2", "e2"))

        assertTrue(NOW in work.calls)
        assertEquals(1, resets)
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
    fun `back on a wiki, its files do not wait behind the next try for the wiki before`() = runTest {
        val scopes = MutableSharedFlow<Unit>()
        var selected: UploadOwner? = owner
        stage("a")
        scheduler(retriggers = uploadRetriggers(emptyFlow<Unit>(), emptyFlow<Unit>(), scopes), owner = { selected })
        val stagedHere = store.get("a")!!

        // the other wiki has no files of its own here, and its server does not answer
        selected = UploadOwner("other:443", "anna")
        store.remove("a")
        scopes.emit(Unit)
        work.calls.clear()

        selected = owner
        store.add(stagedHere, content = "a".toByteArray())
        assertEquals(listOf(ENSURE), work.calls, "the file is known, so the run in its waiting time is kept")
        scopes.emit(Unit)
        assertEquals(NOW, work.calls.last())
    }

    @Test
    fun `a new network, session or wiki each starts the files that wait`() = runTest {
        val sources = List(3) { MutableSharedFlow<Int>() }
        var triggers = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            uploadRetriggers(sources[0], sources[1], sources[2]).collect { triggers++ }
        }

        sources.forEach { it.emit(1) }

        assertEquals(3, triggers)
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
