package de.markusressel.mkdocseditor.feature.print.domain

import com.github.ajalt.timberkt.Timber
import com.github.kittinunf.fuel.core.FuelError
import de.markusressel.mkdocseditor.data.persistence.DocumentContentPersistenceManager
import de.markusressel.mkdocseditor.feature.filebrowser.data.DocumentData
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.RequestKind
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeTextDocument
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** the text of the local Automerge copy of a page, and whether it has changes the server is not known to have */
internal class LocalText(val text: String, val unsynced: Boolean)

/**
 * Why the server gave no text of a page: it is out of reach ([OFFLINE]), the page is not there any more ([GONE]), it
 * refused it ([REFUSED], the session ended), or another error ([FAILED])
 */
internal enum class UnavailableReason { OFFLINE, GONE, REFUSED, FAILED }

/** what the server answered for the text of a page */
internal sealed interface ServerText {
    data class Text(val text: String) : ServerText
    data class Unavailable(val reason: UnavailableReason) : ServerText
}

internal fun unavailableReasonOf(error: FuelError): UnavailableReason = when (error.response.statusCode) {
    // no answer at all: no network, a timeout
    -1 -> UnavailableReason.OFFLINE
    404 -> UnavailableReason.GONE
    401, 403 -> UnavailableReason.REFUSED
    else -> UnavailableReason.FAILED
}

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

/** the text stored on the device, with the modtime of the document when it was fetched (0 if unknown) */
internal class StoredText(val text: String, val modtime: Long)

/** the texts of the pages of a folder print, by document id, and the pages there is no text of */
internal class FolderTexts(
    val texts: Map<String, String>,
    val unavailable: List<Pair<DocumentData, UnavailableReason>>,
)

/**
 * The texts of a folder print (`docs/pdf.md` of the backend, section 7), each page by the rules of [printText], except
 * that a stored text fetched at the modtime the tree still has is taken without asking the server, as in the web
 * client: a folder would otherwise ask for every page. Once the server is out of reach or refuses, the other pages are
 * not asked for: each would wait for it again.
 *
 * @param progress how many pages are done, after each one
 */
internal suspend fun folderTexts(
    documents: List<DocumentData>,
    local: (DocumentData) -> LocalText?,
    server: suspend (DocumentData) -> ServerText,
    stored: (DocumentData) -> StoredText?,
    progress: (done: Int) -> Unit = {},
): FolderTexts {
    val texts = LinkedHashMap<String, String>()
    val unavailable = mutableListOf<Pair<DocumentData, UnavailableReason>>()
    var stopped: UnavailableReason? = null
    documents.forEachIndexed { index, document ->
        val copy = local(document)
        var reason = stopped
        val saved = stored(document)
        var text = copy?.takeIf { it.unsynced }?.text
        if (text == null && saved != null && saved.modtime != 0L && saved.modtime == document.modtime.time) text = saved.text
        if (text == null && stopped == null) {
            when (val answer = server(document)) {
                is ServerText.Text -> text = answer.text
                is ServerText.Unavailable -> {
                    reason = answer.reason
                    if (answer.reason == UnavailableReason.OFFLINE || answer.reason == UnavailableReason.REFUSED) {
                        stopped = answer.reason
                    }
                }
            }
        }
        text = text ?: saved?.text ?: copy?.text
        if (text != null) texts[document.id] = text else unavailable += document to (reason ?: UnavailableReason.FAILED)
        progress(index + 1)
    }
    return FolderTexts(texts, unavailable)
}

/**
 * Reads the text of a page for a print, see [printText]
 */
internal class PrintTextSource(
    private val localDocumentStore: LocalDocumentStore,
    private val storedText: (documentId: String) -> StoredText?,
    private val serverText: suspend (documentId: String) -> ServerText,
) {
    @Inject
    constructor(
        localDocumentStore: LocalDocumentStore,
        documentContentPersistenceManager: DocumentContentPersistenceManager,
        restClient: IMkDocsRestClient,
    ) : this(
        localDocumentStore = localDocumentStore,
        storedText = { documentContentPersistenceManager.findByDocumentId(it)?.let { stored -> StoredText(stored.text, stored.modtime) } },
        serverText = { documentId ->
            // a slow server is not waited for long: the device has a stored copy
            restClient.getDocumentContent(documentId, RequestKind.Blocking).fold(
                success = { ServerText.Text(it) },
                failure = { e ->
                    // offline, the copies on the device
                    Timber.w(e) { "Could not load page $documentId from the server for the print" }
                    ServerText.Unavailable(unavailableReasonOf(e))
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
            server = { (serverText(documentId) as? ServerText.Text)?.text },
            stored = { readOrNull("the stored text") { storedText(documentId)?.text } },
        )
    }

    /** the texts of the pages of a folder print, see [folderTexts] and [load] */
    suspend fun loadFolder(
        documents: List<DocumentData>,
        origin: String?,
        progress: (done: Int) -> Unit,
    ): FolderTexts = withContext(Dispatchers.IO) {
        folderTexts(
            documents = documents,
            local = { readOrNull("the local copy") { localText(it.id, origin) } },
            server = { serverText(it.id) },
            stored = { readOrNull("the stored text") { storedText(it.id) } },
            progress = progress,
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
