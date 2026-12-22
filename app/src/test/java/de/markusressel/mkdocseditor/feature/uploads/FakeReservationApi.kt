package de.markusressel.mkdocseditor.feature.uploads

import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.fuel.core.Response
import com.github.kittinunf.fuel.core.requests.DefaultBody
import com.github.kittinunf.result.Result
import de.markusressel.mkdocsrestclient.reservation.HttpStatusException
import de.markusressel.mkdocsrestclient.reservation.ReservationApi
import de.markusressel.mkdocsrestclient.reservation.ReservationContentAnswer
import de.markusressel.mkdocsrestclient.reservation.ReservationItemModel
import de.markusressel.mkdocsrestclient.reservation.ReservationModel
import de.markusressel.mkdocsrestclient.reservation.ReservationRequestModel
import de.markusressel.mkdocsrestclient.reservation.ReservationResponseModel
import de.markusressel.mkdocsrestclient.reservation.ReservationResultModel
import de.markusressel.mkdocsrestclient.reservation.ReservationState
import de.markusressel.mkdocsrestclient.resource.ResourceModel
import java.io.File
import java.io.IOException
import java.net.URL
import java.util.Date

/**
 * The reservations API of the backend in memory: registrations reserve the path as requested, chunks must start where
 * the server is, and the last one checks nothing but the size
 */
internal class FakeReservationApi : ReservationApi {
    /** every registration call, with its items */
    val registrations = mutableListOf<List<ReservationItemModel>>()

    /** every chunk: reservation id, offset and length */
    val chunks = mutableListOf<Triple<String, Long, Long>>()

    /** the bytes the server has of each reservation */
    val received = mutableMapOf<String, Long>()

    /** answers a registration instead of the default ("registered" at the requested path, with what was received) */
    var register: (suspend (ReservationItemModel) -> ReservationResultModel)? = null

    /** reservation ids the server leaves out of its results */
    var dropResults: Set<String> = emptySet()

    /** fails a chunk with this HTTP status, or without an answer for 0; null sends it */
    var chunkFailure: ((reservationId: String, offset: Long) -> Int?)? = null

    /** fails the whole registration call with this HTTP status, or without an answer for 0 */
    var registrationFailure: ((List<ReservationItemModel>) -> Int?)? = null

    /** fails the whole registration call with this error */
    var failure: FuelError? = null

    /** called before a chunk is taken; an answer replaces the server's own */
    var onChunk: (suspend (reservationId: String, offset: Long, length: Long) -> ReservationContentAnswer?)? = null

    /** a chunk fails without an answer */
    var unreachable = false

    override suspend fun registerReservations(request: ReservationRequestModel): Result<ReservationResponseModel, FuelError> {
        registrations += request.items
        failure?.let { return Result.error(it) }
        registrationFailure?.invoke(request.items)?.let { status -> return Result.error(errorOf(status)) }
        return Result.success(ReservationResponseModel(request.items.filter { it.reservationId !in dropResults }.map { item ->
            register?.invoke(item) ?: ReservationResultModel(
                reservationId = item.reservationId,
                state = ReservationState.REGISTERED,
                path = item.path,
                id = "id-${item.path}",
                received = received[item.reservationId] ?: 0,
            )
        }))
    }

    override suspend fun listReservations(): Result<List<ReservationModel>, FuelError> = Result.success(emptyList())

    override suspend fun sendReservationContent(
        reservationId: String,
        file: File,
        offset: Long,
        length: Long,
        totalSize: Long,
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit,
    ): Result<ReservationContentAnswer, FuelError> {
        if (unreachable) return Result.error(FuelError.wrap(IOException("no network")))
        chunks += Triple(reservationId, offset, length)
        chunkFailure?.invoke(reservationId, offset)?.let { status -> return Result.error(errorOf(status)) }
        onChunk?.invoke(reservationId, offset, length)?.let { return Result.success(it) }
        if (unreachable) return Result.error(FuelError.wrap(IOException("no network")))
        val have = received[reservationId] ?: 0
        if (offset != have) return Result.success(ReservationContentAnswer.WrongOffset(have))
        onProgress(length, length)
        val now = offset + length
        received[reservationId] = now
        return Result.success(
            if (now >= totalSize) ReservationContentAnswer.Done(resource(reservationId, totalSize))
            else ReservationContentAnswer.Received(now)
        )
    }

    /** every cancelled reservation */
    val cancelled = mutableListOf<String>()

    /** the hash sent with each cancel, null for an own reservation */
    val cancelledWithHash = mutableMapOf<String, String?>()

    /** cancelling fails without an answer */
    var cancelUnreachable = false

    /** the server answers the cancel of these reservations with an error */
    val cancelRefused = mutableSetOf<String>()

    override suspend fun cancelReservation(reservationId: String, sha256: String?): Result<Unit, FuelError> {
        if (cancelUnreachable) return Result.error(FuelError.wrap(IOException("no network")))
        if (reservationId in cancelRefused) return Result.error(errorOf(403))
        cancelled += reservationId
        cancelledWithHash[reservationId] = sha256
        return Result.success(Unit)
    }

    fun resource(reservationId: String, size: Long) =
        ResourceModel(type = "resource", id = "id-$reservationId", name = "$reservationId.bin", filesize = size, modtime = Date(0))

    companion object {
        fun errorOf(status: Int, reason: String? = null): FuelError =
            if (status == 0) FuelError.wrap(IOException("no network"))
            else FuelError.wrap(
                HttpStatusException(status),
                Response(
                    URL("http://localhost/reservations/"),
                    statusCode = status,
                    body = DefaultBody.from({ """{"code": "bad-request", "message": "no", "details": {"reason": ${reason?.let { "\"$it\"" }}}}""".byteInputStream() }, null),
                ),
            )
    }
}
