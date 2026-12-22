package de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase

import com.github.ajalt.timberkt.Timber
import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.feature.common.ui.isSignedOut
import de.markusressel.mkdocseditor.feature.filebrowser.data.DataRepository
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWiki
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocseditor.feature.uploads.domain.QueueDelete
import de.markusressel.mkdocsrestclient.BackendNotConfiguredException
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.reference.BacklinkModel
import kotlinx.coroutines.CancellationException
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class DeleteOutcome {
    Deleted,

    /** someone has the page, or a page in the folder, open right now; [DeleteItemUseCase] with `force` deletes it anyway */
    InUse,

    /** a file, without a connection to the server: it is deleted there once the server can be reached again */
    Queued,

    /** a file whose account signed out on this device: it is deleted once that account signs in again */
    QueuedUntilSignIn,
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
    /** the wiki of the item, null without one */
    private val wiki: suspend () -> Wiki?,
) {
    /**
     * One server, and where its deletes wait: always together, the same id can be another file on another server
     *
     * @param storedPathOf the path of an item in the stored tree, null when it is not there
     */
    class Wiki(val client: IMkDocsRestClient, val deleteQueue: DeleteQueue, val storedPathOf: suspend (WikiItem) -> String?)

    /** @param wiki the wiki of the item, for a screen that stays with its wiki when another one is selected */
    constructor(wiki: suspend () -> BoundWiki?, dataRepository: DataRepository) : this(
        wiki = {
            wiki()?.let { bound ->
                val queueDelete = QueueDelete(bound)
                Wiki(
                    client = bound.client,
                    deleteQueue = { resource, path, seen -> queueDelete(resource, path, seen) },
                    storedPathOf = { item ->
                        withContext(Dispatchers.IO) { dataRepository.storedTree(bound) }?.let { WikiTree(it).pathOf(item) }
                    },
                )
            }
        },
    )

    @Inject
    constructor(wikis: BoundWikis, dataRepository: DataRepository) : this({ wikis.current() }, dataRepository)

    /**
     * @param force also while clients are connected to it
     * @param seen the references the user was shown before deleting a file, null when they could not be loaded
     * @throws FuelError for every other failure
     */
    suspend operator fun invoke(item: WikiItem, force: Boolean, seen: List<BacklinkModel>? = null): DeleteOutcome {
        val wiki = wiki() ?: throw FuelError.wrap(BackendNotConfiguredException())
        val result = when (item) {
            is WikiItem.Document -> wiki.client.deleteDocument(item.id, force)
            is WikiItem.Section -> wiki.client.deleteSection(item.id, force)
            is WikiItem.Resource -> wiki.client.deleteResource(item.id)
        }
        return when (result) {
            is Result.Success -> DeleteOutcome.Deleted
            is Result.Failure -> when {
                result.error.response.statusCode == HTTP_CONFLICT -> DeleteOutcome.InUse
                item is WikiItem.Resource && result.error.response.statusCode in NO_RESPONSE &&
                    wiki.queue(item, seen) ->
                    if (result.error.isSignedOut()) DeleteOutcome.QueuedUntilSignIn else DeleteOutcome.Queued
                else -> throw result.error
            }
        }
    }

    private suspend fun Wiki.queue(item: WikiItem.Resource, seen: List<BacklinkModel>?): Boolean {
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
        deleteQueue.add(item.resource, path, seen)
        return true
    }

    private companion object {
        const val HTTP_CONFLICT = 409

        /** Fuel's status when no answer came */
        val NO_RESPONSE = setOf(-1, 0)
    }
}
