package de.markusressel.mkdocseditor.feature.uploads.domain

import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.feature.editor.domain.OpenDocuments
import de.markusressel.mkdocseditor.feature.editor.domain.idsIn
import de.markusressel.mkdocseditor.feature.uploads.data.PageState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPage
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPageStore
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.service.StagedFilesScheduler
import de.markusressel.mkdocsrestclient.sync.automerge.KeptText
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** How a page or folder that only this device has stands */
enum class LocalPageState {
    /** goes to the server on its own */
    Waiting,

    /** the server refused it, the user has to act */
    Refused,

    /** the server had it and deleted it, this device still has text of it that never arrived */
    Deleted,
}

/** @return null when the server has the page or folder */
internal fun StagedPage.localState(): LocalPageState? = when {
    state == PageState.Done -> null
    isDeletedOnServer -> LocalPageState.Deleted
    needsUser -> LocalPageState.Refused
    else -> LocalPageState.Waiting
}

/** the user has to act, or should know what happened to the page */
internal val StagedPage.needsAttention: Boolean
    get() = hasNotice || localState().let { it == LocalPageState.Refused || it == LocalPageState.Deleted }

internal val StagedPage.showsOnUploads: Boolean get() = localState() != null || hasNotice

/** What an editor needs to know of its page while the server does not have it, see [LocalPages] */
internal interface LocalPageRecords {
    /** @return the id the page has now, of one that may have got another since */
    suspend fun currentIdOf(id: String): String

    /** null for a page the server has, which is the normal case */
    fun observe(id: String): Flow<StagedPage?>

    /**
     * @param typed what the editor showed when it closed the copy, see [LocalPages.renew]
     * @param shown the text of the copy the editor had, see [LocalPages.renew]
     * @return the new id
     */
    suspend fun renew(id: String, typed: String?, shown: String?): String

    /** The copy of the page could not be read, see [LocalPages.onUnreadable] */
    suspend fun onUnreadable(id: String): UnreadableCopy

    /** keeps the text the editor shows, see [LocalPages.storeText] */
    suspend fun storeText(id: String, text: String)

    /**
     * The server said that it does not have the page any more; the editor wrote its copy before
     *
     * @param text what the editor shows, null when it has nothing of the page
     */
    suspend fun onDeletedOnServer(id: String, text: String?)

    suspend fun retry(id: String)

    /**
     * Makes a new page of one the server deleted, which registers under a new id once [renew] gave it one
     *
     * @param text what the editor shows
     */
    suspend fun createAgain(id: String, text: String)

    suspend fun discard(id: String): DiscardOutcome

    /** whether the user gave the page up, see [LocalPages.isDiscarded] */
    suspend fun isDiscarded(id: String): Boolean

    /** the user saw what happened to the page */
    suspend fun onNoticeSeen(id: String)

    /** the page was given up while it was open, see [LocalPages.dropDiscarded] */
    suspend fun dropDiscarded(id: String)
}

/** How [OwnLocalPages.discard] ended */
internal sealed interface DiscardOutcome {
    data object Discarded : DiscardOutcome

    /** an earlier registration had reached the server: the page is there, and stays */
    data class OnServer(val path: String) : DiscardOutcome

    /** a registration may have reached the server, which can't be asked now */
    data object NeedsConnection : DiscardOutcome
}

/** The pages and folders of the selected server and account that only this device has, and what the user does with them */
@Singleton
internal class OwnLocalPages @Inject constructor(
    records: StagedPageStore,
    private val owners: UploadOwners,
    private val wikis: BoundWikis,
    private val registrations: PendingRegistrations,
    private val scheduler: StagedFilesScheduler,
    private val openDocuments: OpenDocuments,
    private val copies: LocalDocumentStore,
) {
    /** grows when a page that could not get its new id is to be tried again */
    private val retries = MutableStateFlow(0)

    /** oldest first, also those the server has already, see [StagedPage.state] */
    @OptIn(ExperimentalCoroutinesApi::class)
    val pages: Flow<List<StagedPage>> = records.changes.mapLatest { list ->
        val current: UploadOwner = owners.current()?.owner ?: return@mapLatest emptyList()
        list.filter { it.owner == current }
    }.distinctUntilChanged()

    /** the pages of [wiki] for an editor, whichever wiki is selected */
    fun of(wiki: BoundWiki): LocalPageRecords = object : LocalPageRecords {
        private val local = wiki.localPages

        override suspend fun currentIdOf(id: String) = withContext(Dispatchers.IO) { local.currentIdOf(id) }

        override fun observe(id: String) = local.observe(id).flowOn(Dispatchers.IO)

        override suspend fun renew(id: String, typed: String?, shown: String?): String {
            val newId = withContext(NonCancellable + Dispatchers.IO) { local.renew(id, typed, shown) }
            scheduler.sendNow()
            return newId
        }

        override suspend fun onUnreadable(id: String) = withContext(NonCancellable + Dispatchers.IO) { local.onUnreadable(id) }

        override suspend fun storeText(id: String, text: String) = withContext(NonCancellable + Dispatchers.IO) { local.storeText(id, text) }

        override suspend fun onDeletedOnServer(id: String, text: String?) = withContext(Dispatchers.IO) { local.onDeletedOnServer(id, text) }

        override suspend fun retry(id: String) {
            withContext(Dispatchers.IO) { local.retry(id) }
            scheduler.sendNow()
        }

        override suspend fun createAgain(id: String, text: String) = withContext(NonCancellable + Dispatchers.IO) {
            local.onDeletedOnServer(id, text, always = true)
            local.retry(id)
        }

        override suspend fun discard(id: String) = discard(wiki, id)

        override suspend fun isDiscarded(id: String) = withContext(Dispatchers.IO) { local.isDiscarded(id) }

        override suspend fun onNoticeSeen(id: String) = withContext(Dispatchers.IO) { local.onNoticeSeen(id) }

        override suspend fun dropDiscarded(id: String) = withContext(NonCancellable + Dispatchers.IO) { local.dropDiscarded(id) }
    }

    /**
     * While the app runs: gives refused pages their new ids ([LocalPages.renew]), and finishes what was interrupted
     * ([LocalPages.repair]), at the start, after another wiki was selected and whenever something is left
     */
    fun start(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            var repaired: WikiRef? = null
            var retry: Job? = null
            combine(pages, openDocuments.copiesFlow, copies.unregisteredIds, wikis.selection, retries) { _, _, _, _, _ -> }.conflate().collect {
                try {
                    val wiki = wikis.current() ?: return@collect
                    if (repaired != wiki.ref || wiki.localPages.needsRepair()) wiki.localPages.repair()
                    repaired = wiki.ref
                    if (!renewRefused(wiki) && retry?.isActive != true) retry = scope.launch {
                        delay(RENEWAL_RETRY_MS)
                        retries.update { it + 1 }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e) { "Could not look after the pages only this device has" }
                }
            }
        }
    }

    /**
     * An open page belongs to its editor, which does this itself, see `DocumentSession`
     *
     * @return false when one is still to be done
     */
    private suspend fun renewRefused(wiki: BoundWiki): Boolean {
        val refused = wiki.localPages.all().filter { it.needsNewId }
        val renewed = withContext(NonCancellable) {
            // looked up for each: it can have been opened meanwhile
            refused.filter { it.id !in openDocuments.copies.idsIn(wiki.documents) }.map { page ->
                try {
                    wiki.localPages.renew(page.id)
                    true
                } catch (e: Exception) {
                    Timber.e(e) { "Could not give ${page.path} a new id" }
                    false
                }
            }
        }
        if (true in renewed) scheduler.sendNow()
        return false !in renewed
    }

    /** the user tries a refused page or folder again, or creates a page again that the server deleted */
    suspend fun retry(id: String) {
        val wiki = wikis.current() ?: return
        withContext(Dispatchers.IO) { wiki.localPages.retry(id) }
        scheduler.sendNow()
    }

    suspend fun onNoticeSeen(id: String) {
        val wiki = wikis.current() ?: return
        withContext(Dispatchers.IO) { wiki.localPages.onNoticeSeen(id) }
    }

    /** the text of a page only this device has, and what else the device kept of it. Reads files. */
    suspend fun textsOf(id: String): List<KeptText> {
        val wiki = wikis.current() ?: return emptyList()
        return withContext(Dispatchers.IO) { wiki.localPages.textsOf(id) }
    }

    /** see [LocalPages.currentIdOf] */
    suspend fun currentIdOf(id: String): String {
        val wiki = wikis.current() ?: return id
        return withContext(Dispatchers.IO) { wiki.localPages.currentIdOf(id) }
    }

    /** @return the id of the page at [path] in the stored tree */
    suspend fun pageAt(path: String): String? {
        val wiki = wikis.current() ?: return null
        return withContext(Dispatchers.IO) { wiki.localPages.pageAt(path) }
    }

    suspend fun discard(id: String): DiscardOutcome = discard(wikis.current() ?: return DiscardOutcome.NeedsConnection, id)

    /** the user gives up a page or folder; an editor with the page closes or was closed */
    suspend fun discard(wiki: BoundWiki, id: String): DiscardOutcome = discardLocal(wiki.localPages, id) {
        registrations.registerNow(wiki.uploads)
    }
}

/** a copy that could not be read, or storage that was full, can work again by then */
private const val RENEWAL_RETRY_MS = 30_000L

/** @param register sends the registrations that are due and waits for the answer */
internal suspend fun discardLocal(local: LocalPages, id: String, register: suspend () -> Unit): DiscardOutcome = withContext(Dispatchers.IO) {
    var outcome: DiscardOutcome? = null
    // a registration that starts in between makes it uncertain again
    while (outcome == null) outcome = tryDiscard(local, id, register)
    outcome
}

/** @return null when a registration started meanwhile, so the server has to be asked again */
private suspend fun tryDiscard(local: LocalPages, id: String, register: suspend () -> Unit): DiscardOutcome? {
    val page = local.get(id) ?: return DiscardOutcome.Discarded
    val given = if (page.isPage) listOf(page) else listOf(page) + local.contentsOf(page)
    val uncertain = given.filter { it.state == PageState.Staged && it.sent }
    if (uncertain.isNotEmpty()) {
        // only the server knows whether it has them: the same registration again gives the same answer
        uncertain.forEach { local.dueNow(it.id) }
        register()
    }
    val now = given.mapNotNull { local.get(it.id) }
    val onServer = now.firstOrNull { it.state == PageState.Done }
    return when {
        now.any { it.state == PageState.Staged && it.sent } -> DiscardOutcome.NeedsConnection
        // of a folder that is there, or a page in it that is: nothing is discarded, the user sees what is where
        onServer != null -> DiscardOutcome.OnServer(onServer.currentPath)
        else -> DiscardOutcome.Discarded.takeIf { local.discard(id) }
    }
}
