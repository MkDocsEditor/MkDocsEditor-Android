package de.markusressel.mkdocseditor.feature.uploads.domain

import de.markusressel.mkdocseditor.data.persistence.DocumentContentPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.DocumentLayoutPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.DocumentPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.ResourcePersistenceManager
import de.markusressel.mkdocseditor.data.persistence.SavedDocumentView
import de.markusressel.mkdocseditor.data.persistence.SectionPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.base.WikiDatabase
import io.objectbox.BoxStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What the device keeps of single pages for offline use and for the next visit, of one wiki, see [BoundWiki] */
internal interface PageMemory {
    /**
     * Stores the text of a page for offline use
     *
     * @param modtime of the page when the text was fetched, null for a text from elsewhere
     */
    suspend fun saveText(documentId: String, text: String, modtime: Long? = null)

    /** stores what the editor shows, see [saveText] */
    suspend fun saveEditorState(documentId: String, text: String, selection: Int)

    suspend fun splitRatio(documentId: String): Float?

    suspend fun saveSplitRatio(documentId: String, ratio: Float)

    suspend fun view(documentId: String): SavedDocumentView?

    suspend fun saveView(documentId: String, view: SavedDocumentView)
}

internal class PageStore(database: BoxStore) : PageMemory {
    // a database that never switches
    private val database = WikiDatabase(database)
    val documents = DocumentPersistenceManager(this.database)
    val contents = DocumentContentPersistenceManager(this.database, documents)
    private val layouts = DocumentLayoutPersistenceManager(this.database)

    /** the whole tree of the wiki */
    val sections = SectionPersistenceManager(this.database, documents, contents, ResourcePersistenceManager(this.database), layouts)

    fun moveLayout(documentId: String, newId: String) = layouts.move(documentId, newId)

    override suspend fun saveText(documentId: String, text: String, modtime: Long?) = withContext(Dispatchers.IO) {
        contents.insertOrUpdate(documentId = documentId, text = text, modtime = modtime)
    }

    override suspend fun saveEditorState(documentId: String, text: String, selection: Int) = withContext(Dispatchers.IO) {
        contents.insertOrUpdate(documentId = documentId, text = text, selection = selection, zoomLevel = 1F, panX = 0F, panY = 0F)
    }

    override suspend fun splitRatio(documentId: String): Float? = withContext(Dispatchers.IO) { layouts.getSplitRatio(documentId) }

    override suspend fun saveSplitRatio(documentId: String, ratio: Float) = withContext(Dispatchers.IO) {
        layouts.saveSplitRatio(documentId, ratio)
    }

    override suspend fun view(documentId: String): SavedDocumentView? = withContext(Dispatchers.IO) { layouts.getView(documentId) }

    override suspend fun saveView(documentId: String, view: SavedDocumentView) = withContext(Dispatchers.IO) {
        layouts.saveView(documentId, view)
    }
}
