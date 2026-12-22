package de.markusressel.mkdocseditor.feature.uploads.data

import com.github.ajalt.timberkt.Timber
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import de.markusressel.mkdocseditor.data.persistence.SentItemPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.entity.SentItemEntity
import de.markusressel.mkdocsrestclient.reservation.ReservationItemModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * A file or page of this device that the server has by now, see [SentItemEntity]. Nobody sees it, and none of its bytes
 * or text go to the server again.
 *
 * @param path the path it was registered with: what the links in the pages of this device lead to
 * @param waiting the links it registers again for, because their pages got a new actor since
 * @param doneAt when the server had it, in the time of the device
 * @param namedAt when the server first said what its name is, which for a file is before its bytes were there. Null when that is
 * not known.
 */
internal data class SentItem(
    val reservationId: String,
    val owner: UploadOwner,
    val type: String,
    val path: String,
    val sha256: String? = null,
    val size: Long = 0,
    val mimeType: String? = null,
    val waiting: List<LinkingPage> = emptyList(),
    val failures: Int = 0,
    val retryAt: Long = 0,
    val doneAt: Long,
    val namedAt: Long?,
) {
    val isWaiting: Boolean get() = waiting.isNotEmpty()

    /**
     * Whether it has a link to register again for. One from a page the server does not have waits for that page, or for
     * what the user does about it.
     *
     * @param unregistered the ids of the pages of this device the server does not have, see [notOnServer]
     */
    fun hasLinksToSend(unregistered: Set<String>): Boolean = waiting.any { it.id !in unregistered }

    fun isDue(now: Long): Boolean = retryAt <= now

    /** the server rewrites links to it no longer than this after it had it */
    fun isExpired(now: Long): Boolean = now - doneAt > LINKS_AGE_MS

    /** the server had an error with it: it waits longer each time */
    fun failed(now: Long): SentItem = copy(failures = failures + 1, retryAt = now + StagedUpload.retryDelay(failures + 1))

    /** the page [documentId] has links to it, now of another actor */
    fun waitingFor(documentId: String, links: List<LinkingPage>): SentItem =
        copy(waiting = waiting.filter { it.id != documentId } + links, failures = 0, retryAt = 0)

    companion object {
        private const val LINKS_AGE_MS = 30 * 24 * 60 * 60_000L

        /** @param upload a new file; one that is staged again since its last registration waits for another one */
        fun of(upload: StagedUpload, now: Long) = SentItem(
            reservationId = upload.reservationId,
            owner = upload.owner,
            type = ReservationItemModel.TYPE_RESOURCE,
            path = upload.path,
            sha256 = upload.sha256,
            size = upload.size,
            mimeType = upload.mimeType,
            waiting = (if (upload.state == StagedState.Staged) upload.documents else emptyList()) + upload.addedLinks,
            doneAt = now,
            // without an answer before this one, the server had the bytes already
            namedAt = if (upload.finalPath == null) now else upload.namedAt,
        )
    }
}

/** the ids of those the server does not have */
internal fun List<StagedPage>.notOnServer(): Set<String> = filter { it.state != PageState.Done }.mapTo(HashSet()) { it.id }

/** The records of [SentItem] in one database, or in that of the selected scope */
internal class SentItemStore(private val persistence: SentItemPersistenceManager, moshi: Moshi) {
    private val linksAdapter = moshi.adapter<List<LinkingPage>>(Types.newParameterizedType(List::class.java, LinkingPage::class.java))

    /** all of the scope, with a new list whenever one changes */
    val changes: Flow<List<SentItem>> = persistence.observeAll().map { list -> list.map { it.toModel() } }

    /** those of one server and account. What nobody sent to a server is any account's there, see [UploadOwner.isNobody]. */
    fun ofOwner(owner: UploadOwner): List<SentItem> =
        persistence.of(owner.origin, owner.account.takeUnless { owner.isNobody }).map { it.toModel() }

    fun put(item: SentItem) = persistence.inTransaction {
        persistence.standardOperation().put(item.toEntity(persistence.byReservationId(item.reservationId) ?: SentItemEntity()))
        Unit
    }

    /** Adds a record, or the links it waits for to the one that is there. That one knows since when the item is done. */
    fun add(item: SentItem) = persistence.inTransaction {
        val known = persistence.byReservationId(item.reservationId)?.toModel()
        put(
            item.copy(
                waiting = (known?.waiting.orEmpty() + item.waiting).distinct(),
                doneAt = known?.doneAt ?: item.doneAt,
                namedAt = if (known != null) known.namedAt else item.namedAt,
            )
        )
    }

    /** Changes a record in one transaction, so a change made meanwhile is not lost */
    fun update(reservationId: String, change: (SentItem) -> SentItem) = persistence.inTransaction {
        persistence.byReservationId(reservationId)?.let { persistence.standardOperation().put(change(it.toModel()).toEntity(it)) }
        Unit
    }

    fun remove(reservationId: String) = persistence.inTransaction {
        persistence.byReservationId(reservationId)?.let { persistence.standardOperation().remove(it) }
        Unit
    }

    private fun SentItemEntity.toModel() = SentItem(
        reservationId = reservationId,
        owner = UploadOwner(origin, account),
        type = type,
        path = path,
        sha256 = sha256,
        size = size,
        mimeType = mimeType,
        waiting = readLinks(waitingJson),
        failures = failures,
        retryAt = retryAt,
        doneAt = doneAt,
        // a page gets its name when the server has it
        namedAt = namedAt ?: doneAt.takeIf { type != ReservationItemModel.TYPE_RESOURCE },
    )

    private fun readLinks(json: String): List<LinkingPage> = try {
        linksAdapter.fromJson(json).orEmpty()
    } catch (e: Exception) {
        Timber.e(e) { "Unreadable links to a file or page the server has: $json" }
        emptyList()
    }

    private fun SentItem.toEntity(entity: SentItemEntity): SentItemEntity = entity.also {
        it.reservationId = reservationId
        it.origin = owner.origin
        it.account = owner.account
        it.type = type
        it.path = path
        it.sha256 = sha256
        it.size = size
        it.mimeType = mimeType
        it.waitingJson = linksAdapter.toJson(waiting)
        it.failures = failures
        it.retryAt = retryAt
        it.doneAt = doneAt
        it.namedAt = namedAt
    }
}
