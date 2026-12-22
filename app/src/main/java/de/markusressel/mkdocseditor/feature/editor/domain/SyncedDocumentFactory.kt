package de.markusressel.mkdocseditor.feature.editor.domain

import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.websocketBaseUrl
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.AccountAuthorization
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWiki
import de.markusressel.mkdocseditor.feature.uploads.domain.CurrentOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingRegistrations
import de.markusressel.mkdocseditor.feature.uploads.domain.StagingListener
import de.markusressel.mkdocseditor.feature.uploads.domain.stagingGate
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadOwners
import de.markusressel.mkdocseditor.service.StagedFilesScheduler
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.SyncedDocument
import de.markusressel.mkdocsrestclient.reference.isUnsupportedEndpoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import javax.inject.Inject

/** Connects local copies of pages with their server. A page stays with its wiki when another one is selected. */
internal class SyncedDocumentFactory @Inject constructor(
    private val authRepository: AuthRepository,
    private val registrations: PendingRegistrations,
    private val scheduler: StagedFilesScheduler,
    private val owners: UploadOwners,
) {
    /** the session [create] connects with: that of the account the copies of [wiki] belong to */
    fun authorizationOf(wiki: BoundWiki) = AccountAuthorization(authRepository, wiki.backendId, wiki.owner.account)

    /** Reads and parses the local copy, so this is not called on the main thread */
    fun create(
        wiki: BoundWiki,
        documentId: String,
        listener: AutomergeDocumentSyncManager.Listener,
        authorization: AccountAuthorization = authorizationOf(wiki),
        /** only an editor is an instance, a background upload shows up nowhere */
        instanceId: String? = null,
    ): SyncedDocument = AutomergeDocumentSyncManager(
        websocketBaseUrl = wiki.serverConfig.websocketBaseUrl,
        // stored copies carry this, so it has to stay as it is even for an address that isn't clean
        origin = AutomergeDocumentSyncManager.originOf(wiki.serverConfig.domain, wiki.serverConfig.port),
        authorizationProvider = authorization,
        documentId = documentId,
        store = wiki.documents,
        listener = StagingListener(
            listener = listener,
            documentId = documentId,
            onNewLineage = { lineage, text -> wiki.localPages.onLineageChanged(ownerNow(wiki).owner, documentId, lineage, text) },
            onNewActor = { lineage -> wiki.localPages.onActorAdded(ownerNow(wiki).owner, documentId, lineage) },
            onRestaged = { scheduler.sendNow() },
            scope = stagingScope,
        ),
        instanceId = instanceId,
        // the files this device staged are registered before the link text of a page reaches the server
        gate = stagingGate({ ownerNow(wiki) }, registrations),
        registration = { wiki.localPages.awaitAdoption(documentId) },
        isGone = { wiki.client.lacksPage(documentId) },
    )

    /** The owner of [wiki] and whether it may send now. What belonged to nobody is the first account's that signs in. */
    private fun ownerNow(wiki: BoundWiki): CurrentOwner {
        val current = owners.of(wiki.backendId, wiki.serverConfig)
        return if (wiki.owner.account.isEmpty() || current.owner == wiki.owner) current else CurrentOwner(wiki.owner, maySend = false)
    }

    private companion object {
        val stagingScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }
}

/** @return whether the backend says that it has no such page. A 404 of a proxy in front of it says nothing. */
internal suspend fun IMkDocsRestClient.lacksPage(documentId: String): Boolean = getDocument(documentId).fold(
    success = { false },
    failure = { error -> error.response.statusCode == 404 && !error.isUnsupportedEndpoint() },
)
