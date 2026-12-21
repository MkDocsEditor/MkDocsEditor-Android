package de.markusressel.mkdocseditor.feature.uploads.domain

import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.reservation.ReservationApi
import de.markusressel.mkdocsrestclient.reservation.ReservationReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.withContext
import java.util.UUID
import javax.inject.Inject

/**
 * The staged files of the selected server and account. The legacy storage can hold files of several servers, and page
 * ids are path hashes that are the same on each of them, so nothing outside these files may be shown or changed.
 */
internal class OwnStagedFiles(
    private val store: StagedUploadStore,
    private val owner: suspend () -> UploadOwner?,
    /** a file registers again: the gate waits for it */
    private val onRestaged: suspend () -> Unit,
    private val api: ReservationApi,
    private val newReservationId: () -> String = { UUID.randomUUID().toString() },
) {
    @Inject
    constructor(store: StagedUploadStore, owners: UploadOwners, registrations: PendingRegistrations, restClient: IMkDocsRestClient) :
        this(store, { owners.current()?.owner }, { registrations.reset() }, restClient)

    @OptIn(ExperimentalCoroutinesApi::class)
    val files: Flow<List<StagedUpload>> = store.changes.mapLatest { list ->
        val current = owner() ?: return@mapLatest emptyList()
        list.filter { it.owner == current }
    }

    /**
     * The user tries a rejected file again. The server rejects `changed` and `foreign-reservation` for the same
     * reservation id every time, so such a file registers under a new one; an own old reservation is given up.
     */
    suspend fun retry(reservationId: String) {
        val current = withContext(Dispatchers.IO) { store.get(reservationId) } ?: return
        if (current.reason in NEEDS_NEW_ID) {
            val newId = newReservationId()
            withContext(Dispatchers.IO) { store.update(reservationId) {
                // the server decides the path of the new registration anew
                it.retried().copy(reservationId = newId, finalPath = null, finalId = null, received = 0)
            } } ?: return
            // a reservation of another account can't be cancelled, and is none of ours to give up
            if (current.reason == ReservationReason.CHANGED) cancelOnServer(reservationId)
        } else {
            withContext(Dispatchers.IO) { store.update(reservationId) { it.retried() } } ?: return
        }
        onRestaged()
    }

    /** the user does not want to wait for the next try after an error: the file is due again right away */
    suspend fun tryNow(reservationId: String) {
        withContext(Dispatchers.IO) { store.update(reservationId) { it.recovered() } } ?: return
        onRestaged()
    }

    /**
     * The user gives a rejected file up: its link in the page stays, as the server never removes link text. The server
     * is told too, so the registration no longer counts towards its limits and no longer shows as failed to others.
     */
    suspend fun discard(reservationId: String) {
        withContext(Dispatchers.IO) { store.remove(reservationId) } ?: return
        cancelOnServer(reservationId)
    }

    /** best effort: offline the registration stays on the server until it expires */
    private suspend fun cancelOnServer(reservationId: String) {
        api.cancelReservation(reservationId).fold(
            success = { },
            failure = { error -> Timber.w(error) { "Could not cancel the reservation $reservationId on the server" } },
        )
    }

    private companion object {
        val NEEDS_NEW_ID = setOf(ReservationReason.CHANGED, ReservationReason.FOREIGN_RESERVATION)
    }
}
