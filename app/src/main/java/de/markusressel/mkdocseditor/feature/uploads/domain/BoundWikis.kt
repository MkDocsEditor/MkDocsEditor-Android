package de.markusressel.mkdocseditor.feature.uploads.domain

import com.github.ajalt.timberkt.Timber
import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.result.Result
import com.github.kittinunf.result.map
import com.squareup.moshi.Moshi
import de.markusressel.mkdocseditor.data.persistence.QueuedDeletePersistenceManager
import de.markusressel.mkdocseditor.data.persistence.ReplaceNoticePersistenceManager
import de.markusressel.mkdocseditor.data.persistence.SentItemPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.StagedPagePersistenceManager
import de.markusressel.mkdocseditor.data.persistence.StagedUploadPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.base.WikiDatabase
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.BackendConfig
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.BackendServerConfig
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.WikiScope
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.WikiSelection
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.BoundRestClients
import de.markusressel.mkdocseditor.feature.editor.domain.PreviewFileCache
import de.markusressel.mkdocseditor.feature.uploads.data.ObjectBoxQueuedDeleteStore
import de.markusressel.mkdocseditor.feature.uploads.data.ObjectBoxReplaceNoticeStore
import de.markusressel.mkdocseditor.feature.uploads.data.ObjectBoxStagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDelete
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDeleteStore
import de.markusressel.mkdocseditor.feature.uploads.data.SentItemStore
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPageStore
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.data.replacesOf
import de.markusressel.mkdocseditor.storage.ResourceFiles
import de.markusressel.mkdocseditor.storage.ResourceStore
import de.markusressel.mkdocseditor.storage.ResourceVariant
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.reference.ItemType
import de.markusressel.mkdocsrestclient.reservation.ReservationApi
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import io.objectbox.BoxStore
import java.io.File
import java.io.Serializable
import java.util.Date
import javax.inject.Inject
import javax.inject.Provider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/**
 * The staged files of one server and account, with the client that talks to that server as that account
 *
 * @param completion what follows once the server has a file
 * @param isSelected whether the app still shows this server and account
 */
internal class UploadTarget(
    val owner: UploadOwner,
    val store: StagedUploadStore,
    val api: ReservationApi,
    val completion: UploadCompletion,
    val isSelected: () -> Boolean = { true },
    /** the pages and folders created on this device, which register before the files; null only in tests */
    val pages: LocalPages? = null,
) {
    /** a page the file is linked from is not on the server yet: the file registers after it */
    fun waitsForPage(upload: StagedUpload): Boolean = pages?.holdsBack(upload) == true

    /** the staged versions that go in the place of this file, see [replacesOf] */
    suspend fun replacesOf(resourceId: String): List<StagedUpload> = withContext(Dispatchers.IO) { store.ofOwner(owner).replacesOf(resourceId) }

    /** gives a staged file up, on the server too */
    suspend fun discard(reservationId: String) {
        withContext(Dispatchers.IO) { store.remove(reservationId) } ?: return
        api.tryCancel(reservationId)
    }
}

/** best effort: offline the registration stays on the server until it expires */
internal suspend fun ReservationApi.tryCancel(reservationId: String) {
    cancelReservation(reservationId).fold(
        success = { },
        failure = { error -> Timber.w(error) { "Could not cancel the reservation $reservationId on the server" } },
    )
}

/**
 * The queued deletes of one server and account, with the client that talks to that server as that account
 *
 * @param onDeleted after the file is gone: drops what is kept of it on the device
 */
internal class DeleteTarget(
    val owner: UploadOwner,
    val store: QueuedDeleteStore,
    val api: QueuedDeleteApi,
    val onDeleted: (QueuedDelete) -> Unit = {},
)

/**
 * Names a server and account in the arguments of a screen
 *
 * @param account the username, empty on a server without accounts
 * @param scope see [WikiSelection.scope]
 * @param switches see [WikiSelection.switches]; [NOT_KNOWN] after Android restored the screen in another process
 */
data class WikiRef(val backendId: Long, val account: String, val scope: String, @Transient val switches: Int) : Serializable {
    companion object {
        /** what Java leaves in a field that it does not restore */
        const val NOT_KNOWN = 0
    }
}

/**
 * One server and account with its data on this device: database, local copies, staged bytes, kept files and REST
 * client. None of it follows the selection, so work that began before the user selected another wiki ends in its own:
 * no request goes to the other server, and no answer changes the other database, where the same ids are other records.
 * Older ids of pages and files are hashes of their paths, so two wikis can share many of them (each has an `index.md`).
 */
internal class BoundWiki(
    val backend: BackendConfig,
    val serverConfig: BackendServerConfig,
    val owner: UploadOwner,
    /** see [CurrentOwner] */
    val maySend: Boolean,
    val client: IMkDocsRestClient,
    val database: BoxStore,
    /** the local copies of pages */
    val documents: LocalDocumentStore,
    val files: ResourceFiles,
    val uploads: UploadTarget,
    val deletes: DeleteTarget,
    val replaces: ReplaceWiki,
    /** what the database keeps of single pages */
    val pages: PageStore,
    /** the pages and folders the server does not have */
    val localPages: LocalPages,
    private val selection: WikiSelection,
) {
    val backendId: Long get() = backend.id

    /** names this server and account in caches that hold data of several */
    val key: String get() = "$backendId/${owner.account}"

    val ref: WikiRef get() = WikiRef(backendId, owner.account, selection.scope, selection.switches)

    /** whether the app still shows this server and account */
    val isSelected: () -> Boolean get() = uploads.isSelected
}

/** @return the file of this version kept on the device, null if it is not */
internal fun ResourceFiles.keptOriginal(id: String, modtime: Date, name: String): File? =
    file(id, modtime, ResourceVariant.Original(name)).takeIf { it.isFile }

/** Binds work to the wiki selected when it starts, see [BoundWiki] */
internal class BoundWikis @Inject constructor(
    private val wikiScope: WikiScope,
    private val clients: BoundRestClients,
    private val resourceStore: ResourceStore,
    /** later: it downloads files itself, with a wiki from here */
    private val previewFileCache: Provider<PreviewFileCache>,
) {
    /** changes when another server or account is selected */
    val selection: StateFlow<WikiSelection> get() = wikiScope.selection

    /** @return the selected server and account, null without one */
    suspend fun current(): BoundWiki? = withContext(Dispatchers.IO) { read() }

    /** @return the wiki of [owner], null when it is not the selected one */
    suspend fun of(owner: UploadOwner): BoundWiki? = current()?.takeIf { it.owner == owner }

    /**
     * The client of a server and account that may not be the selected ones, for a screen opened from a page of theirs.
     * Its requests fail while that account is signed out.
     *
     * @return null when the server was removed
     */
    suspend fun clientOf(wiki: WikiRef): IMkDocsRestClient? = withContext(Dispatchers.IO) {
        wikiScope.serverOf(wiki.backendId)?.let { (backend, session) -> clients.of(backend, session, wiki.account) }
    }

    /** reads the database, so not on the main thread */
    fun read(): BoundWiki? {
        val selected = wikiScope.selected() ?: return null
        val serverConfig = selected.backend.serverConfig ?: return null
        val current = ownerOf(serverConfig, selected.session?.username, selected.lastAccount)
        val client = clients.of(selected.backend, selected.session, current.owner.account)
        val files = resourceStore.filesIn(selected.resourceDirectory)
        // a database that never switches
        val database = WikiDatabase(selected.database)
        val store = ObjectBoxStagedUploadStore(StagedUploadPersistenceManager(database), selected.stagedBlobs, Moshi.Builder().build())
        val deletes = DeleteTarget(
            owner = current.owner,
            store = ObjectBoxQueuedDeleteStore(QueuedDeletePersistenceManager(database), Moshi.Builder().build()),
            api = RestQueuedDeleteApi(client, files),
            onDeleted = { delete -> files.drop(delete.resourceId) },
        )
        val replaces = ReplaceWiki(
            backend = selected.backend,
            owner = current.owner,
            store = store,
            deletes = deletes.store,
            notices = ObjectBoxReplaceNoticeStore(ReplaceNoticePersistenceManager(database)),
            server = deletes.api,
            reservations = client,
            keptFile = files::keptOriginal,
        )
        val pages = PageStore(selected.database)
        val sent = SentItemStore(SentItemPersistenceManager(database), Moshi.Builder().build())
        val localPages = LocalPages(
            owner = current.owner,
            records = StagedPageStore(StagedPagePersistenceManager(database), Moshi.Builder().build()),
            pages = pages,
            copies = selected.documents,
            uploads = store,
            sentItems = sent,
        )
        return BoundWiki(
            selection = selected.selection,
            backend = selected.backend,
            serverConfig = serverConfig,
            owner = current.owner,
            maySend = current.maySend,
            client = client,
            database = selected.database,
            documents = selected.documents,
            files = files,
            uploads = UploadTarget(
                owner = current.owner,
                store = store,
                api = client,
                completion = CompleteStagedUpload(store, files, previewFileCache.get(), ReplaceOutcomes(replaces), sent),
                isSelected = selected.isSelected,
                pages = localPages,
            ),
            deletes = deletes,
            replaces = replaces,
            pages = pages,
            localPages = localPages,
        )
    }
}

private class RestQueuedDeleteApi(private val client: IMkDocsRestClient, private val files: ResourceFiles) : QueuedDeleteApi {
    override suspend fun backlinks(resourceId: String) = client.getBacklinks(ItemType.RESOURCE, resourceId).map { it.backlinks }

    override suspend fun resource(resourceId: String) = client.getResource(resourceId)

    override suspend fun sha256(resourceId: String): Result<HashedFile, FuelError> {
        val target = files.incoming()
        try {
            return client.downloadResourceTo(resourceId, target)
                .map { file -> HashedFile(file.inputStream().use(::sha256Of), file.length()) }
        } finally {
            if (target.exists() && !target.delete()) Timber.w { "Could not delete the download ${target.name}" }
        }
    }

    override suspend fun deleteIf(resourceId: String, sha256: String) = client.deleteResourceIf(resourceId, sha256)
}
