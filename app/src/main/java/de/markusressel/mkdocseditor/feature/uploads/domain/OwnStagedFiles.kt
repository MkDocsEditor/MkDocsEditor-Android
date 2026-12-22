package de.markusressel.mkdocseditor.feature.uploads.domain

import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.service.StagedFilesScheduler
import de.markusressel.mkdocsrestclient.reservation.ReservationReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.withContext
import java.util.UUID
import javax.inject.Inject

/**
 * The staged files of the selected server and account. The legacy storage can hold files of several servers, and older
 * page ids are path hashes that can be the same on each of them, so nothing outside these files may be shown or changed.
 */
internal class OwnStagedFiles(
    private val store: StagedUploadStore,
    private val owner: suspend () -> UploadOwner?,
    /** a file registers again: the gate waits for it, and a run sends it now */
    private val onRestaged: suspend () -> Unit,
    /** the staged files of the selected server and account, for what the user does with one */
    private val target: suspend () -> UploadTarget?,
    private val newReservationId: () -> String = { UUID.randomUUID().toString() },
) {
    @Inject
    constructor(store: StagedUploadStore, owners: UploadOwners, scheduler: StagedFilesScheduler, wikis: BoundWikis) :
        this(store, { owners.current()?.owner }, { scheduler.sendNow() }, { wikis.current()?.uploads })

    @OptIn(ExperimentalCoroutinesApi::class)
    val files: Flow<List<StagedUpload>> = store.changes.mapLatest { list ->
        val current = owner() ?: return@mapLatest emptyList()
        list.filter { it.owner == current }
    }

    /**
     * The user tries a rejected file again. The server rejects `changed`, `foreign-reservation` and `id-exists` for the same
     * reservation id every time, so such a file registers under a new one; an own old reservation is given up.
     */
    suspend fun retry(reservationId: String) {
        val target = target() ?: return
        val store = target.store
        val current = withContext(Dispatchers.IO) { store.get(reservationId) } ?: return
        if (current.reason in NEEDS_NEW_ID) {
            val newId = newReservationId()
            withContext(Dispatchers.IO) { store.update(reservationId) { it.retried().withNewReservation(newId) } } ?: return
            // a reservation of another account can't be cancelled, and is none of ours to give up
            if (current.reason == ReservationReason.CHANGED) target.api.tryCancel(reservationId)
        } else {
            withContext(Dispatchers.IO) { store.update(reservationId) { target.withPagesOnServer(it).retried() } } ?: return
        }
        onRestaged()
    }

    /**
     * The server refuses a file for good once a page it was staged from is gone. When other pages link to it, it goes on
     * as theirs.
     */
    private fun UploadTarget.withPagesOnServer(upload: StagedUpload): StagedUpload {
        val pages = pages
        if (upload.reason != ReservationReason.PAGE_DELETED || pages == null) return upload
        val added = upload.addedLinks.filter { !pages.isGone(it.id) }
        val onServer = added.filter { pages.isOnServer(it.id) }
        if (onServer.isEmpty()) return upload.copy(addedLinks = added)
        // of several pages the server does not say which one is gone: those that may still be there learn of the file later
        val several = upload.documents.distinctBy { it.id }.size > 1
        val former = upload.documents.filter { several && pages.isOnServer(it.id) }
        return upload.copy(documents = onServer, addedLinks = (added - onServer.toSet() + former).distinct())
    }

    /** the user does not want to wait for the next try after an error: the file is due again right away */
    suspend fun tryNow(reservationId: String) {
        val store = target()?.store ?: return
        withContext(Dispatchers.IO) { store.update(reservationId) { it.recovered() } } ?: return
        onRestaged()
    }

    /**
     * The user gives a rejected file up: its link in the page stays, as the server never removes link text. The server
     * is told too, so the registration no longer counts towards its limits and no longer shows as failed to others.
     */
    suspend fun discard(reservationId: String) {
        target()?.discard(reservationId)
    }

    private companion object {
        val NEEDS_NEW_ID = setOf(ReservationReason.CHANGED, ReservationReason.FOREIGN_RESERVATION, ReservationReason.ID_EXISTS)
    }
}
