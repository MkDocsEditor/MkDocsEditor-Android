package de.markusressel.mkdocseditor.feature.print.domain

import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.data.persistence.DocumentContentPersistenceManager
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeTextDocument
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** the text of the local Automerge copy of a page, and whether it has changes the server is not known to have */
internal class LocalText(val text: String, val unsynced: Boolean)

/**
 * The text that is printed (`docs/pdf.md` of the backend, section 5):
 * 1. what the editor shows when printing from it: the stored copies follow the typing with a delay
 * 2. the local Automerge copy, if it has changes the server does not have yet
 * 3. the server's text: the local copy is only updated while the page is open, and can be months old
 * 4. offline, the stored text, which the background sync keeps up to date, else the local copy
 *
 * Each is only read when the ones before it gave nothing.
 *
 * @return null if neither the device nor the server has the page
 */
internal suspend fun printText(
    live: String?,
    local: () -> LocalText?,
    server: suspend () -> String?,
    stored: () -> String?,
): String? {
    live?.let { return it }
    val copy = local()
    if (copy?.unsynced == true) return copy.text
    return server() ?: stored() ?: copy?.text
}

/**
 * Reads the text of a page for a print, see [printText]
 */
internal class PrintTextSource(
    private val localDocumentStore: LocalDocumentStore,
    private val storedText: (documentId: String) -> String?,
    private val serverText: suspend (documentId: String) -> String?,
) {
    @Inject
    constructor(
        localDocumentStore: LocalDocumentStore,
        documentContentPersistenceManager: DocumentContentPersistenceManager,
        restClient: IMkDocsRestClient,
    ) : this(
        localDocumentStore = localDocumentStore,
        storedText = { documentContentPersistenceManager.findByDocumentId(it)?.text },
        serverText = { documentId ->
            restClient.getDocumentContent(documentId).fold(
                success = { it },
                failure = { e ->
                    // offline, the copies on the device
                    Timber.w(e) { "Could not load page $documentId from the server for the print" }
                    null
                },
            )
        },
    )

    /**
     * @param origin the server of the selected account (`host:port`): ids come from the path, so the store can hold a
     * copy of another server under the same id, which must not print
     * @param liveText the text the editor shows, null outside the editor
     */
    suspend fun load(documentId: String, origin: String?, liveText: String?): String? = withContext(Dispatchers.IO) {
        printText(
            live = liveText,
            local = { readOrNull("the local copy") { localText(documentId, origin) } },
            server = { serverText(documentId) },
            stored = { readOrNull("the stored text") { storedText(documentId) } },
        )
    }

    private fun localText(documentId: String, origin: String?): LocalText? {
        val stored = localDocumentStore.load(documentId)?.takeUnless { it.isFromOtherServer(origin) } ?: return null
        return LocalText(AutomergeTextDocument.load(stored.documentState).text, stored.hasUnsyncedChanges)
    }

    private inline fun <T> readOrNull(what: String, read: () -> T?): T? = try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w(e) { "Could not read $what of a page for the print" }
        null
    }
}
