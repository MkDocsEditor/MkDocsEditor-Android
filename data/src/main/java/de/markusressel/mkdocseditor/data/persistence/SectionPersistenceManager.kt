package de.markusressel.mkdocseditor.data.persistence

import de.markusressel.mkdocseditor.data.persistence.base.PersistenceManagerBase
import de.markusressel.mkdocseditor.data.persistence.base.WikiDatabase
import de.markusressel.mkdocseditor.data.persistence.entity.DocumentEntity
import de.markusressel.mkdocseditor.data.persistence.entity.SectionEntity
import de.markusressel.mkdocseditor.data.persistence.entity.SectionEntity_
import io.objectbox.query.QueryBuilder.StringOrder
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SectionPersistenceManager @Inject constructor(
    database: WikiDatabase,
    private val documentPersistenceManager: DocumentPersistenceManager,
    private val documentContentPersistenceManager: DocumentContentPersistenceManager,
    private val resourcePersistenceManager: ResourcePersistenceManager,
    private val documentLayoutPersistenceManager: DocumentLayoutPersistenceManager,
) : PersistenceManagerBase<SectionEntity>(database, SectionEntity::class) {

    /**
     * Find a section by it's document id (not the database entity id)
     */
    fun findById(sectionId: String): SectionEntity? = findUnique(byId(sectionId))

    /**
     * Find a section by it's document id (not the database entity id)
     */
    fun findByIdFlow(sectionId: String): Flow<SectionEntity?> = observeFirst(byId(sectionId))

    /**
     * Reads a section and everything below it in one read transaction. Relations load lazily: outside a transaction, a
     * new tree written in between leaves the old section without its folders, pages and files.
     */
    fun <T> readTree(sectionId: String, convert: (SectionEntity) -> T): T? =
        boxStore.callInReadTx { findById(sectionId)?.let(convert) }

    /**
     * Replaces the whole tree with the given one. The cached content and the layout of the documents stay, unless a
     * document is not part of the new tree.
     *
     * @param addLocal adds the pages and folders the server does not have, see [addLocalDocument]. It returns the ids of
     * the pages that keep their content and layout although the new tree does not have them.
     */
    fun insertOrUpdateRoot(newData: SectionEntity, addLocal: () -> Collection<String> = { emptyList() }) {
        boxStore.runInTx {
            documentPersistenceManager.deleteAll()
            resourcePersistenceManager.deleteAll()
            deleteAll()

            val documentIds = mutableListOf<String>()
            insert(newData, documentIds)
            documentIds += addLocal()
            documentContentPersistenceManager.deleteAllExcept(documentIds)
            documentLayoutPersistenceManager.deleteAllExcept(documentIds)
        }
    }

    private fun insert(section: SectionEntity, documentIds: MutableList<String>) {
        standardOperation().put(section)

        section.documents.forEach { document ->
            documentIds.add(document.id)
            document.parentSection.target = section
            insertWithContent(document)
        }

        section.resources.forEach { resource ->
            resource.parentSection.target = section
            resourcePersistenceManager.standardOperation().put(resource)
        }

        section.subsections.forEach { subsection ->
            subsection.parentSection.target = section
            insert(subsection, documentIds)
        }
    }

    private fun insertWithContent(document: DocumentEntity) {
        val content = documentContentPersistenceManager.findByDocumentId(document.id)
        document.content.target = content
        documentPersistenceManager.standardOperation().put(document)

        if (content != null) {
            content.documentEntity.target = document
            documentContentPersistenceManager.standardOperation().put(content)
        }
    }

    /** Removes the rows of the pages and folders the server does not have. Their content and layout stay. */
    fun removeLocal() {
        documentPersistenceManager.standardOperation().removeByIds(documentPersistenceManager.localIds().toList())
        standardOperation().removeByIds(findIds(SectionEntity_.local.equal(true)).toList())
    }

    /** Adds the row of a folder the server does not have. @return the row */
    fun addLocalSection(parentSection: SectionEntity, id: String, name: String): SectionEntity {
        val section = SectionEntity(id = id, name = name, local = true)
        section.parentSection.target = parentSection
        standardOperation().put(section)
        parentSection.subsections.add(section)
        parentSection.subsections.applyChangesToDb()
        return section
    }

    /** Tells the observers of the tree about changed pages: they only watch the folders */
    fun touchRoot(rootId: String) {
        findById(rootId)?.let { standardOperation().put(it) }
    }

    /** Adds the row of a page the server does not have, with the content stored under its id */
    fun addLocalDocument(parentSection: SectionEntity, document: DocumentEntity) {
        document.parentSection.target = parentSection
        insertWithContent(document)
    }

    /**
     * Deletes the section with the given [sectionId] from the persistence.
     *
     * @param sectionId ID of the section
     */
    fun delete(sectionId: String) {
        standardOperation().removeByIds(findIds(byId(sectionId)).toList())
    }

    /** Removes the whole tree and all cached content */
    fun deleteTreeAndContent() {
        boxStore.runInTx {
            documentContentPersistenceManager.deleteAll()
            resourcePersistenceManager.deleteAll()
            documentPersistenceManager.deleteAll()
            deleteAll()
        }
    }

    private fun byId(sectionId: String) = SectionEntity_.id.equal(sectionId, StringOrder.CASE_SENSITIVE)
}
