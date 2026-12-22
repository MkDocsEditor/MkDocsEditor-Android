package de.markusressel.mkdocseditor.feature.uploads.data

import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.data.persistence.StagedUploadPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.entity.StagedUploadEntity
import de.markusressel.mkdocsrestclient.reservation.ReservationReason
import de.markusressel.mkdocsrestclient.sync.automerge.CopyLineage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.io.File
import java.io.InputStream

/**
 * The files of the selected server scope that are on their way to the server. A file stays until the server confirms
 * it with the same sha256 ([remove]); its bytes stay as long as a file needs them.
 */
internal interface StagedUploadStore {
    /** every staged file of the scope, oldest first */
    val changes: Flow<List<StagedUpload>>

    /** the files of one server and account, oldest first */
    fun ofOwner(owner: UploadOwner): List<StagedUpload>

    fun get(reservationId: String): StagedUpload?

    /**
     * Copies bytes into the staging directory while hashing them; they get their final name with [add]
     *
     * @param onProgress the bytes copied so far
     */
    fun write(input: InputStream, onProgress: (Long) -> Unit = {}): PendingBlob

    /** Stores the bytes under their sha256 and adds the file */
    fun add(upload: StagedUpload, bytes: PendingBlob)

    /**
     * Puts a new version of a file in the place of the ones staged before, all or nothing: no moment has both, or none
     *
     * @param bytes null when they are here already, kept for a [ReplaceNotice]
     * @param earlier the versions staged before that [upload] was built on, see [replacesOf]
     * @param alongside changes of the same database that belong to it
     */
    fun addReplace(upload: StagedUpload, bytes: PendingBlob?, earlier: List<StagedUpload>, alongside: () -> Unit = {}): AddedReplace

    /**
     * Runs [change] on the same database unless a new version of the file waits here, both in one transaction: such a
     * version is what the user wants there now
     *
     * @return whether it ran
     */
    fun unlessReplaced(owner: UploadOwner, resourceId: String, change: () -> Unit): Boolean

    /** the bytes with this hash, null when they are not here (any more) */
    fun keptBytes(sha256: String): File?

    /** Deletes bytes that nothing needs any more, after the notice that kept them is gone */
    fun releaseBytes(sha256: String)

    /** @return the changed file, null if there is none with this id. A change may give the file a new id (a retry). */
    fun update(reservationId: String, change: (StagedUpload) -> StagedUpload): StagedUpload?

    /** Removes a file, and its bytes unless another file has the same. @return the removed file */
    fun remove(reservationId: String): StagedUpload?

    /** where the bytes of a file are */
    fun bytesOf(upload: StagedUpload): File

    /**
     * The server started a new lineage of a page, with a new actor: the files of [owner] linked from it register again
     * with it (docs/offline-resources.md section 5)
     *
     * @param links what the text of the page links to, by path. A file that was staged from another page keeps them for
     * later, see [StagedUpload.addedLinks].
     * @param now the time of the device
     * @return whether a file has to register again
     */
    fun onLineageChanged(
        owner: UploadOwner, documentId: String, lineage: CopyLineage, links: Map<String, List<LinkingPage>> = emptyMap(),
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        var changed = false
        // a replace names no pages: the links stay as they are
        fun linksTo(upload: StagedUpload) = if (upload.replace == null) links[upload.path].orEmpty() else emptyList()
        fun List<LinkingPage>.ofNewActor() =
            if (lineage.keepsHistory) withActor(documentId, lineage.actorId)
            else map { if (it.id == documentId) it.copy(actorId = lineage.actorId) else it }
        ofOwner(owner).filter { it.isLinkedFrom(documentId) || linksTo(it).isNotEmpty() }.forEach { upload ->
            update(upload.reservationId) { current ->
                // the file has another name, and something else its old one: the user can have linked to that on purpose
                if (current.documents.none { it.id == documentId } && !current.isMeantBy(lineage.lastEditAt, now)) return@update current
                val documents = current.documents.ofNewActor()
                val relinked = current.copy(
                    documents = documents,
                    addedLinks = (current.addedLinks.ofNewActor() + linksTo(current)).distinct() - documents.toSet(),
                )
                when {
                    // the registration does not name them
                    current.documents.none { it.id == documentId } -> relinked
                    // registered before the page had its new lineage, the server did not find the page then
                    current.state == StagedState.Rejected && current.reason == ReservationReason.PAGE_DELETED ->
                        relinked.retried().also { changed = true }
                    // another rejected file waits for the user, it takes the new actor when it registers again
                    current.state == StagedState.Rejected -> relinked
                    else -> relinked.restaged().also { changed = true }
                }
            }
        }
        return changed
    }

    /**
     * The next edits of a page have another actor, see [CopyLineage]: the files of [owner] linked from it register
     * with both.
     *
     * @return whether a file has to register again
     */
    fun onActorAdded(owner: UploadOwner, documentId: String, actorId: String): Boolean {
        var changed = false
        ofOwner(owner).filter { it.isLinkedFrom(documentId) }.forEach { upload ->
            if (addActors(upload.reservationId, documentId, listOf(actorId))) changed = true
        }
        return changed
    }

    /**
     * The links of the page [documentId] to a file are those of [actorIds] too
     *
     * @return whether the file has to register again
     */
    fun addActors(reservationId: String, documentId: String, actorIds: Collection<String>): Boolean {
        var changed = false
        update(reservationId) { current ->
            val relinked = current.copy(
                documents = actorIds.fold(current.documents) { links, actorId -> links.withActor(documentId, actorId) },
                addedLinks = actorIds.fold(current.addedLinks) { links, actorId -> links.withActor(documentId, actorId) },
            )
            // a rejected file waits for the user, and the registration does not name the added links
            if (relinked.documents == current.documents || current.state == StagedState.Rejected) relinked
            else relinked.restaged().also { changed = true }
        }
        return changed
    }

    /** the files of [owner] linked from this page: older page ids are path hashes, which can be the same on every server */
    fun allWithLinkFrom(owner: UploadOwner, documentId: String): List<StagedUpload> =
        ofOwner(owner).filter { it.isLinkedFrom(documentId) }

    /** deletes temporary files and bytes that a cancel or a crash left, see [StagedBlobStore.sweep] */
    fun sweep(): Int
}

/** @return these links, where those of the page [documentId] are of [actorId] too */
private fun List<LinkingPage>.withActor(documentId: String, actorId: String): List<LinkingPage> =
    (this + filter { it.id == documentId }.map { it.copy(actorId = actorId) }).distinct()

private fun StagedUpload.isLinkedFrom(documentId: String) = (documents + addedLinks).any { it.id == documentId }

/** How [StagedUploadStore.addReplace] ended; nothing changed unless [Added] */
internal enum class AddedReplace {
    Added,

    /** the versions staged before are not the given ones any more: one reached the server, or the user gave it up */
    EarlierChanged,

    /** the kept bytes are gone */
    BytesGone,
}

/** whether both are the same versions with the same bases */
internal fun List<StagedUpload>.sameReplaces(other: List<StagedUpload>): Boolean =
    map { it.reservationId to it.replace } == other.map { it.reservationId to it.replace }

/** [StagedUploadStore] in the ObjectBox database and the staging directory of the selected scope */
internal class ObjectBoxStagedUploadStore(
    private val persistence: StagedUploadPersistenceManager,
    private val blobs: StagedBlobStore,
    moshi: Moshi,
) : StagedUploadStore {

    private val pagesAdapter = moshi.adapter<List<LinkingPage>>(
        Types.newParameterizedType(List::class.java, LinkingPage::class.java)
    )
    private val keptAdapter = moshi.adapter(KeptVersion::class.java)
    private val supersededAdapter = moshi.adapter(Superseded::class.java)

    /** new bytes and the deletion of unreferenced ones never run at the same time, nor during a switch of the scope */
    private val blobLock get() = blobs.lock

    override val changes: Flow<List<StagedUpload>> = persistence.observeAll().map { list -> list.map { it.toModel() } }

    override fun ofOwner(owner: UploadOwner): List<StagedUpload> =
        persistence.ofOwner(owner.origin, owner.account).map { it.toModel() }

    override fun get(reservationId: String): StagedUpload? = persistence.byReservationId(reservationId)?.toModel()

    override fun write(input: InputStream, onProgress: (Long) -> Unit): PendingBlob = blobs.write(input, onProgress)

    override fun add(upload: StagedUpload, bytes: PendingBlob) {
        synchronized(blobLock) {
            blobs.commit(bytes)
            persistence.put(upload.toEntity(StagedUploadEntity()))
        }
    }

    override fun addReplace(
        upload: StagedUpload,
        bytes: PendingBlob?,
        earlier: List<StagedUpload>,
        alongside: () -> Unit,
    ): AddedReplace = synchronized(blobLock) {
        val result = persistence.inTransaction {
            if (!ofOwner(upload.owner).replacesOf(upload.replace?.id.orEmpty()).sameReplaces(earlier)) return@inTransaction AddedReplace.EarlierChanged
            if (bytes != null) {
                blobs.commit(bytes)
            } else {
                val kept = blobs.file(upload.sha256)
                if (!kept.isFile || kept.length() != upload.size) return@inTransaction AddedReplace.BytesGone
            }
            persistence.put(upload.toEntity(StagedUploadEntity()))
            earlier.forEach { persistence.remove(it.reservationId) }
            alongside()
            AddedReplace.Added
        }
        // only once they are gone for sure
        if (result == AddedReplace.Added) earlier.forEach { releaseBytes(it.sha256) }
        result
    }

    // the lock before the transaction, like in addReplace: the change may release bytes
    override fun unlessReplaced(owner: UploadOwner, resourceId: String, change: () -> Unit): Boolean = synchronized(blobLock) {
        persistence.inTransaction {
            val replaced = ofOwner(owner).any { it.replace?.id == resourceId }
            if (!replaced) change()
            !replaced
        }
    }

    override fun keptBytes(sha256: String): File? = blobs.file(sha256).takeIf { it.isFile }

    override fun releaseBytes(sha256: String) = synchronized(blobLock) {
        if (!persistence.isBlobReferenced(sha256)) blobs.delete(sha256)
    }

    override fun update(reservationId: String, change: (StagedUpload) -> StagedUpload): StagedUpload? {
        var changed: StagedUpload? = null
        persistence.update(reservationId) { entity ->
            val unreadablePages = entity.documentsJson.takeIf { readPagesOrNull(it) == null }
            changed = change(entity.toModel()).also { it.toEntity(entity) }
            // pages that could not be read stay as they were, instead of becoming none
            if (unreadablePages != null && changed?.documents.isNullOrEmpty()) entity.documentsJson = unreadablePages
        }
        return changed
    }

    override fun remove(reservationId: String): StagedUpload? = synchronized(blobLock) {
        val removed = persistence.remove(reservationId)?.toModel() ?: return null
        if (!persistence.isBlobReferenced(removed.sha256)) blobs.delete(removed.sha256)
        removed
    }

    override fun bytesOf(upload: StagedUpload): File = blobs.file(upload.sha256)

    override fun sweep(): Int = synchronized(blobLock) {
        blobs.sweep(isReferenced = persistence::isBlobReferenced, tmpOlderThan = System.currentTimeMillis() - STALE_TMP_MS)
    }

    private fun StagedUploadEntity.toModel() = StagedUpload(
        reservationId = reservationId,
        owner = UploadOwner(origin, account),
        path = path,
        sha256 = sha256,
        size = size,
        mimeType = mimeType,
        documents = readPages(documentsJson),
        addedLinks = addedLinksJson?.let(::readPages).orEmpty(),
        state = StagedState.of(state),
        reason = reason,
        message = message,
        finalPath = finalPath,
        finalId = finalId,
        namedAt = namedAt,
        received = received,
        hashMismatches = hashMismatches,
        failures = failures,
        retryAt = retryAt,
        revision = revision,
        createdAt = createdAt,
        replace = if (mode == MODE_REPLACE) {
            val id = replaceId
            val base = baseSha256
            if (id == null || base == null) Timber.e { "A replace without its file or base: $reservationId" }
            // still a replace: the server refuses it, as a new file it would be added next to the one it replaces
            ReplaceTarget(id.orEmpty(), base.orEmpty())
        } else null,
        keptBoth = keptBothJson?.let { json -> readJson(json) { keptAdapter.fromJson(it) } },
        recreated = recreated,
        supersedes = supersedesJson?.let { json -> readJson(json) { supersededAdapter.fromJson(it) } },
    )

    private fun <T> readJson(json: String, parse: (String) -> T?): T? = try {
        parse(json)
    } catch (e: Exception) {
        Timber.e(e) { "Unreadable part of a staged file: $json" }
        null
    }

    private fun readPages(json: String): List<LinkingPage> = readPagesOrNull(json) ?: emptyList()

    /** null if [json] can not be read; the file still goes to the server, only a rename would not reach its links */
    private fun readPagesOrNull(json: String): List<LinkingPage>? = try {
        pagesAdapter.fromJson(json).orEmpty()
    } catch (e: Exception) {
        Timber.e(e) { "Unreadable pages of a staged file: $json" }
        null
    }

    /** writes the model into [entity], which keeps its database id */
    private fun StagedUpload.toEntity(entity: StagedUploadEntity): StagedUploadEntity = entity.apply {
        reservationId = this@toEntity.reservationId
        origin = owner.origin
        account = owner.account
        path = this@toEntity.path
        sha256 = this@toEntity.sha256
        size = this@toEntity.size
        mimeType = this@toEntity.mimeType
        mode = if (replace != null) MODE_REPLACE else MODE_CREATE
        replaceId = replace?.id
        baseSha256 = replace?.baseSha256
        keptBothJson = keptBoth?.let { keptAdapter.toJson(it) }
        recreated = this@toEntity.recreated
        supersedesJson = supersedes?.let { supersededAdapter.toJson(it) }
        documentsJson = pagesAdapter.toJson(documents)
        addedLinksJson = addedLinks.takeUnless { it.isEmpty() }?.let(pagesAdapter::toJson)
        state = this@toEntity.state.value
        reason = this@toEntity.reason
        message = this@toEntity.message
        finalPath = this@toEntity.finalPath
        finalId = this@toEntity.finalId
        namedAt = this@toEntity.namedAt
        received = this@toEntity.received
        hashMismatches = this@toEntity.hashMismatches
        failures = this@toEntity.failures
        retryAt = this@toEntity.retryAt
        revision = this@toEntity.revision
        createdAt = this@toEntity.createdAt
        updatedAt = System.currentTimeMillis()
    }

    private companion object {
        const val MODE_CREATE = "create"
        const val MODE_REPLACE = "replace"

        /** a temporary file this old is not written any more: staging a file takes seconds to minutes */
        const val STALE_TMP_MS = 60 * 60_000L
    }
}
