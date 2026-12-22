package de.markusressel.mkdocseditor.feature.editor.domain

import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWiki
import de.markusressel.mkdocseditor.service.StagedFilesScheduler
import de.markusressel.mkdocseditor.service.UnsyncedChangesWork
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.CopyLineage
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.SyncedDocument
import de.markusressel.mkdocsrestclient.sync.automerge.UnreadableCopyException
import de.markusressel.mkdocsrestclient.sync.text.TextDiff
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Puts links into a page without the editor they were added in, which can be closed, or wait until another editor of the page
 * lets go of the document. The files go to the server meanwhile, and must not end up there without a link to them.
 *
 * The one who has the document takes them: an editor that shows the page, or this class when nobody has it open. They are in
 * the copy on the disk at once.
 */
@Singleton
internal class PageInserter @Inject constructor(
    private val openDocuments: OpenDocuments,
    private val factory: SyncedDocumentFactory,
    private val scheduler: StagedFilesScheduler,
    private val unsyncedChanges: UnsyncedChangesWork,
) {
    /** for work that goes on when its editor is closed */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Call on the main thread. @return false when the page takes no edits, see [insertInto] */
    suspend operator fun invoke(wiki: BoundWiki, documentId: String, insertion: PageInsertion): Boolean =
        openDocuments.insertInto(BoundPages(wiki), documentId, insertion)

    /** The copies of one server and account, and what happens with a changed one */
    interface Pages {
        val copies: LocalDocumentStore

        /** the id of a page the server refused can change, see [LocalPages.currentIdOf] */
        suspend fun currentIdOf(documentId: String): String

        /** @throws UnreadableCopyException when the copy can't be read now */
        suspend fun open(documentId: String): SyncedDocument

        /** @param lineage of the document that took the links: the files have to register with its actor */
        suspend fun onInserted(documentId: String, lineage: CopyLineage)
    }

    private inner class BoundPages(private val wiki: BoundWiki) : Pages {
        override val copies get() = wiki.documents

        override suspend fun currentIdOf(documentId: String) = withContext(Dispatchers.IO) { wiki.localPages.currentIdOf(documentId) }

        // it never connects: the background upload brings the changes to the server
        override suspend fun open(documentId: String) = withContext(Dispatchers.IO) {
            factory.create(wiki, documentId, object : AutomergeDocumentSyncManager.Listener {})
        }

        override suspend fun onInserted(documentId: String, lineage: CopyLineage) {
            val registersAgain = withContext(Dispatchers.IO) { wiki.localPages.onActorAdded(wiki.localPages.owner, documentId, lineage) }
            if (registersAgain) scheduler.sendNow()
            // an upload of this page that had to give way does not try it again in the same run
            if (CopyOfPage(wiki.documents, documentId) !in openDocuments.copies) unsyncedChanges.request()
        }
    }
}

/**
 * Puts [insertion] into a page exactly once. An editor that is just opening or closing the page gets a moment for that.
 *
 * @return false when nobody could: the page has no copy that can be read, or is read-only, or was deleted
 */
internal suspend fun OpenDocuments.insertInto(pages: PageInserter.Pages, documentId: String, insertion: PageInsertion): Boolean {
    repeat(INSERT_TRIES) { count ->
        if (count > 0) delay(INSERT_AGAIN_MS)
        val id = pages.currentIdOf(documentId)
        val lineage = insert(CopyOfPage(pages.copies, id), insertion) {
            // it can have got another one while this waited for its turn
            if (pages.currentIdOf(documentId) == id) insertAlone(pages, id, insertion) else null
        }
        if (lineage != null) {
            pages.onInserted(id, lineage)
            return true
        }
    }
    return false
}

private suspend fun insertAlone(pages: PageInserter.Pages, documentId: String, insertion: PageInsertion): CopyLineage? {
    val document = try {
        pages.open(documentId)
    } catch (e: UnreadableCopyException) {
        Timber.e(e) { "Could not read the copy of $documentId to add links to it" }
        return null
    }
    try {
        val version = document.version ?: return null
        val text = document.text ?: return null
        document.applyLocalEdit(version, text, TextDiff.diff(text, insertion.insertInto(text))) ?: return null
        return document.lineage
    } finally {
        // writes the copy, or leaves it with the store until it can be written
        document.shutdown()
    }
}

private const val INSERT_TRIES = 50
private const val INSERT_AGAIN_MS = 200L
