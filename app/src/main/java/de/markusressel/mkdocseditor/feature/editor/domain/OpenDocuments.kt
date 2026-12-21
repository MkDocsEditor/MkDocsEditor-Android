package de.markusressel.mkdocseditor.feature.editor.domain

import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWiki
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The local copy of a page. The id alone does not name it: two wikis share ids, see [BoundWiki].
 *
 * @param store the copies of one server and account, never the store that follows the selection
 */
internal data class CopyOfPage(val store: LocalDocumentStore, val documentId: String)

/** @return the ids of those in [store] */
internal fun Collection<CopyOfPage>.idsIn(store: LocalDocumentStore): Set<String> =
    filter { it.store === store }.mapTo(mutableSetOf()) { it.documentId }

/**
 * The documents open in an editor. Their connection brings their changes to the server, they do
 * not need the background upload.
 */
@Singleton
internal class OpenDocuments @Inject constructor() {
    private val documents = MutableStateFlow<Map<Any, CopyOfPage>>(emptyMap())

    val copies: Set<CopyOfPage> get() = documents.value.values.toSet()
    val copiesFlow = documents.map { it.values.toSet() }

    /** @param document the document [owner] has open, null if none */
    fun set(owner: Any, document: CopyOfPage?) {
        documents.update { old -> if (document != null) old + (owner to document) else old - owner }
    }
}
