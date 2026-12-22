package de.markusressel.mkdocseditor.feature.editor.ui

import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.SyncStatusStore
import de.markusressel.mkdocseditor.feature.editor.domain.GetDocumentUseCase
import de.markusressel.mkdocseditor.feature.editor.domain.OpenDocuments
import de.markusressel.mkdocseditor.feature.editor.domain.SyncedDocumentFactory
import de.markusressel.mkdocseditor.feature.editor.domain.TooLargeCopies
import de.markusressel.mkdocseditor.network.NetworkManager
import de.markusressel.mkdocseditor.network.newValues
import de.markusressel.mkdocsrestclient.sync.automerge.KeptText
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.SyncedDocument
import de.markusressel.mkdocseditor.util.Resource
import de.markusressel.mkdocseditor.data.persistence.entity.DocumentEntity
import de.markusressel.mkdocseditor.feature.editor.domain.CopyOfPage
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWiki
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocseditor.feature.uploads.domain.OwnLocalPages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.util.Date
import javax.inject.Inject

internal class AndroidDocumentSessionEnvironment @Inject constructor(
    private val getDocumentUseCase: GetDocumentUseCase,
    private val authRepository: AuthRepository,
    private val wikis: BoundWikis,
    networkManager: NetworkManager,
    private val syncedDocumentFactory: SyncedDocumentFactory,
    private val openDocuments: OpenDocuments,
    private val syncStatusStore: SyncStatusStore,
    private val tooLargeCopies: TooLargeCopies,
    private val ownLocalPages: OwnLocalPages,
) : DocumentSessionEnvironment {

    override val ioDispatcher = Dispatchers.IO

    override val networkChanges = networkManager.defaultNetwork.newValues().map { }

    override val sessionChanges = authRepository.sessionChanges

    override suspend fun currentWiki(): DocumentWiki? = wikis.current()?.let { BoundDocumentWiki(it) }

    override suspend fun take(wiki: DocumentWiki, documentId: String, holder: OpenDocuments.Holder) {
        openDocuments.take(holder, copyOf(wiki, documentId))
    }

    override fun nextShown() = openDocuments.nextShown()

    override fun has(wiki: DocumentWiki, documentId: String, holder: OpenDocuments.Holder) = openDocuments.has(holder, copyOf(wiki, documentId))

    private fun copyOf(wiki: DocumentWiki, documentId: String) = CopyOfPage(checkNotNull(wiki.bound).documents, documentId)

    override fun leave(holder: OpenDocuments.Holder) = openDocuments.leave(holder)

    private inner class BoundDocumentWiki(override val bound: BoundWiki) : DocumentWiki {
        private val authorization = syncedDocumentFactory.authorizationOf(bound)

        override val backendId = bound.backendId

        override val isSelected get() = bound.isSelected()

        override val pages = bound.pages

        override val localPages = ownLocalPages.of(bound)

        override fun isSignedIn() = authorization.isSignedIn

        override val loginRequired = authRepository.loginRequired.map { backendId in it }.distinctUntilChanged()

        override fun onUnauthenticated() = authorization.onRefused()

        override fun onServerAnswered() = syncStatusStore.setLastSync(backendId, Date())

        override fun onTooLarge(documentId: String, tooLarge: Boolean) = tooLargeCopies.set(CopyOfPage(bound.documents, documentId), tooLarge)

        override fun createSyncedDocument(
            documentId: String,
            listener: AutomergeDocumentSyncManager.Listener,
            instanceId: String,
        ): SyncedDocument = syncedDocumentFactory.create(bound, documentId, listener, authorization, instanceId)

        override fun keptTexts(documentId: String) = bound.documents.keptTexts(documentId)

        override fun discardKeptTexts(documentId: String, texts: List<KeptText>) = bound.documents.discardKeptTexts(documentId, texts)

        override suspend fun loadDocument(documentId: String, onCached: (CachedDocument?) -> Unit): DocumentLoad {
            val resource = getDocumentUseCase(bound, documentId) { onCached(it?.toCachedDocument()) }
            return DocumentLoad(
                document = resource.data?.toCachedDocument(),
                error = (resource as? Resource.Error)?.error,
            )
        }
    }

    private fun DocumentEntity.toCachedDocument() = CachedDocument(name, content.target?.text, title, metaTitle)
}
