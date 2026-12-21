package de.markusressel.mkdocseditor.feature.uploads

import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFiles
import de.markusressel.mkdocseditor.feature.uploads.domain.ReservationsRead
import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.result.Result
import kotlinx.coroutines.test.TestScope
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingState
import de.markusressel.mkdocseditor.feature.uploads.domain.toPendingFile
import de.markusressel.mkdocsrestclient.reservation.ReservationModel
import de.markusressel.mkdocsrestclient.reservation.ReservationReason
import de.markusressel.mkdocsrestclient.reservation.ReservationState
import de.markusressel.mkdocsrestclient.reservation.ReservationUploaderModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class PendingFilesTest {

    private val owner = UploadOwner("wiki:443", "anna")

    private fun staged(id: String, state: StagedState = StagedState.Staged, reason: String? = null, received: Long = 0, finalPath: String? = null) =
        StagedUpload(
            reservationId = id, owner = owner, path = "garten/$id.jpg", sha256 = "", size = 100, mimeType = "image/jpeg",
            state = state, reason = reason, received = received, finalPath = finalPath,
        )

    private fun reservation(id: String, state: String, type: String? = "resource", reason: String? = null) = ReservationModel(
        reservationId = id, type = type, path = "garten/$id.jpg", state = state, size = 200, received = 50,
        mimeType = "image/jpeg", uploader = ReservationUploaderModel(displayName = "Ben"), device = "Pixel 8", reason = reason,
    )

    @Test
    fun `others' registrations show while they wait, failed or expired, finished ones not`() {
        assertEquals(PendingState.Waiting, reservation("a", ReservationState.REGISTERED).toPendingFile()?.state)
        assertEquals(PendingState.Waiting, reservation("a", ReservationState.RECEIVING).toPendingFile()?.state)
        assertEquals(PendingState.Failed, reservation("a", ReservationState.REJECTED).toPendingFile()?.state)
        assertEquals(PendingState.Expired, reservation("a", ReservationState.EXPIRED).toPendingFile()?.state)
        assertNull(reservation("a", ReservationState.DONE).toPendingFile())
        assertNull(reservation("a", ReservationState.CANCELLED).toPendingFile())
        assertNull(reservation("a", ReservationState.REGISTERED, type = "document").toPendingFile())
    }

    @Test
    fun `a registration of someone else says who uploads it, from where, and how far it is`() {
        val file = reservation("a", ReservationState.RECEIVING).toPendingFile()!!

        assertEquals("Ben", file.uploader)
        assertEquals("Pixel 8", file.device)
        assertEquals(0.25f, file.progress)
        assertEquals("a.jpg", file.name)
    }

    @Test
    fun `an own file shows where the server put it, and fails only when the user has to act`() {
        val bytes = File("x")
        assertEquals("garten/rose-1.jpg", staged("rose", StagedState.Registered, finalPath = "garten/rose-1.jpg").toPendingFile(bytes).path)
        assertEquals(PendingState.Failed, staged("a", StagedState.Rejected, ReservationReason.TOO_LARGE).toPendingFile(bytes).state)
        // the server holds too many right now: the file waits, it registers again on its own
        assertEquals(PendingState.Waiting, staged("a", StagedState.Rejected, ReservationReason.QUOTA).toPendingFile(bytes).state)
        // the page links to the requested path until the server's rewrite of the link syncs
        assertEquals("garten/rose.jpg", staged("rose", StagedState.Registered, finalPath = "garten/rose-1.jpg").toPendingFile(bytes).requestedPath)
        assertNull(staged("rose", StagedState.Registered, finalPath = "garten/rose.jpg").toPendingFile(bytes).requestedPath)
        // bytes of an earlier registration don't count before the new one
        assertEquals(0, staged("a", StagedState.Staged, received = 40).toPendingFile(bytes).received)
        assertEquals(40, staged("a", StagedState.Registered, received = 40).toPendingFile(bytes).received)
    }

    private fun TestScope.pendingFiles(
        own: MutableStateFlow<List<StagedUpload>> = MutableStateFlow(emptyList()),
        owners: MutableStateFlow<UploadOwner?> = MutableStateFlow(owner),
        refreshes: MutableSharedFlow<Unit>,
        read: suspend () -> ReservationsRead,
    ) = PendingFiles(
        own = own,
        bytesOf = { File(it.reservationId) },
        owners = owners,
        refreshes = refreshes,
        read = read,
        scope = backgroundScope,
    ).also { pending -> backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { pending.files.collect {} } }

    @Test
    fun `own files come first and once, the server's list is read again on its events`() = runTest {
        val own = MutableStateFlow(listOf(staged("mine")))
        val refreshes = MutableSharedFlow<Unit>()
        var listed = listOf(reservation("mine", ReservationState.RECEIVING), reservation("bens", ReservationState.REGISTERED))
        var reads = 0
        val pending = pendingFiles(own = own, refreshes = refreshes, read = { reads++; ReservationsRead(owner, Result.success(listed)) })

        val first = pending.files.first { it.size == 2 }
        assertEquals(listOf("mine" to true, "bens" to false), first.map { it.reservationId to it.own })

        listed = listed + reservation("carlas", ReservationState.REJECTED)
        refreshes.emit(Unit)
        assertEquals(listOf("mine", "bens", "carlas"), pending.files.first { it.size == 3 }.map { it.reservationId })
        assertEquals(2, reads)
    }

    @Test
    fun `a screen that comes back starts with the last list of the same server`() = runTest {
        val refreshes = MutableSharedFlow<Unit>()
        val answer = CompletableDeferred<Unit>()
        var reads = 0
        val pending = PendingFiles(
            own = MutableStateFlow(emptyList()),
            bytesOf = { File(it.reservationId) },
            owners = MutableStateFlow(owner),
            refreshes = refreshes,
            read = {
                // the second read, when the screen comes back, takes its time
                if (++reads == 2) answer.await()
                ReservationsRead(owner, Result.success(listOf(reservation("bens", ReservationState.REGISTERED))))
            },
            scope = backgroundScope,
        )
        val watching = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { pending.files.collect {} }
        pending.files.first { it.size == 1 }
        watching.cancel()
        advanceTimeBy(10_000)

        val seen = mutableListOf<List<String>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { pending.files.collect { seen += it.map { f -> f.reservationId } } }
        testScheduler.runCurrent()

        assertEquals(2, reads)
        assertEquals(listOf("bens"), seen.last())
        answer.complete(Unit)
    }

    @Test
    fun `when the list can't be read the last one stays`() = runTest {
        val refreshes = MutableSharedFlow<Unit>()
        var answer: Result<List<ReservationModel>, FuelError> = Result.success(listOf(reservation("bens", ReservationState.REGISTERED)))
        val pending = pendingFiles(refreshes = refreshes, read = { ReservationsRead(owner, answer) })
        pending.files.first { it.size == 1 }

        answer = Result.error(FuelError.wrap(java.io.IOException("offline")))
        refreshes.emit(Unit)

        assertEquals(listOf("bens"), pending.files.value.map { it.reservationId })
    }

    @Test
    fun `another server or account starts without the last one's list, also when its list can't be read`() = runTest {
        val refreshes = MutableSharedFlow<Unit>()
        val owners = MutableStateFlow<UploadOwner?>(owner)
        val other = UploadOwner("other:443", "anna")
        val pending = pendingFiles(owners = owners, refreshes = refreshes, read = {
            val current = owners.value
            if (current == owner) ReservationsRead(current, Result.success(listOf(reservation("bens", ReservationState.REGISTERED))))
            else ReservationsRead(current, Result.error(FuelError.wrap(java.io.IOException("offline"))))
        })
        pending.files.first { it.size == 1 }

        owners.value = other
        testScheduler.runCurrent()

        assertEquals(emptyList(), pending.files.value)
    }

    @Test
    fun `a list read for the server selected before is not shown for the new one`() = runTest {
        val refreshes = MutableSharedFlow<Unit>()
        val owners = MutableStateFlow<UploadOwner?>(UploadOwner("other:443", "anna"))
        // the read started for the previous server
        val pending = pendingFiles(owners = owners, refreshes = refreshes, read = {
            ReservationsRead(owner, Result.success(listOf(reservation("bens", ReservationState.REGISTERED))))
        })

        refreshes.emit(Unit)
        testScheduler.runCurrent()

        assertEquals(emptyList(), pending.files.value)
    }
}
