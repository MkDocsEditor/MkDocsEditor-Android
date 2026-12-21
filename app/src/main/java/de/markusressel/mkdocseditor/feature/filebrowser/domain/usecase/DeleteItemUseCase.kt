package de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase

import com.github.ajalt.timberkt.Timber
import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.feature.filebrowser.data.DataRepository
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import de.markusressel.mkdocseditor.feature.filebrowser.ui.FileBrowserViewModel.Companion.ROOT_SECTION_ID
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocseditor.feature.uploads.domain.QueueDelete
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.reference.BacklinkModel
import kotlinx.coroutines.CancellationException
import org.mobilenativefoundation.store.store5.impl.extensions.get
import javax.inject.Inject

internal enum class DeleteOutcome {
    Deleted,

    /** someone has the page, or a page in the folder, open right now; [DeleteItemUseCase] with `force` deletes it anyway */
    InUse,

    /** a file, without a connection to the server: it is deleted there once the server can be reached again */
    Queued,
}

/** Where a delete of one server and account waits for a connection */
internal fun interface DeleteQueue {
    suspend fun add(resource: ResourceData, path: String, seen: List<BacklinkModel>?)
}

/**
 * Deletes a page, a folder or a file. A file is queued when the server can't be reached (docs/offline-resources.md
 * section 14 in the backend); pages and folders are not.
 */
internal class DeleteItemUseCase(
    private val restClient: IMkDocsRestClient,
    /** the queue of the server and account selected now, null without one */
    private val deleteQueue: suspend () -> DeleteQueue?,
    /** the path of an item in the stored tree, null when it is not there */
    private val storedPathOf: suspend (WikiItem) -> String?,
) {
    @Inject
    constructor(restClient: IMkDocsRestClient, wikis: BoundWikis, dataRepository: DataRepository) : this(
        restClient = restClient,
        deleteQueue = {
            wikis.current()?.let { wiki ->
                val queueDelete = QueueDelete(wiki)
                DeleteQueue { resource, path, seen -> queueDelete(resource, path, seen) }
            }
        },
        storedPathOf = { item -> WikiTree(dataRepository.sectionStore.get(ROOT_SECTION_ID)).pathOf(item) },
    )

    /**
     * @param force also while clients are connected to it
     * @param seen the references the user was shown before deleting a file, null when they could not be loaded
     * @throws FuelError for every other failure
     */
    suspend operator fun invoke(item: WikiItem, force: Boolean, seen: List<BacklinkModel>? = null): DeleteOutcome {
        // before the request: the user may select another wiki until it fails, where the same id can be another file
        val queue = if (item is WikiItem.Resource) deleteQueue() else null
        val result = when (item) {
            is WikiItem.Document -> restClient.deleteDocument(item.id, force)
            is WikiItem.Section -> restClient.deleteSection(item.id, force)
            is WikiItem.Resource -> restClient.deleteResource(item.id)
        }
        return when (result) {
            is Result.Success -> DeleteOutcome.Deleted
            is Result.Failure -> when {
                result.error.response.statusCode == HTTP_CONFLICT -> DeleteOutcome.InUse
                item is WikiItem.Resource && result.error.response.statusCode in NO_RESPONSE &&
                    queue != null && queue.add(item, seen) -> DeleteOutcome.Queued
                else -> throw result.error
            }
        }
    }

    private suspend fun DeleteQueue.add(item: WikiItem.Resource, seen: List<BacklinkModel>?): Boolean {
        // a file not uploaded yet has no id of the server
        if (item.resource.pending != null) return false
        val path = try {
            storedPathOf(item)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e) { "No stored path of ${item.id}" }
            null
        } ?: item.resource.name
        add(item.resource, path, seen)
        return true
    }

    private companion object {
        const val HTTP_CONFLICT = 409

        /** Fuel's status when no answer came */
        val NO_RESPONSE = setOf(-1, 0)
    }
}
