package de.markusressel.mkdocseditor.feature.uploads.domain

import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.ConnectGate
import de.markusressel.mkdocsrestclient.sync.automerge.CopyLineage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The gate of a page's websocket: the files this device staged on the page's server are registered before the link
 * text of the page reaches the server. Signed out as another account, nothing waits.
 */
internal fun stagingGate(owner: () -> CurrentOwner, registrations: PendingRegistrations) = ConnectGate {
    val current = owner()
    if (current.maySend) registrations.awaitRegistered(current.owner)
}

/** keeps the pages of staged files up to date, the server rewrites only links of the actor it knows */
internal class StagingListener(
    private val listener: AutomergeDocumentSyncManager.Listener,
    /** follows moves of the page */
    documentId: String,
    /** the server and account of the page's copy */
    private val owner: () -> UploadOwner,
    private val store: StagedUploadStore,
    /** files have to register again: the gate waits for them, and a run sends them now */
    private val onRestaged: suspend () -> Unit,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : AutomergeDocumentSyncManager.Listener by listener {

    @Volatile
    private var currentDocumentId: String = documentId

    override fun onLineageChanged(lineage: CopyLineage) {
        listener.onLineageChanged(lineage)
        val documentId = currentDocumentId
        scope.launch {
            try {
                if (withContext(io) { store.onLineageChanged(owner(), documentId, lineage) }) onRestaged()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e) { "Could not give the staged files of $documentId the new actor" }
            }
        }
    }

    override fun onDocumentRenamed(oldDocumentId: String, newDocumentId: String) {
        currentDocumentId = newDocumentId
        listener.onDocumentRenamed(oldDocumentId, newDocumentId)
        scope.launch(io) {
            try {
                store.onDocumentRenamed(owner(), oldDocumentId, newDocumentId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e) { "Could not follow the move of $oldDocumentId in the staged files" }
            }
        }
    }
}
