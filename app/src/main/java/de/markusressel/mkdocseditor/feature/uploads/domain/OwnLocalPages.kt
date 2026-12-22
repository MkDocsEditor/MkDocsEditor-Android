package de.markusressel.mkdocseditor.feature.uploads.domain

import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.feature.editor.domain.CopyOfPage
import de.markusressel.mkdocseditor.feature.editor.domain.OpenDocuments
import de.markusressel.mkdocseditor.feature.editor.domain.idsIn
import de.markusressel.mkdocseditor.feature.uploads.data.PageState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPage
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPageStore
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.service.StagedFilesScheduler
import de.markusressel.mkdocsrestclient.sync.automerge.KeptText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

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

/** the user has to act, or should know that the server gave the page another name */
internal val StagedPage.needsAttention: Boolean
    get() = renamedNotice || localState().let { it == LocalPageState.Refused || it == LocalPageState.Deleted }

internal val StagedPage.showsOnUploads: Boolean get() = localState() != null || renamedNotice

/** What an editor needs to know of its page while the server does not have it, see [LocalPages] */
internal interface LocalPageRecords {
    /** @return the id the page has now, of one that may have got another since */
    suspend fun currentIdOf(id: String): String

    /** null for a page the server has, which is the normal case */
    fun observe(id: String): Flow<StagedPage?>

    /** @return the new id; the editor closed the copy before, see [LocalPages.renew] */
    suspend fun renew(id: String): String

    /** the server said that it does not have the page any more; the editor wrote its copy before */
    suspend fun onDeletedOnServer(id: String)

    suspend fun retry(id: String)

    /**
     * Makes a new page of one the server deleted, which registers under a new id once [renew] gave it one
     *
     * @param text what the editor shows
     */
    suspend fun createAgain(id: String, text: String)

    suspend fun discard(id: String): DiscardOutcome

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
) {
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

        override suspend fun renew(id: String): String {
            val newId = withContext(NonCancellable + Dispatchers.IO) { local.renew(id) }
            scheduler.sendNow()
            return newId
        }

        override suspend fun onDeletedOnServer(id: String) = withContext(Dispatchers.IO) { local.onDeletedOnServer(id) }

        override suspend fun retry(id: String) {
            withContext(Dispatchers.IO) { local.retry(id) }
            scheduler.sendNow()
        }

        override suspend fun createAgain(id: String, text: String) = withContext(NonCancellable + Dispatchers.IO) {
            local.onDeletedOnServer(id, text)
            local.retry(id)
        }

        override suspend fun discard(id: String) = discard(wiki, id)

        override suspend fun dropDiscarded(id: String) = withContext(NonCancellable + Dispatchers.IO) { local.dropDiscarded(id) }
    }

    /** Gives refused pages their new ids while the app runs, see [LocalPages.renew] */
    fun start(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            combine(pages, openDocuments.copiesFlow) { _, open -> open }.conflate().collect { open ->
                try {
                    renewRefused(open)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e) { "Could not give a refused page a new id" }
                }
            }
        }
    }

    /** an open page belongs to its editor, which does this itself, see `DocumentSession` */
    private suspend fun renewRefused(open: Set<CopyOfPage>) {
        val wiki = wikis.current() ?: return
        val opened = open.idsIn(wiki.documents)
        val refused = wiki.localPages.all().filter { it.needsNewId && it.id !in opened }
        if (refused.isEmpty()) return
        withContext(NonCancellable) { refused.forEach { wiki.localPages.renew(it.id) } }
        scheduler.sendNow()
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

/** @param register sends the registrations that are due and waits for the answer */
internal suspend fun discardLocal(local: LocalPages, id: String, register: suspend () -> Unit): DiscardOutcome = withContext(Dispatchers.IO) {
    val page = local.get(id) ?: return@withContext DiscardOutcome.Discarded
    val given = if (page.isPage) listOf(page) else listOf(page) + local.contentsOf(page)
    val uncertain = given.filter { it.state == PageState.Staged && it.sent }
    if (uncertain.isNotEmpty()) {
        // only the server knows whether it has them: the same registration again gives the same answer
        uncertain.forEach { local.dueNow(it.id) }
        register()
    }
    val now = given.mapNotNull { local.get(it.id) }
    val onServer = now.firstOrNull { it.state == PageState.Done }
    when {
        now.any { it.state == PageState.Staged && it.sent } -> DiscardOutcome.NeedsConnection
        // of a folder that is there, or a page in it that is: nothing is discarded, the user sees what is where
        onServer != null -> DiscardOutcome.OnServer(onServer.currentPath)
        else -> {
            local.discard(id)
            DiscardOutcome.Discarded
        }
    }
}
