package de.markusressel.mkdocseditor.feature.uploads.domain

import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.withContext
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
) {
    @Inject
    constructor(store: StagedUploadStore, owners: UploadOwners, registrations: PendingRegistrations) :
        this(store, { owners.current()?.owner }, { registrations.reset() })

    @OptIn(ExperimentalCoroutinesApi::class)
    val files: Flow<List<StagedUpload>> = store.changes.mapLatest { list ->
        val current = owner() ?: return@mapLatest emptyList()
        list.filter { it.owner == current }
    }

    /** the user tries a rejected file again */
    suspend fun retry(reservationId: String) {
        withContext(Dispatchers.IO) { store.update(reservationId) { it.retried() } } ?: return
        onRestaged()
    }

    /** the user gives a rejected file up: its link in the page stays, as the server never removes link text */
    suspend fun discard(reservationId: String) {
        withContext(Dispatchers.IO) { store.remove(reservationId) }
    }
}
