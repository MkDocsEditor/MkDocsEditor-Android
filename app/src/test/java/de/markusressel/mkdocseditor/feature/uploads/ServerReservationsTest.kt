package de.markusressel.mkdocseditor.feature.uploads

import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.ServerReservations
import de.markusressel.mkdocsrestclient.reservation.ReservationModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class ServerReservationsTest {

    private val anna = UploadOwner("wiki:443", "anna")

    @Test
    fun `everyone who asks at once shares one request, for the same server and account only`() = runTest {
        var reads = 0
        var owner = anna
        var now = 0L
        val source = ServerReservations(
            list = { reads++; Result.success(emptyList<ReservationModel>()) },
            owner = { owner },
            events = MutableSharedFlow(),
            clock = { now },
        )

        source.read()
        source.read()
        assertEquals(1, reads)

        owner = UploadOwner("wiki:443", "ben")
        assertEquals(owner, source.read().owner)
        assertEquals(2, reads)

        now = 5_000
        source.read()
        assertEquals(3, reads)
    }

    @Test
    fun `an announcement during a read or just after one is never answered with the list from before`() = runTest {
        val events = MutableSharedFlow<Unit>()
        var reads = 0
        val answer = CompletableDeferred<Unit>()
        val source = ServerReservations(
            list = {
                reads++
                if (reads == 1) answer.await()
                Result.success(emptyList<ReservationModel>())
            },
            owner = { anna },
            events = events,
            clock = { 0L },
        )
        val collecting = launch(UnconfinedTestDispatcher(testScheduler)) { source.changes.collect {} }

        // an announcement while the first read waits for its answer
        val first = launch(UnconfinedTestDispatcher(testScheduler)) { source.read() }
        events.emit(Unit)
        answer.complete(Unit)
        first.join()
        source.read()
        assertEquals(2, reads)

        // and one right after a read
        events.emit(Unit)
        source.read()
        assertEquals(3, reads)

        // without one, the read a moment ago serves
        source.read()
        assertEquals(3, reads)
        collecting.cancel()
    }

    @Test
    fun `a chunk a second makes a list every two seconds, and the last one always comes`() = runTest {
        val events = MutableSharedFlow<Unit>()
        val source = ServerReservations(
            list = { Result.success(emptyList<ReservationModel>()) },
            owner = { anna },
            events = events,
            throttleMs = 2_000,
        )
        val changes = mutableListOf<Long>()
        val collecting = launch(UnconfinedTestDispatcher(testScheduler)) {
            source.changes.collect { changes += testScheduler.currentTime }
        }

        repeat(5) {
            events.emit(Unit)
            advanceTimeBy(1_000)
        }
        advanceTimeBy(5_000)
        collecting.cancel()

        assertEquals(listOf(0L, 2_000L, 4_000L), changes)
    }
}
