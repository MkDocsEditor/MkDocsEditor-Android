package de.markusressel.mkdocseditor.feature.editor.domain

import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.BackendServerConfig
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.websocketBaseUrl
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingRegistrations
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadOwners
import de.markusressel.mkdocsrestclient.AuthorizationProvider
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.ConnectGate
import de.markusressel.mkdocsrestclient.sync.automerge.CopyLineage
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.SyncedDocument
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

internal class SyncedDocumentFactory @Inject constructor(
    private val authRepository: AuthRepository,
    private val localDocumentStore: LocalDocumentStore,
    private val registrations: PendingRegistrations,
    private val owners: UploadOwners,
    private val stagedUploads: StagedUploadStore,
) {
    /** Reads and parses the local copy, so this is not called on the main thread */
    fun create(
        documentId: String,
        serverConfig: BackendServerConfig,
        backendId: Long,
        listener: AutomergeDocumentSyncManager.Listener,
        /** only an editor is an instance, a background upload shows up nowhere */
        instanceId: String? = null,
    ): SyncedDocument = AutomergeDocumentSyncManager(
        websocketBaseUrl = serverConfig.websocketBaseUrl,
        // stored copies carry this, so it has to stay as it is even for an address that isn't clean
        origin = AutomergeDocumentSyncManager.originOf(serverConfig.domain, serverConfig.port),
        authorizationProvider = AuthorizationProvider.bearer { authRepository.token(backendId) },
        documentId = documentId,
        store = localDocumentStore.pinned(),
        listener = StagingListener(listener, documentId),
        instanceId = instanceId,
        // the files this device staged are registered before the link text of a page reaches the server
        gate = ConnectGate {
            val owner = owners.of(backendId, serverConfig)
            if (owner.maySend) registrations.awaitRegistered(owner.owner)
        },
    )

    /** keeps the pages of staged files up to date, the server rewrites only links of the actor it knows */
    private inner class StagingListener(
        private val listener: AutomergeDocumentSyncManager.Listener,
        /** follows moves of the page */
        private var currentDocumentId: String,
    ) : AutomergeDocumentSyncManager.Listener by listener {

        override fun onLineageChanged(lineage: CopyLineage) {
            listener.onLineageChanged(lineage)
            val documentId = currentDocumentId
            stagingScope.launch {
                try {
                    if (withContext(Dispatchers.IO) { stagedUploads.onLineageChanged(documentId, lineage) }) registrations.reset()
                } catch (e: Exception) {
                    Timber.e(e) { "Could not give the staged files of $documentId the new actor" }
                }
            }
        }

        override fun onDocumentRenamed(oldDocumentId: String, newDocumentId: String) {
            currentDocumentId = newDocumentId
            listener.onDocumentRenamed(oldDocumentId, newDocumentId)
            stagingScope.launch(Dispatchers.IO) {
                try {
                    stagedUploads.onDocumentRenamed(oldDocumentId, newDocumentId)
                } catch (e: Exception) {
                    Timber.e(e) { "Could not follow the move of $oldDocumentId in the staged files" }
                }
            }
        }
    }

    private companion object {
        val stagingScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }
}
