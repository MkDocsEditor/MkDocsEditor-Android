package de.markusressel.mkdocseditor.feature.uploads.data

import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.data.persistence.QueuedDeletePersistenceManager
import de.markusressel.mkdocseditor.data.persistence.entity.QueuedDeleteEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.Date

internal enum class QueuedDeleteState(val value: String) {
    /** goes to the server once there is a connection */
    Queued("queued"),

    /** someone changed the file since the user deleted it: it stays, until the user deletes it anyway */
    Changed("changed"),

    /** more pages link to it than the user was shown: it stays, until the user deletes it anyway */
    MoreLinks("more-links");

    companion object {
        fun of(value: String): QueuedDeleteState = entries.firstOrNull { it.value == value } ?: Queued
    }
}

/** a version of a file on the server, told apart by its time and size */
internal data class FileVersion(val modtime: Date, val filesize: Long)

/** a page that links to a file */
@JsonClass(generateAdapter = true)
internal data class LinkingSource(val id: String, val path: String)

/**
 * A file the user deleted without a connection (docs/offline-resources.md sections 12 and 14 in the backend)
 *
 * @param sha256 of the version the user saw; null when its bytes were not on the device
 * @param seenPages the pages the user was shown as linking to it; null when they could not be loaded: then every page
 * that links to it when it is sent keeps it, until the user decides
 * @param currentSha256 with [QueuedDeleteState.Changed]: the version on the server now, null when the server did not
 * say
 * @param currentVersion with [QueuedDeleteState.Changed] when the hash of the version there is not known: its time and
 * size, so that "delete anyway" deletes that version and no later one
 * @param anyVersion the user deleted it anyway while the version on the server was not known: it goes as it is then
 * @param confirmLinksAtSend the pages that link to it when it is sent count as confirmed: only for a delete the app
 * makes on the user's behalf (deleting a file a replace brought back again), never for links that were not checked
 * @param sameAs for a delete the app makes because this file has the same bytes: without that version of it on the
 * server, the delete is given up
 * @param newPages with [QueuedDeleteState.MoreLinks]: the pages that link to it now and were not shown
 */
internal data class QueuedDelete(
    val id: Long = 0,
    val owner: UploadOwner,
    val resourceId: String,
    val path: String,
    val name: String,
    val sha256: String?,
    val modtime: Date,
    val filesize: Long,
    val seenPages: List<String>?,
    val state: QueuedDeleteState = QueuedDeleteState.Queued,
    val currentSha256: String? = null,
    val currentVersion: FileVersion? = null,
    val anyVersion: Boolean = false,
    val confirmLinksAtSend: Boolean = false,
    val sameAs: ServerVersion? = null,
    val newPages: List<LinkingSource> = emptyList(),
    val failures: Int = 0,
    val retryAt: Long = 0,
    val createdAt: Long = 0,
) {
    /** whether [other] is the same delete, maybe with another state */
    fun isSame(other: QueuedDelete): Boolean = id == other.id && owner == other.owner && resourceId == other.resourceId

    /** the server kept the file; the user decides */
    val needsUser: Boolean get() = state != QueuedDeleteState.Queued

    fun isDue(now: Long): Boolean = state == QueuedDeleteState.Queued && retryAt <= now

    /**
     * The user deletes it anyway: the version on the server now and the pages that link to it now are what the user
     * agreed to. If either changes again before it reaches the server, it stays again. Without the hash of the version
     * there now, its time and size stand for it; when the server told neither (a `412` without a hash), the hash of the
     * version seen before would only fail again: then the version there goes.
     */
    fun deletedAnyway(): QueuedDelete {
        val changed = state == QueuedDeleteState.Changed
        return copy(
            state = QueuedDeleteState.Queued,
            sha256 = if (changed) currentSha256 else sha256,
            modtime = if (changed) currentVersion?.modtime ?: modtime else modtime,
            filesize = if (changed) currentVersion?.filesize ?: filesize else filesize,
            anyVersion = anyVersion || (changed && currentSha256 == null && currentVersion == null),
            seenPages = (seenPages.orEmpty() + newPages.map { it.id }).distinct(),
            // the user decided about this file itself
            sameAs = null,
            currentSha256 = null,
            currentVersion = null,
            newPages = emptyList(),
            failures = 0,
            retryAt = 0,
        )
    }

    /** the server answered with an error: it waits longer each time */
    fun failed(now: Long): QueuedDelete {
        val count = failures + 1
        val delay = (StagedUpload.FIRST_RETRY_DELAY_MS shl minOf(count - 1, 6)).coerceAtMost(StagedUpload.MAX_RETRY_DELAY_MS)
        return copy(failures = count, retryAt = now + delay)
    }
}

/**
 * The files of a server scope deleted without a connection. A record is always looked up with its owner and file: every
 * scope counts its ids from 1, so after a switch the same id is another delete.
 */
internal interface QueuedDeleteStore {
    /** all of the scope, oldest first, with a new list whenever one changes */
    val changes: Flow<List<QueuedDelete>>

    fun ofOwner(owner: UploadOwner): List<QueuedDelete>

    /** @return the record as it is now, null when it is gone */
    fun get(delete: QueuedDelete): QueuedDelete?

    /** a file deleted again replaces its earlier record; @return the id */
    fun add(delete: QueuedDelete): Long

    fun update(delete: QueuedDelete, change: (QueuedDelete) -> QueuedDelete): QueuedDelete?

    fun remove(delete: QueuedDelete): Boolean
}

internal class ObjectBoxQueuedDeleteStore(
    private val persistence: QueuedDeletePersistenceManager,
    moshi: Moshi,
) : QueuedDeleteStore {
    private val idsAdapter = moshi.adapter<List<String>>(Types.newParameterizedType(List::class.java, String::class.java))
    private val versionAdapter = moshi.adapter(ServerVersion::class.java)
    private val sourcesAdapter = moshi.adapter<List<LinkingSource>>(Types.newParameterizedType(List::class.java, LinkingSource::class.java))

    override val changes: Flow<List<QueuedDelete>> = persistence.observeAll().map { list -> list.map { it.toModel() } }

    override fun ofOwner(owner: UploadOwner): List<QueuedDelete> =
        persistence.ofOwner(owner.origin, owner.account).map { it.toModel() }

    override fun get(delete: QueuedDelete): QueuedDelete? = persistence.byId(delete.id)?.toModel()?.takeIf(delete::isSame)

    override fun add(delete: QueuedDelete): Long = persistence.put(delete.toEntity(QueuedDeleteEntity()))

    override fun update(delete: QueuedDelete, change: (QueuedDelete) -> QueuedDelete): QueuedDelete? {
        var changed: QueuedDelete? = null
        persistence.update(delete.id, matches = { it.isOf(delete) }) { entity -> changed = change(entity.toModel()).also { it.toEntity(entity) } }
        return changed
    }

    override fun remove(delete: QueuedDelete): Boolean = persistence.remove(delete.id) { it.isOf(delete) }

    private fun QueuedDeleteEntity.isOf(delete: QueuedDelete) =
        origin == delete.owner.origin && account == delete.owner.account && resourceId == delete.resourceId

    private fun QueuedDeleteEntity.toModel() = QueuedDelete(
        id = entityId,
        owner = UploadOwner(origin, account),
        resourceId = resourceId,
        path = path,
        name = name,
        sha256 = sha256,
        modtime = Date(modtime),
        filesize = filesize,
        seenPages = seenPagesJson?.let { json -> read(json, idsAdapter::fromJson) },
        state = QueuedDeleteState.of(state),
        currentSha256 = currentSha256,
        currentVersion = if (currentModtime > 0 && currentFilesize >= 0) FileVersion(Date(currentModtime), currentFilesize) else null,
        anyVersion = anyVersion,
        confirmLinksAtSend = confirmLinksAtSend,
        sameAs = sameAsJson?.let { json -> read(json, versionAdapter::fromJson) },
        newPages = read(newPagesJson, sourcesAdapter::fromJson).orEmpty(),
        failures = failures,
        retryAt = retryAt,
        createdAt = createdAt,
    )

    private fun <T> read(json: String, parse: (String) -> T?): T? = try {
        parse(json)
    } catch (e: Exception) {
        Timber.e(e) { "Unreadable queued delete: $json" }
        null
    }

    private fun QueuedDelete.toEntity(entity: QueuedDeleteEntity): QueuedDeleteEntity = entity.apply {
        origin = owner.origin
        account = owner.account
        resourceId = this@toEntity.resourceId
        path = this@toEntity.path
        name = this@toEntity.name
        sha256 = this@toEntity.sha256
        modtime = this@toEntity.modtime.time
        filesize = this@toEntity.filesize
        seenPagesJson = seenPages?.let { idsAdapter.toJson(it) }
        state = this@toEntity.state.value
        currentSha256 = this@toEntity.currentSha256
        currentModtime = currentVersion?.modtime?.time ?: 0
        currentFilesize = currentVersion?.filesize ?: -1
        anyVersion = this@toEntity.anyVersion
        confirmLinksAtSend = this@toEntity.confirmLinksAtSend
        sameAsJson = sameAs?.let { versionAdapter.toJson(it) }
        newPagesJson = sourcesAdapter.toJson(newPages)
        failures = this@toEntity.failures
        retryAt = this@toEntity.retryAt
        createdAt = this@toEntity.createdAt
    }
}
