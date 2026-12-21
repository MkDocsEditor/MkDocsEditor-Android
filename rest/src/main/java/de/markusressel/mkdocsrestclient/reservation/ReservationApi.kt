package de.markusressel.mkdocsrestclient.reservation

import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.fuel.core.Method
import com.github.kittinunf.fuel.core.Response
import com.github.kittinunf.result.Result
import de.markusressel.mkdocsrestclient.RequestKind
import de.markusressel.mkdocsrestclient.RequestManager
import de.markusressel.mkdocsrestclient.moshi
import de.markusressel.mkdocsrestclient.reference.ApiErrorModel
import de.markusressel.mkdocsrestclient.resource.ResourceModel
import com.squareup.moshi.Types
import timber.log.Timber
import java.io.File
import java.io.IOException

/**
 * Files, pages and folders created on this device reach the server through reservations: they are registered first,
 * and files send their bytes afterwards, in chunks that can resume. See docs/offline-resources.md of the backend.
 */
interface ReservationApi {

    /** `POST /reservations/`: at most [MAX_ITEMS_PER_REGISTRATION] items, the results come in the same order */
    suspend fun registerReservations(request: ReservationRequestModel): Result<ReservationResponseModel, FuelError>

    /** `GET /reservations/`: the file registrations of everyone that are not finished, or finished a short while ago */
    suspend fun listReservations(): Result<List<ReservationModel>, FuelError>

    /**
     * `PUT /reservations/{reservationId}/content/`: sends [length] bytes of [file] from [offset] on, as part of a file
     * of [totalSize] bytes. Cancelling the coroutine ends the transfer.
     *
     * @param onProgress the bytes of this chunk sent so far and its length, on a network thread
     * @return how the server took it; only a request without an answer, `401` and errors of the server (`5xx`) fail
     */
    suspend fun sendReservationContent(
        reservationId: String,
        file: File,
        offset: Long,
        length: Long,
        totalSize: Long,
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): Result<ReservationContentAnswer, FuelError>

    /**
     * `DELETE /reservations/{reservationId}/`: gives a file up; also fine when it is gone already
     *
     * @param sha256 the hash of the file, lowercase hex: lets this account cancel a file another account registered,
     * because only a device that has the bytes knows it. Null for an own reservation.
     */
    suspend fun cancelReservation(reservationId: String, sha256: String? = null): Result<Unit, FuelError>

    companion object {
        const val MAX_ITEMS_PER_REGISTRATION = 100
    }
}

class ReservationApiImpl(
    private val requestManager: RequestManager,
) : ReservationApi {

    override suspend fun registerReservations(request: ReservationRequestModel): Result<ReservationResponseModel, FuelError> =
        requestManager.doJsonRequest(url = "/reservations/", method = Method.POST, jsonData = request)

    override suspend fun listReservations(): Result<List<ReservationModel>, FuelError> =
        requestManager.doRequest<String>(url = "/reservations/", method = Method.GET).fold(
            success = { body ->
                try {
                    Result.success(parseReservationList(body))
                } catch (e: Exception) {
                    Result.error(FuelError.wrap(e))
                }
            },
            failure = { Result.error(it) },
        )

    override suspend fun sendReservationContent(
        reservationId: String,
        file: File,
        offset: Long,
        length: Long,
        totalSize: Long,
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit,
    ): Result<ReservationContentAnswer, FuelError> {
        // without a range the server starts the file again from the first byte
        val headers = mapOf("Content-Range" to "bytes $offset-${offset + length - 1}/$totalSize")
        return requestManager.putFileRange("/reservations/$reservationId/content/", file, offset, length, headers, onProgress)
            .fold(
                success = { response -> contentAnswerOf(response) },
                failure = { Result.error(it) },
            )
    }

    override suspend fun cancelReservation(reservationId: String, sha256: String?): Result<Unit, FuelError> =
        requestManager.answer(
            "/reservations/$reservationId/" + (sha256?.let { "?sha256=$it" } ?: ""),
            Method.DELETE,
            RequestKind.LongAction,
        ).fold(
            success = { response ->
                when (response.statusCode) {
                    in 200..299, 404 -> Result.success(Unit)
                    else -> Result.error(FuelError.wrap(HttpStatusException(response.statusCode), response))
                }
            },
            failure = { Result.error(it) },
        )
}

/** an answer that is an error, wrapped as the failure of a request */
class HttpStatusException(val statusCode: Int) : IOException("HTTP $statusCode")

/** the `details.reason` of a `409` to a chunk that did not start where the server is */
private const val CONFLICT_OFFSET = "offset"

/** the bytes of the file the server has, from the header of a `204` or a `HEAD` */
internal const val HEADER_RESERVATION_RECEIVED = "Reservation-Received"

internal fun contentAnswerOf(response: Response): Result<ReservationContentAnswer, FuelError> {
    val status = response.statusCode
    val error by lazy { ApiErrorModel.parse(response.data) }
    return when {
        status == 204 -> {
            val received = response.header(HEADER_RESERVATION_RECEIVED).firstOrNull()?.trim()?.toLongOrNull()
                ?: return Result.error(FuelError.wrap(IOException("The server did not say how much it received"), response))
            Result.success(ReservationContentAnswer.Received(received))
        }

        status == 200 || status == 201 -> try {
            // 201 to the chunk that completed the file; repeated, it is 200
            Result.success(doneAnswerOf(String(response.data, Charsets.UTF_8)).copy(created = status == 201))
        } catch (e: Exception) {
            Result.error(FuelError.wrap(e, response))
        }

        // every conflict says what the server has, only `offset` means: go on from there
        status == 409 && error?.details?.received != null && error?.details?.reason == CONFLICT_OFFSET ->
            Result.success(ReservationContentAnswer.WrongOffset(error!!.details!!.received!!))

        status == 422 -> {
            // the only 422 of this route; the reason says it as well
            Timber.w("The server refused a file: ${error?.code} ${error?.details?.reason} ${error?.message}")
            Result.success(ReservationContentAnswer.HashMismatch)
        }

        // not signed in, or a problem of the server that a later try can get past
        status == 401 || status == 408 || status == 429 || status >= 500 ->
            Result.error(FuelError.wrap(HttpStatusException(status), response))

        else -> Result.success(
            ReservationContentAnswer.Refused(status, error?.code, error?.details?.reason, error?.message)
        )
    }
}

/**
 * The body of a finished file: the resource, or the reservation's result (state `done`) when the file has left the
 * tree meanwhile. Only the result has a `reservationId`.
 */
internal fun doneAnswerOf(body: String): ReservationContentAnswer.Done {
    val fields = moshi.adapter(Map::class.java).fromJson(body) ?: throw IOException("No body in the answer")
    return if (fields.containsKey("reservationId")) {
        val result = moshi.adapter(ReservationResultModel::class.java).fromJson(body)
            ?: throw IOException("No result in the answer")
        ReservationContentAnswer.Done(resource = result.resource, result = result)
    } else {
        val resource = moshi.adapter(ResourceModel::class.java).fromJson(body)
            ?: throw IOException("No resource in the answer")
        ReservationContentAnswer.Done(resource)
    }
}

/** The list is an array; an object that holds it under `reservations` is read too */
internal fun parseReservationList(body: String): List<ReservationModel> {
    val listType = Types.newParameterizedType(List::class.java, ReservationModel::class.java)
    val trimmed = body.trimStart()
    return if (trimmed.startsWith("[")) {
        moshi.adapter<List<ReservationModel>>(listType).fromJson(trimmed).orEmpty()
    } else {
        moshi.adapter(ReservationListModel::class.java).fromJson(trimmed)?.reservations.orEmpty()
    }
}

@com.squareup.moshi.JsonClass(generateAdapter = true)
internal data class ReservationListModel(
    val reservations: List<ReservationModel> = emptyList(),
)
