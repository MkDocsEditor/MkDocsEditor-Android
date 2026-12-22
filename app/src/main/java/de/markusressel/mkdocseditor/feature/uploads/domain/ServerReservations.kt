package de.markusressel.mkdocseditor.feature.uploads.domain

import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.ServerEvents
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocsrestclient.reservation.ReservationModel
import de.markusressel.mkdocsrestclient.sync.events.ServerEvent
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The server's list of reservations as read for one server and account
 *
 * @param owner the server and account it was read for, null without a selected server
 */
internal data class ReservationsRead(
    val owner: UploadOwner?,
    val result: Result<List<ReservationModel>, FuelError>,
)

/**
 * The one source of `GET /reservations/` on this device. Each chunk an uploader sends makes the server announce
 * `reservations-changed` (at most once a second), so the announcements are thinned out, and the pending files of the
 * screens and the uploader's own follow-up share one request.
 */
@Singleton
internal class ServerReservations(
    /** the list of the server of [owner], read as that account */
    private val list: suspend (UploadOwner?) -> Result<List<ReservationModel>, FuelError>,
    private val owner: suspend () -> UploadOwner?,
    events: Flow<Unit>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val throttleMs: Long = THROTTLE_MS,
) {
    @Inject
    constructor(wikis: BoundWikis, owners: UploadOwners, serverEvents: ServerEvents) : this(
        list = { owner ->
            val wiki = wikis.current()
            if (wiki != null && wiki.owner == owner) wiki.client.listReservations()
            else Result.error(FuelError.wrap(IOException("Another server or account was selected meanwhile")))
        },
        owner = { owners.current()?.owner },
        events = serverEvents.resyncOn(ServerEvent.ReservationsChanged::class, ServerEvent.TreeChanged::class),
    )

    /** a new list is due: at once, then at most once per [throttleMs]; the last announcement always comes through */
    val changes: Flow<Unit> = flow {
        // counted before the throttle: a read that started before an event is not reused after it
        events.onEach { generation.incrementAndGet() }.conflate().collect {
            emit(Unit)
            delay(throttleMs)
        }
    }

    private val mutex = Mutex()
    private val generation = AtomicLong()
    private var last: Last? = null

    /** a read, with when it started and how many announcements had come by then */
    private class Last(val startedAt: Long, val generation: Long, val read: ReservationsRead)

    /**
     * The list; one read a moment ago for the same server and account serves everyone who asks now, as long as no
     * announcement came since it started
     */
    suspend fun read(): ReservationsRead = mutex.withLock {
        val current = owner()
        last?.let {
            if (it.read.owner == current && it.generation == generation.get() && clock() - it.startedAt < FRESH_MS) {
                return@withLock it.read
            }
        }
        val startedAt = clock()
        val startedGeneration = generation.get()
        ReservationsRead(current, list(current)).also { last = Last(startedAt, startedGeneration, it) }
    }

    private companion object {
        const val THROTTLE_MS = 2_000L
        const val FRESH_MS = 1_000L
    }
}
