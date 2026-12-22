package de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase

import com.github.ajalt.timberkt.Timber
import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.fuel.core.Response
import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.feature.common.ui.isSignedOut
import de.markusressel.mkdocseditor.feature.filebrowser.data.DataRepository
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.feature.filebrowser.data.SectionData
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWiki
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.base
import de.markusressel.mkdocseditor.feature.uploads.domain.ChangedOnServer
import de.markusressel.mkdocseditor.feature.uploads.domain.QueueDelete
import de.markusressel.mkdocsrestclient.BackendNotConfiguredException
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.reference.BacklinkModel
import de.markusressel.mkdocsrestclient.reservation.HttpStatusException
import de.markusressel.mkdocsrestclient.resource.ConditionalDeleteAnswer
import kotlinx.coroutines.CancellationException
import java.net.URL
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

    /**
     * a file with a new version staged on this device: someone else had changed it, so it was not deleted. It waits for
     * the user on the uploads screen
     */
    Changed,
}

/** What a delete needs of one server and account on this device */
internal interface OwnFiles {
    /** the new versions of a file staged here that go in its place */
    suspend fun stagedReplacesOf(resourceId: String): List<StagedUpload>

    /** the delete waits for a connection, or for the user, see [QueueDelete] */
    suspend fun queueDelete(resource: ResourceData, path: String, seen: List<BacklinkModel>?, knownSha256: String?, changed: ChangedOnServer?)

    /** gives a staged file up, on the server too */
    suspend fun discard(reservationId: String)
}

private class BoundOwnFiles(private val wiki: BoundWiki) : OwnFiles {
    override suspend fun stagedReplacesOf(resourceId: String) = wiki.uploads.replacesOf(resourceId)

    override suspend fun queueDelete(
        resource: ResourceData, path: String, seen: List<BacklinkModel>?, knownSha256: String?, changed: ChangedOnServer?,
    ) = QueueDelete(wiki)(resource, path, seen, knownSha256, changed)

    override suspend fun discard(reservationId: String) = wiki.uploads.discard(reservationId)
}

/**
 * Deletes a page, a folder or a file. A file is queued when the server can't be reached (docs/offline-resources.md
 * section 14 in the backend); pages and folders are not.
 *
 * A file with a staged new version is deleted only if it is still the version that one replaces: that is what the user
 * knows of it. The staged version is given up only once the delete went through or is queued.
 */
internal class DeleteItemUseCase(
    /** the wiki of the item, null without one */
    private val wiki: suspend () -> Wiki?,
) {
    /**
     * One server, and the files of this device that go there: always together, the same id can be another file on another server
     *
     * @param storedPathOf the path of an item in the stored tree, null when it is not there
     * @param onDeleting gets the ids of the pages before the server deletes them: it tells an open editor before it answers
     * @param onNotDeleted gets them when it did not
     */
    class Wiki(
        val client: IMkDocsRestClient,
        val ownFiles: OwnFiles,
        val storedPathOf: suspend (WikiItem) -> String?,
        val onDeleting: (Set<String>) -> Unit = {},
        val onNotDeleted: (Set<String>) -> Unit = {},
    ) {
        constructor(wiki: BoundWiki, dataRepository: DataRepository) : this(
            client = wiki.client,
            ownFiles = BoundOwnFiles(wiki),
            storedPathOf = { item ->
                withContext(Dispatchers.IO) { dataRepository.storedTree(wiki) }?.let { WikiTree(it).pathOf(item) }
            },
            onDeleting = wiki.localPages::onDeletingHere,
            onNotDeleted = wiki.localPages::onNotDeletedHere,
        )
    }

    /** @param wiki the wiki of the item, for a screen that stays with its wiki when another one is selected */
    constructor(wiki: suspend () -> BoundWiki?, dataRepository: DataRepository) : this(
        wiki = { wiki()?.let { Wiki(it, dataRepository) } },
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
        if (item is WikiItem.Resource) {
            val replaces = wiki.ownFiles.stagedReplacesOf(item.id)
            val base = replaces.base()
            if (base != null) {
                val outcome = wiki.deleteReplaced(item, base, seen)
                replaces.forEach { wiki.ownFiles.discard(it.reservationId) }
                return outcome
            }
        }
        val pages = item.pageIds()
        withContext(Dispatchers.IO) { wiki.onDeleting(pages) }
        val result = when (item) {
            is WikiItem.Document -> wiki.client.deleteDocument(item.id, force)
            is WikiItem.Section -> wiki.client.deleteSection(item.id, force)
            is WikiItem.Resource -> wiki.client.deleteResource(item.id)
        }
        if (result is Result.Failure) withContext(Dispatchers.IO) { wiki.onNotDeleted(pages) }
        return when (result) {
            is Result.Success -> DeleteOutcome.Deleted
            is Result.Failure -> when {
                result.error.response.statusCode == HTTP_CONFLICT -> DeleteOutcome.InUse
                item is WikiItem.Resource && result.error.response.statusCode in NO_RESPONSE &&
                    wiki.queue(item, seen) -> queuedAfter(result.error)
                else -> throw result.error
            }
        }
    }

    private fun WikiItem.pageIds(): Set<String> = when (this) {
        is WikiItem.Document -> setOf(id)
        is WikiItem.Section -> section.pageIds()
        is WikiItem.Resource -> emptySet()
    }

    private fun SectionData.pageIds(): Set<String> = documents.map { it.id }.toSet() + subsections.flatMap { it.pageIds() }

    /** @throws FuelError when the file is neither deleted nor queued */
    private suspend fun Wiki.deleteReplaced(item: WikiItem.Resource, base: String, seen: List<BacklinkModel>?): DeleteOutcome {
        val answer = client.deleteResourceIf(item.id, base).fold(
            success = { it },
            failure = { error ->
                if (error.response.statusCode in NO_RESPONSE && queue(item, seen, base)) return queuedAfter(error)
                throw error
            },
        )
        return when (answer) {
            ConditionalDeleteAnswer.Deleted, ConditionalDeleteAnswer.Gone -> DeleteOutcome.Deleted
            is ConditionalDeleteAnswer.Changed -> {
                if (!queue(item, seen, base, ChangedOnServer(answer.currentSha256))) throw statusError(HTTP_PRECONDITION_FAILED)
                DeleteOutcome.Changed
            }
            is ConditionalDeleteAnswer.Failed -> throw statusError(answer.statusCode)
        }
    }

    private fun queuedAfter(error: FuelError) = if (error.isSignedOut()) DeleteOutcome.QueuedUntilSignIn else DeleteOutcome.Queued

    private fun statusError(status: Int) =
        FuelError.wrap(HttpStatusException(status), Response(url = URL("http://localhost/"), statusCode = status))

    private suspend fun Wiki.queue(
        item: WikiItem.Resource,
        seen: List<BacklinkModel>?,
        knownSha256: String? = null,
        changed: ChangedOnServer? = null,
    ): Boolean {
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
        ownFiles.queueDelete(item.resource, path, seen, knownSha256, changed)
        return true
    }

    private companion object {
        const val HTTP_CONFLICT = 409
        const val HTTP_PRECONDITION_FAILED = 412

        /** Fuel's status when no answer came */
        val NO_RESPONSE = setOf(-1, 0)
    }
}
