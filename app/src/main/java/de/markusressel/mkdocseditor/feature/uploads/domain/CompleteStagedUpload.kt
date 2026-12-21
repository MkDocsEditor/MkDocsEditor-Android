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
import javax.inject.Inject

/**
 * The server has a staged file: its bytes go into the caches under the final id, so the preview switches without a
 * second download, then the staged copy is dropped (docs/offline-resources.md section 8 in the backend)
 */
internal class CompleteStagedUpload @Inject constructor(
    private val store: StagedUploadStore,
    private val previewFileCache: PreviewFileCache,
    private val appStorageManager: AppStorageManager,
) : UploadCompletion {

    override suspend fun complete(upload: StagedUpload, resource: ResourceModel?) {
        withContext(Dispatchers.IO) {
            if (resource != null) seedCaches(upload, resource)
            store.remove(upload.reservationId)
        }
    }

    private fun seedCaches(upload: StagedUpload, resource: ResourceModel) {
        try {
            val file = store.bytesOf(upload)
            if (!file.isFile) return
            appStorageManager.copyToFile(resource.id, resource.name, file)
            if (upload.isImage && file.length() <= MAX_PREVIEW_SEED_BYTES) {
                previewFileCache.put(resource.id, resource.modtime, file.readBytes())
            }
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
