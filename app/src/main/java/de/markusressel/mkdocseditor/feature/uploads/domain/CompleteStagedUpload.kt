package de.markusressel.mkdocseditor.feature.uploads.domain

import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.feature.editor.domain.PreviewFileCache
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUploadStore
import de.markusressel.mkdocseditor.storage.AppStorageManager
import de.markusressel.mkdocsrestclient.resource.ResourceModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Date
import javax.inject.Inject

/**
 * The server has a staged file: its bytes go into the caches under the final id, so the preview switches without a
 * second download, then the staged copy is dropped (docs/offline-resources.md section 8 in the backend)
 */
internal class CompleteStagedUpload(
    private val store: StagedUploadStore,
    /** keeps a copy of the file under the resource's id, as if it was downloaded */
    private val keepFile: (id: String, name: String, file: File) -> Unit,
    /** keeps the bytes for the preview */
    private val keepPreview: (id: String, modtime: Date, bytes: ByteArray) -> Unit,
) : UploadCompletion {

    @Inject
    constructor(
        store: StagedUploadStore,
        previewFileCache: PreviewFileCache,
        appStorageManager: AppStorageManager,
    ) : this(
        store = store,
        keepFile = { id, name, file -> appStorageManager.copyToFile(id, name, file) },
        keepPreview = { id, modtime, bytes -> previewFileCache.put(id, modtime, bytes) },
    )

    override suspend fun complete(upload: StagedUpload, resource: ResourceModel?) {
        withContext(Dispatchers.IO) {
            if (resource != null) seedCaches(upload, resource)
            store.remove(upload.reservationId)
        }
    }

    private fun seedCaches(upload: StagedUpload, resource: ResourceModel) {
        // only images the page shows: the file cache has no budget yet, a video would stay in it for good
        if (!upload.isImage || upload.size > MAX_PREVIEW_SEED_BYTES) return
        try {
            val file = store.bytesOf(upload)
            if (!file.isFile) return
            keepFile(resource.id, resource.name, file)
            keepPreview(resource.id, resource.modtime, file.readBytes())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // only a cache: the preview downloads the file instead
            Timber.w(e) { "Could not keep the uploaded file ${resource.id} in the caches" }
        }
    }

    private companion object {
        const val MAX_PREVIEW_SEED_BYTES = 6L * 1024 * 1024
    }
}
