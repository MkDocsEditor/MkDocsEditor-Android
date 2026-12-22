package de.markusressel.mkdocseditor.feature.uploads.domain

import com.github.ajalt.timberkt.Timber
import com.github.kittinunf.fuel.core.FuelError
import de.markusressel.mkdocsrestclient.reservation.ReservationItemModel
import de.markusressel.mkdocsrestclient.reservation.ReservationRequestModel
import de.markusressel.mkdocsrestclient.reservation.ReservationResponseModel
import de.markusressel.mkdocsrestclient.reservation.ReservationResultModel
import com.github.kittinunf.result.Result
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException

/** something to register, with its item for the request */
internal class RegistrationEntry<T>(val value: T, val item: ReservationItemModel)

/**
 * Registers a list of things in calls of `POST /reservations/`, so that one the server can't take never keeps the others
 * from it (docs/offline-resources.md section 5 of the backend)
 */
internal class RegistrationBatches<T>(
    private val send: suspend (ReservationRequestModel) -> Result<ReservationResponseModel, FuelError>,
    private val device: () -> String?,
    /** the answer about one */
    private val apply: suspend (T, ReservationResultModel) -> Unit,
    /** the server had an error with this one: it waits before it registers again */
    private val failed: (T) -> Unit,
    /** the server refused the call with only this one in it, for good */
    private val refuse: (T, FuelError) -> Unit,
    /** the answers that refuse a call and don't change when it is repeated */
    private val refusedCall: Set<Int>,
) {
    /** a batch that did not go through ends it: the next one would only meet the same */
    suspend fun registerAll(batches: Iterable<List<RegistrationEntry<T>>>): RegistrationOutcome {
        for (batch in batches) {
            val outcome = register(batch)
            if (outcome !is RegistrationOutcome.Registered) return outcome
        }
        return RegistrationOutcome.Registered
    }

    private suspend fun register(batch: List<RegistrationEntry<T>>): RegistrationOutcome {
        val error = send(ReservationRequestModel(device(), batch.map { it.item })).fold(
            success = {
                apply(batch, it.results)
                return RegistrationOutcome.Registered
            },
            failure = { it },
        )
        val status = error.response.statusCode
        if (status == 401) return RegistrationOutcome.SignedOut
        if (status >= 500 && status !in PendingRegistrations.SERVER_UNAVAILABLE) {
            // an error of the server with these items: one of them may cause it, so it must not keep the others
            // from the server. Halves until a single one is left, which waits like after any other error
            Timber.e(error) { "The server failed the registration of ${batch.size} items: $status" }
            if (batch.size > 1) return registerAll(batch.chunked((batch.size + 1) / 2))
            failed(batch.single().value)
            return RegistrationOutcome.Registered
        }
        if (status !in refusedCall) {
            // without an answer, or with a server that is down or busy: nothing is about a single item
            return RegistrationOutcome.Failed(error, answered = status > 0 && status !in PendingRegistrations.SERVER_UNAVAILABLE)
        }
        // a malformed item or a body above the limit refuses the whole call: registered one by one, a bad
        // item only rejects itself and never keeps the others from the server
        Timber.e(error) { "The server refused a registration of ${batch.size} items: $status" }
        if (batch.size > 1) return registerAll(batch.chunked(1))
        refuse(batch.single().value, error)
        return RegistrationOutcome.Registered
    }

    /** the results are in the order of the items: one about a malformed item may not even carry its reservation id */
    private suspend fun apply(batch: List<RegistrationEntry<T>>, results: List<ReservationResultModel>) {
        if (results.size != batch.size) Timber.w { "${batch.size} items registered, ${results.size} results" }
        batch.zip(results).forEach { (entry, result) ->
            if (result.reservationId != entry.item.reservationId) {
                Timber.w { "The result for ${entry.item.reservationId} names ${result.reservationId}" }
            }
            apply(entry.value, result)
        }
        // one without a result would be registered again at every connect: it waits like after an error
        batch.drop(results.size).forEach { missing ->
            Timber.e { "The server gave no result for ${missing.item.reservationId}" }
            failed(missing.value)
        }
    }
}

/**
 * Whether the request did not reach any server: no address, no route, or the connection was refused. The client streams
 * the body, so it can't repeat a request on its own once the body went out: the error is always about the first try.
 */
internal fun FuelError.provesNothingWasSent(): Boolean = generateSequence<Throwable>(this) { it.cause }.take(10)
    .any { it is UnknownHostException || it is NoRouteToHostException || it is ConnectException }
