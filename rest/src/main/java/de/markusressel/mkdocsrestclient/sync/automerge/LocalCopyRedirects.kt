package de.markusressel.mkdocsrestclient.sync.automerge

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

/**
 * Follows moves of documents for the local copies. Document ids derive from paths, so a move
 * on the server changes the id. A copy stored under the old id, maybe with edits made offline,
 * is re-keyed to the new id before the document is opened again (docs/references.md section 7
 * of the backend). A connected session learns the new id from `document-renamed` instead.
 *
 * The copies and the server always come together as [Copies], so an answer never re-keys the copies of another server.
 */
class LocalCopyRedirects {

    /**
     * The local copies of one server and account
     *
     * @param store never one that follows the selection: the user may select another server until the answer is there
     * @param lookup asks that server about at most [MAX_IDS_PER_LOOKUP] ids at once, and returns the
     * new id of the documents that moved. An id without an answer did not move, or the document is
     * gone. It throws if there is no answer (offline, server error).
     */
    class Copies(
        internal val store: LocalDocumentStore,
        internal val lookup: suspend (oldIds: List<String>) -> Map<String, String>,
    )

    private val mutex = Mutex()

    /**
     * Asks the server about every stored copy and re-keys the moved ones. Copies whose
     * documents are gone stay where they are.
     *
     * @return old id to new id of the re-keyed copies
     */
    suspend fun followAll(copies: Copies): Map<String, String> = follow(copies, extraId = null)

    /**
     * @param extraId an id without a stored copy to look up too
     * @return old id to new id of every moved id that was looked up
     */
    private suspend fun follow(copies: Copies, extraId: String?): Map<String, String> = mutex.withLock {
        val store = copies.store
        val ids = store.ids()
        val toLookUp = if (extraId != null && extraId !in ids) ids + extraId else ids
        val answers = toLookUp.chunked(MAX_IDS_PER_LOOKUP).flatMap { copies.safeLookup(it).toList() }
        buildMap {
            answers.forEach { (oldId, newId) ->
                if (newId != oldId) {
                    if (oldId in ids) {
                        store.move(oldId, newId)
                        Timber.i("Local copy of $oldId follows the move to $newId")
                    }
                    put(oldId, newId)
                }
            }
        }
    }

    /**
     * Follows moves before [documentId] is opened: re-keys every moved copy, so a copy held
     * under an old id of this document is found under its id.
     *
     * @return the id to open: [documentId], or its new id if it moved
     */
    suspend fun beforeOpening(copies: Copies, documentId: String): String =
        follow(copies, extraId = documentId)[documentId] ?: documentId

    private suspend fun Copies.safeLookup(ids: List<String>): Map<String, String> = try {
        lookup(ids)
    } catch (e: Exception) {
        Timber.w(e, "Could not look up the moves of ${ids.size} ids")
        emptyMap()
    }

    companion object {
        /** the limit of the server for `GET /moved/` */
        const val MAX_IDS_PER_LOOKUP = 200
    }
}
