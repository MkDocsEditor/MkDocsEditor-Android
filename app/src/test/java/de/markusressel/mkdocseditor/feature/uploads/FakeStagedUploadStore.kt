package de.markusressel.mkdocseditor.feature.uploads

import de.markusressel.mkdocseditor.feature.uploads.data.PendingBlob
import de.markusressel.mkdocseditor.feature.uploads.data.StagedBlobStore
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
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

    override fun ofOwner(owner: UploadOwner) = uploads.value.filter { it.owner == owner }.sortedBy { it.createdAt }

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
