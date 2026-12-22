package de.markusressel.mkdocseditor.data.persistence

import de.markusressel.mkdocseditor.data.persistence.base.PersistenceManagerBase
import de.markusressel.mkdocseditor.data.persistence.base.WikiDatabase
import de.markusressel.mkdocseditor.data.persistence.entity.DocumentContentEntity
import de.markusressel.mkdocseditor.data.persistence.entity.DocumentContentEntity_
import io.objectbox.query.QueryBuilder.StringOrder
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DocumentContentPersistenceManager @Inject constructor(
    database: WikiDatabase,
    private val documentPersistenceManager: DocumentPersistenceManager,
) : PersistenceManagerBase<DocumentContentEntity>(database, DocumentContentEntity::class) {

    fun findByDocumentId(documentId: String): DocumentContentEntity? =
        findUnique(DocumentContentEntity_.documentId.equal(documentId, StringOrder.CASE_SENSITIVE))

    /**
     * Updates or creates a DocumentContentEntity with the given data and saves it in the database. All in one
     * transaction: the background sync and the editor write to the same row, and neither may undo the other.
     *
     * @param documentId the documentId for reference
     * @param text the text content of the document
     * @param modtime the modtime of the document in the tree when [text] was fetched from the server; null for a text
     * from elsewhere
     */
    fun insertOrUpdate(
        documentId: String,
        text: String? = null,
        modtime: Long? = null,
        selection: Int? = null,
        zoomLevel: Float? = null,
        panX: Float? = null,
        panY: Float? = null
    ) {
        boxStore.runInTx {
            val entity = findByDocumentId(documentId) ?: DocumentContentEntity(documentId = documentId)

            entity.date = System.currentTimeMillis()
            text?.let {
                entity.text = it
                entity.modtime = modtime ?: 0
            }
            selection?.let { entity.selection = it }
            zoomLevel?.let { entity.zoomLevel = it }
            panX?.let { entity.panX = it }
            panY?.let { entity.panY = it }

            val document = documentPersistenceManager.findById(documentId)
            entity.documentEntity.target = document
            standardOperation().put(entity)

            // every observer of documents hears about this, so only when it changes something
            if (document != null && document.content.targetId != entity.entityId) {
                document.content.target = entity
                documentPersistenceManager.standardOperation().put(document)
            }
        }
    }

    /** @return the content of the documents that was stored since [date] (ms since the epoch) */
    fun storedSince(date: Long): List<DocumentContentEntity> =
        standardOperation().query(DocumentContentEntity_.date.greaterOrEqual(date)).build().use { it.find() }

    /** the paths the page had while something could still need its links from there, see [rememberPath] */
    fun formerPathsOf(documentId: String): List<String> =
        findByDocumentId(documentId)?.formerPaths?.lines().orEmpty()

    /** Notes that the page was at [path] before, if there is a text of it */
    fun rememberPath(documentId: String, path: String) = boxStore.runInTx {
        val entity = findByDocumentId(documentId) ?: return@runInTx
        val paths = entity.formerPaths?.lines().orEmpty()
        if (path in paths) return@runInTx
        entity.formerPaths = (paths + path).joinToString("\n")
        standardOperation().put(entity)
    }

    /** Nothing needs the former paths of the pages any more */
    fun forgetPaths() = boxStore.runInTx {
        val moved = standardOperation().query(DocumentContentEntity_.formerPaths.notNull()).build().use { it.find() }
        standardOperation().put(moved.onEach { it.formerPaths = null })
    }

    fun remove(documentId: String) {
        findByDocumentId(documentId)?.let { standardOperation().remove(it) }
    }

    /** Removes the cached content of all documents other than the given ones */
    fun deleteAllExcept(documentIds: Collection<String>) {
        val kept = findIds(
            DocumentContentEntity_.documentId.oneOf(documentIds.toTypedArray(), StringOrder.CASE_SENSITIVE)
        )
        standardOperation().removeByIds(findIds(DocumentContentEntity_.entityId.notOneOf(kept)).toList())
    }
}
