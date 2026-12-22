package de.markusressel.mkdocseditor.service

import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.feature.editor.domain.CopyOfPage
import de.markusressel.mkdocseditor.feature.editor.domain.OpenDocuments
import de.markusressel.mkdocseditor.feature.editor.domain.SyncedDocumentFactory
import de.markusressel.mkdocseditor.feature.editor.domain.TooLargeCopies
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWiki
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocsrestclient.sync.automerge.UnreadableCopyException
import de.markusressel.mkdocsrestclient.sync.automerge.UnsyncedUploadWatcher
import de.markusressel.mkdocsrestclient.sync.automerge.loadOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/**
 * Brings the unsynced changes of the local copies to the server, one document at a time.
 *
 * A copy only goes to the server it came from: older ids are hashes of paths, so the same id on
 * another backend can be another page. Old copies that do not know their server wait until they are opened.
 *
 * A run stays with the server and account that were selected when it began. When the user selects another one, it ends
 * after the current document, and the run for the other one follows, see [UnsyncedChangesScheduler].
 */
internal class UploadUnsyncedChanges(
    /** the copies of the selected server and account, null when none may go to a server */
    private val source: suspend () -> Source?,
) {
    /** The local copies of one server and account, and how they get to that server */
    interface Source {
        val origin: String

        val isSelected: Boolean

        fun pending(): Set<String>

        /** finds the copies with changes again, see [pending] */
        suspend fun scan()

        fun originOf(documentId: String): String?

        suspend fun upload(documentId: String): Outcome

        fun onTooLarge(documentId: String)

        /** the server does not have the page any more */
        suspend fun onDeleted(documentId: String)
    }

    enum class Outcome {
        Done,
        Unreachable,
        SignedOut,

        /** the server does not have the page any more */
        Deleted,

        /** the server refused the changes as too large, another try would send them again */
        TooLarge,
    }

    enum class Result { Finished, TryAgainLater }

    @Inject
    constructor(
        wikis: BoundWikis,
        pendingUploads: PendingUploads,
        factory: SyncedDocumentFactory,
        tooLargeCopies: TooLargeCopies,
        openDocuments: OpenDocuments,
    ) : this(source = { wikis.current()?.let { BoundSource(it, pendingUploads, factory, tooLargeCopies, openDocuments) } })

    suspend operator fun invoke(): Result {
        val source = source() ?: return Result.Finished
        source.scan()
        // uploading takes a while, and another document may get changes meanwhile
        val attempted = mutableSetOf<String>()
        while (source.isSelected) {
            val documentId = source.pending().firstOrNull { it !in attempted } ?: return Result.Finished
            attempted += documentId
            if (source.originOf(documentId) != source.origin) continue
            val outcome = try {
                source.upload(documentId)
            } catch (e: UnreadableCopyException) {
                // it must not keep the others from the server, and opening the page deals with it
                Timber.e(e) { "Could not upload the changes of $documentId" }
                continue
            }
            when (outcome) {
                Outcome.Done -> Unit
                Outcome.TooLarge -> {
                    Timber.w { "The server refused the changes of $documentId as too large" }
                    source.onTooLarge(documentId)
                }
                Outcome.Deleted -> {
                    Timber.w { "The server no longer has $documentId, its changes stay on this device" }
                    source.onDeleted(documentId)
                }
                Outcome.SignedOut -> return Result.Finished
                // the next documents would only wait for the same server
                Outcome.Unreachable -> return Result.TryAgainLater
            }
        }
        return Result.Finished
    }

    private class BoundSource(
        private val wiki: BoundWiki,
        private val pendingUploads: PendingUploads,
        private val factory: SyncedDocumentFactory,
        private val tooLargeCopies: TooLargeCopies,
        private val openDocuments: OpenDocuments,
    ) : Source {
        override val origin = wiki.owner.origin

        override val isSelected get() = wiki.isSelected()

        // the text of a page the server deleted has nowhere to go until the user decides
        override fun pending() = pendingUploads.of(wiki.documents) - wiki.localPages.rejectedIds()

        override suspend fun scan() = withContext(Dispatchers.IO) { wiki.documents.scanUnsynced() }

        override fun originOf(documentId: String) = wiki.documents.loadOrNull(documentId)?.origin

        override fun onTooLarge(documentId: String) = tooLargeCopies.set(CopyOfPage(wiki.documents, documentId), true)

        override suspend fun onDeleted(documentId: String) = withContext(Dispatchers.IO) { wiki.localPages.onDeletedOnServer(documentId) }

        /** An editor that opens the page ends the upload: its own connection brings the changes to the server */
        override suspend fun upload(documentId: String): Outcome = coroutineScope {
            val upload = async(start = CoroutineStart.LAZY) { connectAndWait(documentId) }
            val holder = object : OpenDocuments.Holder {
                override val isEditor get() = false

                override suspend fun letGo() = upload.cancelAndJoin()

                override fun onFree() = Unit
            }
            try {
                if (!openDocuments.take(holder, CopyOfPage(wiki.documents, documentId), insist = false)) upload.cancel()
                upload.await()
            } catch (e: CancellationException) {
                // not the run itself
                currentCoroutineContext().ensureActive()
                Timber.d { "An editor has $documentId, its changes go with that connection" }
                Outcome.Done
            } finally {
                // also when the run ends: the document writes its copy first
                withContext(NonCancellable) { upload.cancelAndJoin() }
                openDocuments.leave(holder)
            }
        }

        private suspend fun connectAndWait(documentId: String): Outcome {
            val watcher = UnsyncedUploadWatcher()
            val document = factory.create(wiki, documentId, watcher)
            try {
                if (!document.hasUnsyncedChanges) return Outcome.Done
                withContext(Dispatchers.Main) { document.connect() }
                val result = withTimeoutOrNull(UPLOAD_TIMEOUT_MS) { watcher.await() }
                Timber.d { "Upload of the changes of $documentId: ${result ?: "no answer"}" }
                return when (result) {
                    null -> Outcome.Unreachable
                    UnsyncedUploadWatcher.Result.SignedOut -> Outcome.SignedOut
                    UnsyncedUploadWatcher.Result.TooLarge -> Outcome.TooLarge
                    UnsyncedUploadWatcher.Result.Deleted -> Outcome.Deleted
                    UnsyncedUploadWatcher.Result.Uploaded, UnsyncedUploadWatcher.Result.Refused -> Outcome.Done
                }
            } finally {
                // writes the copy with what the server confirmed
                withContext(NonCancellable + Dispatchers.Main) { document.shutdown() }
            }
        }
    }

    private companion object {
        const val UPLOAD_TIMEOUT_MS = 30_000L
    }
}
