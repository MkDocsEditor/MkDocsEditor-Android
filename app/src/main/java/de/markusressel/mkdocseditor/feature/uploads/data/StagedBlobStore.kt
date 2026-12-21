package de.markusressel.mkdocseditor.feature.uploads.data

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID

/** the sha256 (lowercase hex) and size of staged bytes */
internal data class StagedBlob(val sha256: String, val size: Long)

/**
 * The bytes of staged files, content-addressed: `<directory>/<sha256>`, so the same file staged twice is stored once.
 * The directory follows the selected server scope, see [switchTo].
 */
internal class StagedBlobStore(
    directory: File,
    /**
     * Held around operations that read the database of the scope and change its bytes, and around the switch of both
     * to another scope, so bytes are never committed or deleted in the directory of another scope. Two stores that may
     * work on the same directory share one.
     */
    val lock: Any = Any(),
) {

    @Volatile
    var directory: File = directory
        private set

    fun switchTo(directory: File) = synchronized(lock) {
        this.directory = directory
    }

    /** where the bytes with this sha256 are, or would be */
    fun file(sha256: String): File = File(directory, sha256)

    /**
     * Copies a stream into a new file of the staging directory while hashing it, so a large file never has to fit into
     * memory. The file gets its final name with [commit].
     *
     * @param onProgress the bytes copied so far
     */
    fun write(input: InputStream, onProgress: (Long) -> Unit = {}): PendingBlob {
        val target = directory.apply { mkdirs() }
        val temporary = File(target, ".${UUID.randomUUID()}.tmp")
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        try {
            DigestInputStream(input, digest).use { hashing ->
                temporary.outputStream().use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = hashing.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        size += read
                        onProgress(size)
                    }
                    output.fd.sync()
                }
            }
        } catch (e: Exception) {
            temporary.delete()
            throw e
        }
        return PendingBlob(temporary, StagedBlob(digest.digest().toHex(), size))
    }

    fun write(bytes: ByteArray): PendingBlob = write(bytes.inputStream())

    /**
     * Gives written bytes their final name. Bytes with the same sha256 that are there already stay, they are the same.
     * Call it under the same lock as the deletion of unreferenced bytes, so new bytes are never deleted.
     */
    fun commit(pending: PendingBlob) {
        val target = file(pending.blob.sha256)
        if (target.exists() && target.length() == pending.blob.size) {
            pending.temporary.delete()
            return
        }
        if (!pending.temporary.renameTo(target)) {
            pending.temporary.delete()
            throw IOException("Could not store the staged file $target")
        }
    }

    fun delete(sha256: String) {
        file(sha256).delete()
    }

    /**
     * Deletes what a cancel or a crash left: temporary files older than [tmpOlderThan] (younger ones may still be
     * written) and bytes no file needs. Call it under the same lock as [commit].
     *
     * @return the number of deleted files
     */
    fun sweep(isReferenced: (sha256: String) -> Boolean, tmpOlderThan: Long): Int {
        var deleted = 0
        directory.listFiles().orEmpty().forEach { file ->
            val stray = if (file.name.endsWith(".tmp")) file.lastModified() < tmpOlderThan else !isReferenced(file.name)
            if (stray && file.isFile && file.delete()) deleted++
        }
        return deleted
    }

    companion object {
        private const val BUFFER_SIZE = 64 * 1024
    }
}

/** bytes written into the staging directory, under a temporary name until [StagedBlobStore.commit] */
internal class PendingBlob(val temporary: File, val blob: StagedBlob) {
    /** drops the bytes when they are not needed after all */
    fun discard() {
        temporary.delete()
    }
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
