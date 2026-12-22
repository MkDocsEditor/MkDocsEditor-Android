package de.markusressel.mkdocseditor.feature.uploads

import de.markusressel.mkdocseditor.feature.uploads.data.AddedReplace
import de.markusressel.mkdocseditor.feature.uploads.data.PendingBlob
import de.markusressel.mkdocseditor.feature.uploads.data.StagedBlobStore
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.data.replacesOf
import de.markusressel.mkdocseditor.feature.uploads.data.sameReplaces
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.InputStream
import java.nio.file.Files

/** [StagedUploadStore] in memory, with the bytes in a temporary directory */
internal class FakeStagedUploadStore : StagedUploadStore {
    val directory: File = Files.createTempDirectory("staging").toFile()
    val blobs = StagedBlobStore(directory)
    private val uploads = MutableStateFlow<List<StagedUpload>>(emptyList())

    override val changes = uploads

    val all: List<StagedUpload> get() = uploads.value

    /** thrown by the next [ofOwner] */
    var failOfOwner: Exception? = null

    override fun ofOwner(owner: UploadOwner): List<StagedUpload> {
        failOfOwner?.let { failOfOwner = null; throw it }
        return uploads.value.filter { it.owner == owner }.sortedBy { it.createdAt }
    }

    override fun get(reservationId: String) = uploads.value.firstOrNull { it.reservationId == reservationId }

    override fun write(input: InputStream, onProgress: (Long) -> Unit): PendingBlob = blobs.write(input, onProgress)

    /** thrown by the next [add], before anything is stored */
    var failAdd: Exception? = null

    override fun add(upload: StagedUpload, bytes: PendingBlob) {
        failAdd?.let { failAdd = null; throw it }
        blobs.commit(bytes)
        uploads.update { it + upload }
    }

    /** a file whose bytes are [content] */
    fun add(upload: StagedUpload, content: ByteArray): StagedUpload {
        val pending = blobs.write(content)
        val staged = upload.copy(sha256 = pending.blob.sha256, size = pending.blob.size)
        add(staged, pending)
        return staged
    }

    /** bytes a notice keeps; [releaseBytes] deletes them */
    val released = mutableListOf<String>()

    /** called at the start of the next [addReplace]: something happens to the files meanwhile */
    var beforeAddReplace: (() -> Unit)? = null

    /** thrown by the next [addReplace], after its last change: everything is rolled back */
    var failAddReplace: Exception? = null

    override fun addReplace(upload: StagedUpload, bytes: PendingBlob?, earlier: List<StagedUpload>, alongside: () -> Unit): AddedReplace {
        beforeAddReplace?.let { beforeAddReplace = null; it() }
        if (!ofOwner(upload.owner).replacesOf(upload.replace!!.id).sameReplaces(earlier)) return AddedReplace.EarlierChanged
        if (bytes != null) blobs.commit(bytes) else if (keptBytes(upload.sha256) == null) return AddedReplace.BytesGone
        failAddReplace?.let { failAddReplace = null; throw it }
        // in one change, as in one transaction
        uploads.update { list -> list.filterNot { old -> earlier.any { it.reservationId == old.reservationId } } + upload }
        alongside()
        earlier.forEach { releaseBytes(it.sha256) }
        return AddedReplace.Added
    }

    override fun unlessReplaced(owner: UploadOwner, resourceId: String, change: () -> Unit): Boolean {
        val replaced = ofOwner(owner).any { it.replace?.id == resourceId }
        if (!replaced) change()
        return !replaced
    }

    override fun keptBytes(sha256: String): File? = blobs.file(sha256).takeIf { it.isFile }

    override fun releaseBytes(sha256: String) {
        released += sha256
        if (uploads.value.none { it.sha256 == sha256 }) blobs.delete(sha256)
    }

    override fun update(reservationId: String, change: (StagedUpload) -> StagedUpload): StagedUpload? {
        var changed: StagedUpload? = null
        uploads.update { list -> list.map { if (it.reservationId == reservationId) change(it).also { new -> changed = new } else it } }
        return changed
    }

    override fun remove(reservationId: String): StagedUpload? {
        val removed = get(reservationId) ?: return null
        uploads.update { list -> list.filterNot { it.reservationId == reservationId } }
        if (uploads.value.none { it.sha256 == removed.sha256 }) blobs.delete(removed.sha256)
        return removed
    }

    override fun bytesOf(upload: StagedUpload): File = blobs.file(upload.sha256)

    override fun sweep(): Int = blobs.sweep(isReferenced = { sha -> uploads.value.any { it.sha256 == sha } }, tmpOlderThan = Long.MAX_VALUE)

    fun close() = directory.deleteRecursively()
}
