package de.markusressel.mkdocseditor.feature.uploads.domain

import com.github.ajalt.timberkt.Timber
import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.feature.uploads.data.FileVersion
import de.markusressel.mkdocseditor.feature.uploads.data.LinkingSource
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDelete
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDeleteState
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDeleteStore
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocsrestclient.reference.BacklinkModel
import de.markusressel.mkdocsrestclient.resource.ConditionalDeleteAnswer
import de.markusressel.mkdocsrestclient.resource.ResourceModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/** lowercase hex SHA-256 of a stream, as the server compares it */
internal fun sha256Of(input: InputStream): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        digest.update(buffer, 0, read)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** the pages an item is linked from; references the backend marks as internal (from inside a folder) are left out */
internal fun List<BacklinkModel>.linkingPages(): List<LinkingSource> =
    filterNot { it.internal }.map { LinkingSource(it.source.id, it.source.path) }.distinctBy { it.id }

/**
 * Queues the delete of a file that could not reach the server (docs/offline-resources.md section 14 in the backend):
 * with the hash of the version the user saw, when its bytes are on the device, and the pages the user was shown.
 */
internal class QueueDelete(
    /** the server and account of the file */
    private val owner: UploadOwner,
    private val store: QueuedDeleteStore,
    /** the file of this version kept on the device, null if it is not */
    private val keptFile: (ResourceData) -> File?,
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(wiki: BoundWiki) : this(owner = wiki.owner, store = wiki.deletes.store, keptFile = { wiki.files.keptOriginal(it.id, it.modtime, it.name) })

    /**
     * @param seen the references the user was shown, null when they could not be loaded
     * @param knownSha256 the hash of the version the user saw when it is known otherwise (the base of a staged replace)
     * @param changed the server answered already that the file changed: it waits for the user, see
     *   [QueuedDeleteState.Changed]
     */
    suspend operator fun invoke(
        resource: ResourceData,
        path: String,
        seen: List<BacklinkModel>?,
        knownSha256: String? = null,
        changed: ChangedOnServer? = null,
    ) {
        withContext(Dispatchers.IO) {
            val sha256 = knownSha256 ?: keptFile(resource)?.let { file ->
                try {
                    file.inputStream().use(::sha256Of)
                } catch (e: Exception) {
                    // the server can still tell the version by its time and size, see SendQueuedDeletes
                    Timber.w(e) { "Could not hash the kept file of ${resource.id}" }
                    null
                }
            }
            store.add(
                QueuedDelete(
                    owner = owner,
                    resourceId = resource.id,
                    path = path,
                    name = resource.name,
                    sha256 = sha256,
                    modtime = resource.modtime,
                    filesize = resource.filesize,
                    seenPages = seen?.linkingPages()?.map { it.id },
                    state = if (changed != null) QueuedDeleteState.Changed else QueuedDeleteState.Queued,
                    currentSha256 = changed?.currentSha256,
                    createdAt = now(),
                )
            )
        }
    }
}

/** the server answered a delete with `412`: the hash of the version there now, null when it did not say */
internal data class ChangedOnServer(val currentSha256: String?)

/** How a run of [SendQueuedDeletes] ended */
internal sealed interface QueuedDeletesOutcome {
    /**
     * every due delete got an answer
     *
     * @param nextDueAt when the earliest delete still queued is due, at the earliest the end of the run (then it is due
     * now); null without one
     */
    data class Done(val nextDueAt: Long? = null) : QueuedDeletesOutcome

    /** no connection to the server: worth another try */
    data object Unreachable : QueuedDeletesOutcome
}

/** a file downloaded and hashed */
internal data class HashedFile(val sha256: String, val length: Long)

/** what [SendQueuedDeletes] and the replaces need from the server; a seam for the tests */
internal interface QueuedDeleteApi {
    suspend fun backlinks(resourceId: String): Result<List<BacklinkModel>, FuelError>
    suspend fun resource(resourceId: String): Result<ResourceModel, FuelError>
    /** the hash of the file on the server now, streamed, so a file of any size never has to fit into memory */
    suspend fun sha256(resourceId: String): Result<HashedFile, FuelError>
    suspend fun deleteIf(resourceId: String, sha256: String): Result<ConditionalDeleteAnswer, FuelError>
}

/**
 * Brings the deletes queued without a connection to the server (docs/offline-resources.md section 14 in the backend).
 * A file is deleted only when nobody changed it since and no page links to it that the user was not shown; otherwise
 * it stays and the record says why, for the uploads screen. Nothing is ever deleted without the hash of the version
 * the user saw: when its bytes were not on the device, the version on the server is downloaded and hashed if its time
 * and size are still the ones the user saw. When they are not, nothing is downloaded: the record keeps the time and size
 * there now, which a "delete anyway" agrees to.
 *
 * A run stays with the wiki it started for, also when the user selects another one meanwhile, see [BoundWiki].
 */
internal class SendQueuedDeletes(
    /** the deletes of the selected server and account, null when none may go now */
    private val target: suspend () -> DeleteTarget?,
    private val now: () -> Long = System::currentTimeMillis,
) {
    suspend fun run(): QueuedDeletesOutcome {
        val target = target() ?: return QueuedDeletesOutcome.Done()
        return SendQueuedDeletesRun(target, now).run()
    }
}

/** One run of [SendQueuedDeletes], for one server and account */
private class SendQueuedDeletesRun(target: DeleteTarget, private val now: () -> Long) {
    private val owner = target.owner
    private val store = target.store
    private val api = target.api
    private val onDeleted = target.onDeleted

    suspend fun run(): QueuedDeletesOutcome {
        val due = withContext(Dispatchers.IO) { store.ofOwner(owner) }.filter { it.isDue(now()) }
        for (listed in due) {
            // the user may have cancelled it, or kept the file, while earlier ones were sent
            val delete = stillQueued(listed) ?: continue
            val outcome = try {
                send(delete)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e) { "Could not delete ${delete.path} on the server" }
                fail(delete)
                Step.Next
            }
            if (outcome == Step.Unreachable) return QueuedDeletesOutcome.Unreachable
        }
        // every one still queued: those that wait after an error, and those that became due or were queued while this
        // run went on, which are due now
        val time = now()
        val nextDueAt = withContext(Dispatchers.IO) { store.ofOwner(owner) }
            .filter { it.state == QueuedDeleteState.Queued }
            .minOfOrNull { maxOf(it.retryAt, time) }
        return QueuedDeletesOutcome.Done(nextDueAt)
    }

    /** the record as it is now, null when it is gone or waits for the user */
    private suspend fun stillQueued(delete: QueuedDelete): QueuedDelete? =
        withContext(Dispatchers.IO) { store.get(delete) }?.takeIf { it.state == QueuedDeleteState.Queued }

    private enum class Step { Next, Unreachable }

    private suspend fun send(delete: QueuedDelete): Step {
        // the pages that link to it now: more than the user was shown keeps the file. When the user could not be shown
        // any, the links were never checked: every page linking to it keeps it, so a link added meanwhile does not
        // break without the user knowing.
        val pages = api.backlinks(delete.resourceId).fold(
            success = { it.linkingPages() },
            failure = { error -> return handleError(delete, error) },
        )
        val seen = if (delete.confirmLinksAtSend) pages.map { it.id } else delete.seenPages.orEmpty()
        val unseen = pages.filter { it.id !in seen }
        if (unseen.isNotEmpty()) {
            update(delete) { it.copy(state = QueuedDeleteState.MoreLinks, newPages = unseen) }
            return Step.Next
        }

        delete.sameAs?.let { other ->
            val there = api.resource(other.id).fold(
                success = { it.modtime.time == other.modtime && it.filesize == other.size },
                failure = { error -> if (error.response.statusCode == 404) false else return handleError(delete, error) },
            )
            if (!there) {
                Timber.i { "${delete.path} stays, ${other.path} is not the same file any more" }
                withContext(Dispatchers.IO) { store.remove(delete) }
                return Step.Next
            }
        }

        val sha256 = delete.sha256 ?: run {
            val resource = api.resource(delete.resourceId).fold(
                success = { it },
                failure = { error -> return handleError(delete, error) },
            )
            val sameVersion = resource.modtime.time == delete.modtime.time && resource.filesize == delete.filesize
            if (!delete.anyVersion && !sameVersion) {
                val version = FileVersion(resource.modtime, resource.filesize)
                update(delete) { it.copy(state = QueuedDeleteState.Changed, currentVersion = version) }
                return Step.Next
            }
            val hashed = api.sha256(delete.resourceId).fold(
                success = { it },
                failure = { error -> return handleError(delete, error) },
            )
            if (!delete.anyVersion) {
                // replaced between the check and the download: the bytes hashed may be a version the user never saw
                val after = api.resource(delete.resourceId).fold(
                    success = { it },
                    failure = { error -> return handleError(delete, error) },
                )
                val unchanged = hashed.length == delete.filesize &&
                    after.modtime.time == delete.modtime.time && after.filesize == delete.filesize
                if (!unchanged) {
                    val version = FileVersion(after.modtime, after.filesize)
                    update(delete) { it.copy(state = QueuedDeleteState.Changed, currentVersion = version) }
                    return Step.Next
                }
            }
            hashed.sha256
        }

        // the last moment to give it up: the user may have cancelled it while the links and the version were checked
        if (stillQueued(delete) == null) return Step.Next
        return api.deleteIf(delete.resourceId, sha256).fold(
            success = { answer ->
                when (answer) {
                    ConditionalDeleteAnswer.Deleted, ConditionalDeleteAnswer.Gone -> done(delete)
                    is ConditionalDeleteAnswer.Changed ->
                        update(delete) { it.copy(state = QueuedDeleteState.Changed, currentSha256 = answer.currentSha256) }
                    is ConditionalDeleteAnswer.Failed -> {
                        Timber.w { "The server answered the delete of ${delete.path} with ${answer.statusCode}" }
                        fail(delete)
                    }
                }
                Step.Next
            },
            failure = { error -> handleError(delete, error) },
        )
    }

    /** no answer: offline; `404`: the file is gone already; anything else waits for the next try */
    private suspend fun handleError(delete: QueuedDelete, error: FuelError): Step = when (error.response.statusCode) {
        -1, 0 -> Step.Unreachable
        404 -> {
            done(delete)
            Step.Next
        }
        else -> {
            Timber.w(error) { "Could not delete ${delete.path} on the server" }
            fail(delete)
            Step.Next
        }
    }

    private suspend fun done(delete: QueuedDelete) {
        withContext(Dispatchers.IO) { store.remove(delete) }
        try {
            onDeleted(delete)
        } catch (e: Exception) {
            Timber.w(e) { "Could not drop the kept copy of ${delete.path}" }
        }
    }

    private suspend fun fail(delete: QueuedDelete) = update(delete) { it.failed(now()) }

    private suspend fun update(delete: QueuedDelete, change: (QueuedDelete) -> QueuedDelete) {
        withContext(Dispatchers.IO) { store.update(delete) { if (it.state == QueuedDeleteState.Queued) change(it) else it } }
    }
}

/**
 * The queued deletes of the selected server and account, and what the user does with them on the uploads screen. A
 * delete that goes to the server again is due again, which starts the work (see `QueuedDeletesScheduler`).
 */
internal class QueuedDeleteActions(
    private val store: QueuedDeleteStore,
    private val owner: suspend () -> UploadOwner?,
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    val deletes: Flow<List<QueuedDelete>> = store.changes.mapLatest { list ->
        val current = owner() ?: return@mapLatest emptyList()
        list.filter { it.owner == current }
    }

    /** deletes the version on the server now, with the pages that link to it now */
    suspend fun deleteAnyway(delete: QueuedDelete) {
        withContext(Dispatchers.IO) { store.update(delete) { it.deletedAnyway() } }
    }

    /** keeps the file on the server: the delete is given up */
    suspend fun keep(delete: QueuedDelete) {
        withContext(Dispatchers.IO) { store.remove(delete) }
    }
}
