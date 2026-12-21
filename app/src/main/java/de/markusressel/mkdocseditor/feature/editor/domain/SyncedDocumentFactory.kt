package de.markusressel.mkdocseditor.feature.editor.domain

import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.BackendServerConfig
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.websocketBaseUrl
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingRegistrations
import de.markusressel.mkdocseditor.feature.uploads.domain.StagingListener
import de.markusressel.mkdocseditor.feature.uploads.domain.stagingGate
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadOwners
import de.markusressel.mkdocseditor.service.StagedFilesScheduler
import de.markusressel.mkdocsrestclient.AuthorizationProvider
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.SyncedDocument
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import javax.inject.Inject

internal class SyncedDocumentFactory @Inject constructor(
    private val authRepository: AuthRepository,
    private val localDocumentStore: LocalDocumentStore,
    private val registrations: PendingRegistrations,
    private val scheduler: StagedFilesScheduler,
    private val owners: UploadOwners,
    private val stagedUploads: StagedUploadStore,
    private val wikis: BoundWikis,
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
        listener = StagingListener(
            listener = listener,
            documentId = documentId,
            owner = { owners.of(backendId, serverConfig).owner },
            // a page stays with its server when another one is selected, and so do its staged files
            store = wikis.read()?.takeIf { it.backendId == backendId }?.uploads?.store ?: stagedUploads,
            onRestaged = { scheduler.sendNow() },
            scope = stagingScope,
        ),
        instanceId = instanceId,
        // the files this device staged are registered before the link text of a page reaches the server
        gate = stagingGate({ owners.of(backendId, serverConfig) }, registrations),
    )

    private companion object {
        val stagingScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }
}
