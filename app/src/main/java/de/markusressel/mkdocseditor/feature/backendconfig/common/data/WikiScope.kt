package de.markusressel.mkdocseditor.feature.backendconfig.common.data

import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocseditor.feature.dashboard.data.forgetDashboards
import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.auth.token.AuthSession
import de.markusressel.mkdocseditor.data.persistence.ReplaceNoticePersistenceManager
import de.markusressel.mkdocseditor.data.persistence.SentItemPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.StagedPagePersistenceManager
import de.markusressel.mkdocseditor.data.persistence.StagedUploadPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.base.WikiDatabase
import de.markusressel.mkdocseditor.feature.uploads.data.StagedBlobStore
import de.markusressel.mkdocseditor.data.persistence.entity.BackendConfigEntity
import de.markusressel.mkdocseditor.data.persistence.entity.BackendConfigEntity_
import de.markusressel.mkdocseditor.data.persistence.entity.DocumentContentEntity
import de.markusressel.mkdocseditor.data.persistence.entity.DocumentEntity
import de.markusressel.mkdocseditor.data.persistence.entity.DocumentLayoutEntity
import de.markusressel.mkdocseditor.data.persistence.entity.MyObjectBox
import de.markusressel.mkdocseditor.data.persistence.entity.ResourceEntity
import de.markusressel.mkdocseditor.data.persistence.entity.SectionEntity
import de.markusressel.mkdocseditor.data.persistence.entity.StagedUploadEntity
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.storage.ResourceDirectories
import de.markusressel.mkdocsrestclient.sync.automerge.FileDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.ScopedDocumentStore
import io.objectbox.BoxStore
import io.objectbox.kotlin.boxFor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Which server and account is selected
 *
 * @param scope names their data on this device; an account that signs out keeps it, and so does the first sign-in
 * @param switches counts the changes of the selection in this process, from 1: coming back to a wiki is another one
 */
data class WikiSelection(val scope: String, val switches: Int)

/**
 * One server and account with their data, also after another one was selected, see [WikiScope.selected]
 *
 * @param session null when signed out
 * @param lastAccount the account whose data this is while nobody is signed in, empty for none
 * @param isSelected whether the app still shows this server and account
 */
internal class SelectedWiki(
    val backend: BackendConfig,
    val session: AuthSession?,
    val lastAccount: String?,
    val database: BoxStore,
    /** the local copies, in a store that does not follow the selection */
    val documents: LocalDocumentStore,
    val stagedBlobs: StagedBlobStore,
    val resourceDirectory: File,
    val isSelected: () -> Boolean,
    val selection: WikiSelection,
)

/**
 * Points the wiki data at the selected server and signed-in account. Selecting a server reads no flow, so nothing can
 * read the data of the previous server after [refresh] returned.
 */
@Singleton
class WikiScope @Inject constructor(
    @ApplicationContext private val context: Context,
    private val mainStore: BoxStore,
    private val authRepository: AuthRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val directories = ScopeDirectories(PreferencesScopeTable(context.getSharedPreferences("wiki_scopes", Context.MODE_PRIVATE)))
    private val stores = mutableMapOf<String, BoxStore>()
    private val documentStores = mutableMapOf<String, FileDocumentStore>()
    private val resourceDirectories = ResourceDirectories(context.filesDir, ScopeDirectories.EXISTING)

    private var directory = selection()?.directory ?: ScopeDirectories.EXISTING

    private val _selection = MutableStateFlow(WikiSelection(directory, switches = 1))

    /** changes with [scopeChanges] */
    val selection: StateFlow<WikiSelection> = _selection.asStateFlow()

    // a collector that is still busy misses none for the others: it reads what is selected then, so the last one counts
    private val _scopeChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** another server or account is selected: its data is in place now */
    val scopeChanges: SharedFlow<Unit> = _scopeChanges.asSharedFlow()

    private val _copiesScanned = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** after [scopeChanges]: it is known now which local copies of the selected server have unsynced edits */
    val copiesScanned: SharedFlow<Unit> = _copiesScanned.asSharedFlow()

    val database = WikiDatabase(storeOf(directory))
    val documents = ScopedDocumentStore(documentStoreOf(directory), scope)

    /** the bytes of files on their way to the server, see [StagedBlobStore] */
    internal val stagedBlobs = StagedBlobStore(stagingDirectoryOf(directory))

    init {
        scope.launch { authRepository.sessionChanges.collect { refresh() } }
        val used = directories.all() + directory
        scope.launch(Dispatchers.IO) { deleteUnused(used) }
    }

    /** Follows the selected server and account. Without a selected server the data stays where it is. */
    @Synchronized
    fun refresh() {
        val selected = selection()?.directory ?: return
        if (selected == directory) return
        directory = selected
        // one step for the staged files: their records and their bytes never belong to two scopes
        synchronized(stagedBlobs.lock) {
            database.switchTo(storeOf(selected))
            stagedBlobs.switchTo(stagingDirectoryOf(selected))
        }
        val documentStore = documentStoreOf(selected)
        documents.switchTo(documentStore)
        // edits made earlier on this server show as unsynced again, which uploads them
        scope.launch(Dispatchers.IO) {
            try {
                documentStore.scanUnsynced()
            } catch (e: IOException) {
                Timber.e(e) { "Could not look for unsynced edits" }
            }
            _copiesScanned.tryEmit(Unit)
        }
        _selection.update { WikiSelection(selected, it.switches + 1) }
        _scopeChanges.tryEmit(Unit)
    }

    /**
     * The selected server and account with their data, for work that must stay with them when the user selects another
     * one meanwhile. All of it is read in one step, so it always belongs together. Reads the database.
     *
     * @return null without a selected server
     */
    @Synchronized
    internal fun selected(): SelectedWiki? {
        val selection = selection() ?: return null
        val store = storeOf(selection.directory)
        return SelectedWiki(
            backend = selection.backend.toBackendConfig(),
            session = selection.session,
            lastAccount = lastAccount(selection.backend.entityId),
            database = store,
            documents = documentStoreOf(selection.directory),
            // the same lock as the store that follows the selection: both may work on the same directory
            stagedBlobs = StagedBlobStore(stagingDirectoryOf(selection.directory), stagedBlobs.lock),
            resourceDirectory = resourceDirectories.of(selection.directory),
            isSelected = { database.current.value === store },
            // a selection that the database has but refresh() does not know yet is the next one
            selection = _selection.value.let { if (it.scope == selection.directory) it else WikiSelection(selection.directory, it.switches + 1) },
        )
    }

    /** a server and who is signed in there now, also when it is not the selected one; null when it was removed. Reads the database. */
    internal fun serverOf(backendId: Long): Pair<BackendConfig, AuthSession?>? =
        mainStore.boxFor<BackendConfigEntity>().get(backendId)?.let { it.toBackendConfig() to authRepository.session(backendId) }

    /** where the files of the server shown or prefetched for the selected server and account are kept */
    @Synchronized
    fun resourceDirectory(): File = resourceDirectories.of(directory)

    /** @return how many pages hold edits or kept texts that removing this server would lose */
    @Synchronized
    fun unsyncedPages(backendId: Long, origin: String?): Int {
        val own = directories.directoriesOf(backendId).filter { it != ScopeDirectories.EXISTING }
            .sumOf { documentStoreOf(it).pagesToLose(null).size }
        // the existing storage is older than this class and can hold copies of several servers
        val existing = origin?.let { documentStoreOf(ScopeDirectories.EXISTING).pagesToLose(it).size } ?: 0
        return own + existing
    }

    /** @return the account whose data a server shows while nobody is signed in, empty for none */
    fun lastAccount(backendId: Long): String? = directories.lastAccountOf(backendId)

    /**
     * What an account on a server has not brought to the server yet, for the dialog before signing out. Reads the
     * account's scope without selecting it.
     *
     * @param origin the server, as the local copies name it
     */
    @Synchronized
    fun waitingForSync(backendId: Long, origin: String, account: String): WaitingForSync {
        val directory = directories.existingDirectoryOf(backendId, account) ?: return WaitingForSync(0, 0)
        // the existing storage can hold copies of several servers
        val pages = documentStoreOf(directory).pagesToLose(if (directory == ScopeDirectories.EXISTING) origin else null).size
        val files = ScopeStagedFiles.waiting(storeOf(directory), origin, account) +
            StagedPagePersistenceManager.countFoldersIn(storeOf(directory), origin, account)
        return WaitingForSync(pages, files)
    }

    /**
     * The files other accounts staged on a server, which this account only sees as a count (section 16 of
     * docs/offline-resources.md in the backend). Reads their scopes without selecting them.
     *
     * @return the files by account, only accounts with some
     */
    @Synchronized
    fun otherAccountsFiles(backendId: Long, origin: String, account: String): Map<String, StagedCount> =
        directories.accountsOf(backendId).filterKeys { it != account }
            .mapValues { (other, directory) ->
                val store = storeOf(directory)
                StagedCount(all = ScopeStagedFiles.of(store, origin, other), waiting = ScopeStagedFiles.waiting(store, origin, other))
            }
            .filterValues { it.all > 0 }

    /**
     * Deletes the staged files of another account on a server, after the user was warned that they are lost for it
     *
     * @return those the server had registered already: they still hold their paths there until they are cancelled
     */
    @Synchronized
    fun discardOtherAccountFiles(backendId: Long, origin: String, account: String): List<RegisteredFile> {
        val directory = directories.existingDirectoryOf(backendId, account) ?: return emptyList()
        return ScopeStagedFiles.forgetAccount(storeOf(directory), stagingDirectoryOf(directory), origin, account)
    }

    /** @return how many files on their way to the server removing this server would lose */
    @Synchronized
    fun stagedFiles(backendId: Long, origin: String?): Int {
        val own = directories.directoriesOf(backendId).filter { it != ScopeDirectories.EXISTING }.map { storeOf(it) }
        return ScopeStagedFiles.lostOnRemoval(own, storeOf(ScopeDirectories.EXISTING), origin)
    }

    /**
     * Deletes the local data of a removed server, because nothing can reach it afterwards: adding the server again starts
     * with a new directory. An open database can't be deleted, so its files go at the next start, see [deleteUnused].
     */
    @Synchronized
    fun forget(backendId: Long, origin: String?) {
        directories.forget(backendId).forEach { removed ->
            // only a cache, also in the existing storage: it belongs to the first server and account alone. Under the
            // lock of the kept files, so a download that ends afterwards does not bring it back
            resourceDirectories.forget(removed)
            val store = storeOf(removed)
            store.runInTx {
                store.boxFor<DocumentContentEntity>().removeAll()
                store.boxFor<DocumentLayoutEntity>().removeAll()
                store.boxFor<ResourceEntity>().removeAll()
                store.boxFor<DocumentEntity>().removeAll()
                store.boxFor<SectionEntity>().removeAll()
            }
            if (removed != ScopeDirectories.EXISTING) {
                documentStoreOf(removed).deleteAll()
                ScopeStagedFiles.forgetAll(store, stagingDirectoryOf(removed))
            }
        }
        origin?.let { documentStoreOf(ScopeDirectories.EXISTING).deleteCopiesOf(it) }
        origin?.let { ScopeStagedFiles.forgetServer(storeOf(ScopeDirectories.EXISTING), stagingDirectoryOf(ScopeDirectories.EXISTING), it) }
        forgetDashboards(context, backendId)
    }


    /** Removes what [forget] could not, or what a late save of an open page wrote afterwards */
    private fun deleteUnused(used: Set<String>) {
        resourceDirectories.deleteUnused(used)
        context.filesDir.listFiles { file -> file.name.startsWith(COPIES_PREFIX) }
            ?.filter { it.name.removePrefix(COPIES_PREFIX) !in used }
            ?.forEach { it.deleteRecursively() }
        context.filesDir.listFiles { file -> file.name.startsWith(STAGING_PREFIX) }
            ?.filter { it.name.removePrefix(STAGING_PREFIX) !in used }
            ?.forEach { it.deleteRecursively() }
        File(context.filesDir, "objectbox").listFiles { file -> file.name.startsWith(DATABASE_PREFIX) }
            ?.filter { it.name.removePrefix(DATABASE_PREFIX) !in used }
            ?.forEach { BoxStore.deleteAllFiles(it) }
    }

    private class Selection(val backend: BackendConfigEntity, val session: AuthSession?, val directory: String)

    private fun selection(): Selection? {
        val selected = mainStore.boxFor<BackendConfigEntity>().query(BackendConfigEntity_.isSelected.equal(true)).build()
            .use { it.findFirst() } ?: return null
        val session = authRepository.session(selected.entityId)
        val account = session?.username
        val directory = directories.directoryOf(selected.entityId, account)
        // files staged before the first sign-in were staged for no account, and the sign-in took over their directory
        // (ScopeDirectories): they go to the server as this account's. A server with accounts has no files of none.
        val server = selected.serverConfig.target
        if (account != null && account.isNotEmpty() && server != null) {
            val origin = AutomergeDocumentSyncManager.originOf(server.domain, server.port)
            val adopted = ScopeStagedFiles.adopt(storeOf(directory), origin, account)
            if (adopted > 0) Timber.i { "$adopted files staged before the sign-in now belong to $account" }
        }
        return Selection(selected, session, directory)
    }

    private fun storeOf(directory: String): BoxStore = stores.getOrPut(directory) {
        if (directory == ScopeDirectories.EXISTING) mainStore
        else MyObjectBox.builder().androidContext(context).name("$DATABASE_PREFIX$directory").build()
    }

    /** next to the local copies of the scope; the existing storage uses `pending` */
    private fun stagingDirectoryOf(directory: String): File =
        File(context.filesDir, if (directory == ScopeDirectories.EXISTING) "pending" else "$STAGING_PREFIX$directory")

    /** Tries again to write the copies that could not be written, of all wikis used since the app started */
    fun writeUnwrittenCopies() {
        val used = synchronized(this) { documentStores.values.toList() }
        used.forEach { it.writeUnwritten() }
    }

    private fun documentStoreOf(directory: String): FileDocumentStore = documentStores.getOrPut(directory) {
        val name = if (directory == ScopeDirectories.EXISTING) "automerge" else "$COPIES_PREFIX$directory"
        FileDocumentStore(File(context.filesDir, name))
    }
}

private const val DATABASE_PREFIX = "wiki-"
private const val COPIES_PREFIX = "automerge-"
private const val STAGING_PREFIX = "pending-"

/**
 * The staged files of an account
 *
 * @param all all of them
 * @param waiting those that go to the server on their own, not those rejected for good
 */
data class StagedCount(val all: Int, val waiting: Int)

/**
 * A staged file the server had registered when it was discarded on this device
 *
 * @param sha256 of its bytes: lets another account cancel the registration (docs/offline-resources.md section 5)
 */
data class RegisteredFile(val reservationId: String, val sha256: String)

/**
 * What an account has not brought to the server yet
 *
 * @param pages pages with edits the server does not have
 * @param files files on their way to the server
 */
data class WaitingForSync(val pages: Int, val files: Int) {
    val isEmpty: Boolean get() = pages == 0 && files == 0
}

private class PreferencesScopeTable(private val preferences: SharedPreferences) : ScopeTable {
    override fun get(key: String): String? = preferences.getString(key, null)
    override fun set(key: String, value: String) = preferences.edit().putString(key, value).apply()
    override fun remove(key: String) = preferences.edit().remove(key).apply()
    override fun keys(): Set<String> = preferences.all.keys
}

/**
 * The staged files of scopes that may not be the selected one. A scope of its own belongs to one account on one
 * server; the existing storage can hold files of several servers, so there everything is limited to one of them.
 */
internal object ScopeStagedFiles {

    /** what still goes to the server of [account] at its next sign-in; a file rejected for good does not */
    fun waiting(store: BoxStore, origin: String, account: String): Int =
        StagedUploadPersistenceManager.countIn(store, origin, account, waitingOnly = true).toInt()

    /** what removing a server loses: everything in its own scopes, and its files in the existing storage */
    fun lostOnRemoval(ownStores: List<BoxStore>, existing: BoxStore, origin: String?): Int {
        // pages count by their text, see WikiScope.unsyncedPages
        fun countIn(store: BoxStore, server: String?) =
            StagedUploadPersistenceManager.countIn(store, server, account = null) + StagedPagePersistenceManager.countFoldersIn(store, server, account = null)
        val own = ownStores.sumOf { countIn(it, server = null) }
        val shared = origin?.let { countIn(existing, it) } ?: 0
        return (own + shared).toInt()
    }

    /** all files of [account] on [origin], also those rejected for good */
    fun of(store: BoxStore, origin: String, account: String): Int =
        StagedUploadPersistenceManager.countIn(store, origin, account).toInt()

    /** files of [origin] staged for no account belong to [account], see [ScopeDirectories.directoryOf] */
    fun adopt(store: BoxStore, origin: String, account: String): Int =
        StagedUploadPersistenceManager.rekeyIn(store, origin, from = "", to = account)
            .also { ReplaceNoticePersistenceManager.rekeyIn(store, origin, from = "", to = account) }
            .plus(StagedPagePersistenceManager.rekeyIn(store, origin, from = "", to = account))
            // the server never takes the registration of another account again
            .also { SentItemPersistenceManager.deleteIn(store, origin, account = "") }

    /**
     * the files of one account on one server, and only bytes no other file has
     *
     * @return the deleted files the server had registered
     */
    fun forgetAccount(store: BoxStore, stagingDirectory: File, origin: String, account: String): List<RegisteredFile> {
        SentItemPersistenceManager.deleteIn(store, origin, account)
        val (registered, unusedBlobs) = store.callInTx {
            val registered = store.boxFor<StagedUploadEntity>().all
                .filter { it.origin == origin && it.account == account && StagedState.of(it.state) == StagedState.Registered }
                .map { RegisteredFile(it.reservationId, it.sha256) }
            val blobs = StagedUploadPersistenceManager.deleteIn(store, origin, account)
                .filterNot { StagedUploadPersistenceManager.referencesBlob(store, it) }
            registered to blobs
        }
        unusedBlobs.forEach { File(stagingDirectory, it).delete() }
        return registered
    }

    /** a scope of its own: all of its files and bytes */
    fun forgetAll(store: BoxStore, stagingDirectory: File) {
        StagedUploadPersistenceManager.deleteIn(store, origin = null)
        ReplaceNoticePersistenceManager.deleteIn(store, origin = null)
        StagedPagePersistenceManager.deleteIn(store, origin = null)
        SentItemPersistenceManager.deleteIn(store, origin = null)
        stagingDirectory.deleteRecursively()
    }

    /** the existing storage: only the files of [origin], and only bytes no other server's file has */
    fun forgetServer(store: BoxStore, stagingDirectory: File, origin: String) {
        StagedPagePersistenceManager.deleteIn(store, origin)
        SentItemPersistenceManager.deleteIn(store, origin)
        (StagedUploadPersistenceManager.deleteIn(store, origin) + ReplaceNoticePersistenceManager.deleteIn(store, origin))
            .filterNot { StagedUploadPersistenceManager.referencesBlob(store, it) }
            .forEach { File(stagingDirectory, it).delete() }
    }
}
