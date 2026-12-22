package de.markusressel.mkdocseditor.feature.filebrowser.data

import com.github.ajalt.timberkt.Timber
import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.result.Result
import com.github.kittinunf.result.map
import de.markusressel.mkdocseditor.data.persistence.DocumentPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.ResourcePersistenceManager
import de.markusressel.mkdocseditor.data.persistence.SectionPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.entity.DocumentEntity
import de.markusressel.mkdocseditor.data.persistence.entity.ResourceEntity
import de.markusressel.mkdocseditor.data.persistence.entity.SectionEntity
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.SyncStatusStore
import de.markusressel.mkdocseditor.feature.filebrowser.ui.FileBrowserViewModel.Companion.ROOT_SECTION_ID
import de.markusressel.mkdocseditor.feature.search.domain.SearchQuery
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWiki
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocseditor.util.Resource
import de.markusressel.mkdocseditor.util.networkBoundResource
import de.markusressel.mkdocsrestclient.BackendNotConfiguredException
import de.markusressel.mkdocsrestclient.document.DocumentModel
import de.markusressel.mkdocsrestclient.resource.ResourceModel
import de.markusressel.mkdocsrestclient.section.SectionModel
import io.objectbox.kotlin.query
import java.util.Date
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import org.mobilenativefoundation.store.store5.Fetcher
import org.mobilenativefoundation.store.store5.SourceOfTruth
import org.mobilenativefoundation.store.store5.StoreBuilder
import org.mobilenativefoundation.store.store5.impl.extensions.get
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DataRepository @Inject internal constructor(
    // these follow the selected wiki: only for reading what is stored now, never for an answer of a server
    private val sectionPersistenceManager: SectionPersistenceManager,
    private val documentPersistenceManager: DocumentPersistenceManager,
    private val resourcePersistenceManager: ResourcePersistenceManager,
    /** whatever comes from a server is stored through the wiki it was asked for */
    private val wikis: BoundWikis,
    private val syncStatusStore: SyncStatusStore,

    private val dataFactory: DataFactory,
) {

    /**
     * Flag indicating if a background sync is currently in progress
     *
     * @see [OfflineSyncWorker]
     */
    private val _backgroundSyncInProgress = MutableStateFlow(false)
    val backgroundSyncInProgress = _backgroundSyncInProgress.asStateFlow()

    fun setBackgroundSyncInProgress(inProgress: Boolean) {
        _backgroundSyncInProgress.value = inProgress
    }

    /**
     * Find all data that matches the given search
     */
    fun find(searchString: String): List<FoundItem> {
        val query = SearchQuery(searchString)

        // TODO:  this is pretty ugly and time/performance consuming
        //  is it, though?

        val sections = sectionPersistenceManager.standardOperation().query {
            // the root is not a result, like in the web client: it is where the search starts
            filter { section -> section.id != ROOT_SECTION_ID && query.matches(section.name) }
        }.find()

        val documents = documentPersistenceManager.standardOperation().query {
            filter { document ->
                query.matchesPage(
                    name = document.name,
                    title = document.title,
                    description = document.description,
                    tags = document.tags.orEmpty(),
                    text = document.content.target?.text ?: "",
                    searchExclude = document.searchExclude,
                )
            }
        }.find()

        val resources = resourcePersistenceManager.standardOperation().query {
            filter { resource -> query.matches(resource.name) }
        }.find()

        return sections.map { FoundItem(dataFactory.toSectionData(it), it.parentSection.target.folderNames()) } +
            documents.map { FoundItem(dataFactory.toDocumentData(it), it.parentSection.target.folderNames()) } +
            resources.map { FoundItem(dataFactory.toResourceData(it), it.parentSection.target.folderNames()) }
    }

    /** the names from below the root down to this section; the root itself has no parent */
    private fun SectionEntity?.folderNames(): List<String> = generateSequence(this) { it.parentSection.target }
        .filter { it.parentSection.target != null }
        .map { it.name }
        .toList()
        .asReversed()

    /**
     * @param item the [SectionData], [DocumentData] or [ResourceData]
     * @param path the names of the folders it is in, without the root
     */
    data class FoundItem(val item: Any, val path: List<String>)


    /** the tree a server answered with, and the wiki it is stored in */
    private class FetchedTree(private val wiki: BoundWiki, private val root: SectionEntity) {
        fun store() = wiki.pages.sections.insertOrUpdateRoot(root)
    }

    private val sourceOfTruth = SourceOfTruth.of<String, FetchedTree, SectionData>(
        reader = { sectionId ->
            // null tells the store that there is nothing yet: without it get() waits forever on an empty cache,
            // and a folder that is gone from the server never finishes loading
            observeStoredSection(sectionId)
        },
        // NOTE: this always stores the whole tree
        writer = { _, tree -> tree.store() },
        delete = { sectionId ->
            sectionPersistenceManager.delete(sectionId)
        },
        deleteAll = {
            sectionPersistenceManager.deleteAll()
        }
    )

    val sectionStore = StoreBuilder.from<String, FetchedTree, SectionData>(
        // NOTE: this always fetches the whole tree
        fetcher = Fetcher.of { fetchTree().get() },
        sourceOfTruth = sourceOfTruth,
    )
        // a cache in memory would keep showing the tree of the previous server after a switch
        .disableCache()
        .build()

    /**
     * The tree of the selected server. When another one was selected while the answer came, that one's tree is read
     * instead: the screens show it now.
     */
    private suspend fun fetchTree(): Result<FetchedTree, FuelError> {
        while (true) {
            val wiki = wikis.current() ?: return Result.error(FuelError.wrap(BackendNotConfiguredException()))
            val tree = fetchTree(wiki)
            // a switch from here on changes nothing: the tree goes into the wiki it came from
            if (wiki.isSelected()) return tree
            Timber.i { "Another wiki was selected while the tree was read, reading it again" }
        }
    }

    private suspend fun fetchTree(wiki: BoundWiki): Result<FetchedTree, FuelError> {
        val tree = wiki.client.getItemTree()
        // the server that answered, which may not be the selected one any more
        if (tree is Result.Success) syncStatusStore.setLastSync(wiki.backendId, Date())
        return tree.map { FetchedTree(wiki, it.asEntity()) }
    }

    private fun SectionModel.asEntity(parentSection: SectionEntity? = null): SectionEntity {
        val s = SectionEntity(0, this.id, this.name)
        s.parentSection.target = parentSection
        s.subsections.addAll(this.subsections.map { it.asEntity(parentSection = s) })
        s.documents.addAll(this.documents.map { it.asEntity(s) })
        s.resources.addAll(this.resources.map { it.asEntity(s) })
        return s
    }

    private fun DocumentModel.asEntity(parentSection: SectionEntity): DocumentEntity {
        val d = DocumentEntity(
            entityId = 0,
            type = type,
            id = id,
            name = name,
            filesize = filesize,
            modtime = modtime,
            title = title,
            metaTitle = meta?.title,
            description = meta?.description,
            icon = meta?.icon,
            status = meta?.status,
            tags = meta?.tags,
            searchExclude = meta?.searchExclude ?: false,
        )
        d.parentSection.target = parentSection
        return d
    }

    private fun ResourceModel.asEntity(parentSection: SectionEntity): ResourceEntity {
        val r = ResourceEntity(
            entityId = 0,
            type = type,
            id = id,
            name = name,
            filesize = filesize,
            modtime = modtime,
            modelRevision = modelRevision,
            thumbnail = thumbnail,
        )
        r.parentSection.target = parentSection
        return r
    }

    /** @param wiki where the document is: an open one stays with its wiki when another one is selected */
    @OptIn(ExperimentalCoroutinesApi::class)
    internal fun getDocument(wiki: BoundWiki, documentId: String): Flow<Resource<DocumentEntity?>> = networkBoundResource(
        query = {
            wiki.pages.documents.observeById(documentId)
        },
        fetch = {
            fetchTree(wiki)
        },
        saveFetchResult = {
            it.fold(
                success = { tree -> tree.store() },
                failure = { error ->
                    Timber.e(error)
                    throw error
                }
            )
        },
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    fun getResource(resourceId: String): Flow<Resource<ResourceEntity?>> = networkBoundResource(
        query = {
            resourcePersistenceManager.observeById(resourceId)
        },
        fetch = {
            fetchTree()
        },
        saveFetchResult = {
            it.fold(
                success = { tree -> tree.store() },
                failure = { error ->
                    Timber.e(error)
                    throw error
                }
            )
        },
    )

    suspend fun createNewSection(sectionName: String, parentSectionId: String) {
        val wiki = wikis.current() ?: throw BackendNotConfiguredException()
        val sections = wiki.pages.sections
        val parentSection = sections.findById(parentSectionId)
        if (parentSection == null) {
            Timber.e { "Parent section could not be found in persistence while trying to create a new section in it" }
            throw IllegalStateException("Parent section not found")
        }

        wiki.client.createSection(parentSectionId, sectionName).fold(success = {
            sections.addSubsection(parentSection, it.asEntity())
        }, failure = {
            Timber.e(it) { "Error creating section" }
            throw it
        })
    }

    suspend fun createNewDocument(documentName: String, parentSectionId: String): String {
        val wiki = wikis.current() ?: throw BackendNotConfiguredException()
        val parentSection = wiki.pages.sections.findById(parentSectionId)
            ?: throw IllegalStateException(
                "Parent section could not be found in persistence" +
                    " while trying to create a new document in it"
            )

        return wiki.client.createDocument(parentSectionId, documentName).fold<String>(
            success = {
                // insert it into persistence
                wiki.pages.documents.standardOperation().put(
                    it.asEntity(parentSection = parentSection)
                )
                return it.id
            }, failure = {
                Timber.e(it) { "Error creating document" }
                throw it
            })
    }

    suspend fun getAllDocuments(): List<DocumentData> {
        return sectionStore.get(ROOT_SECTION_ID).getDocumentsRecursive()
    }

    /** @return the sections from the root down to the given one, empty if it does not exist */
    internal fun getPathTo(sectionId: String): List<SectionItem> =
        generateSequence(sectionPersistenceManager.findById(sectionId)) { it.parentSection.target }
            .map { SectionItem(id = it.id, name = it.name) }
            .toList()
            .asReversed()

    /** @return the stored copy of a section and each change of it, null while there is none. Never asks the server. */
    fun observeStoredSection(sectionId: String): Flow<SectionData?> =
        sectionPersistenceManager.findByIdFlow(sectionId).map {
            // the entity of the flow may already be replaced, and its relations empty
            sectionPersistenceManager.readTree(sectionId, dataFactory::toSectionData)
        }

    /** @return the stored tree of [wiki], null while there is none. Never asks the server. */
    internal fun storedTree(wiki: BoundWiki): SectionData? = wiki.pages.sections.readTree(ROOT_SECTION_ID, dataFactory::toSectionData)

    /** @return a flow with a value at the start and whenever the sections in the database change */
    fun observeSectionChanges(sectionId: String): Flow<Unit> =
        sectionPersistenceManager.findByIdFlow(sectionId).map { }

}

private fun SectionData.getDocumentsRecursive(): List<DocumentData> =
    documents + subsections.flatMap { it.getDocumentsRecursive() }
