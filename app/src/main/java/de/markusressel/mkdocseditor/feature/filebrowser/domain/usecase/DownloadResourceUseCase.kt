package de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase

import de.markusressel.mkdocseditor.feature.common.data.TransferProgress
import de.markusressel.mkdocseditor.feature.common.data.percentSteps
import de.markusressel.mkdocseditor.storage.ResourceStore
import de.markusressel.mkdocseditor.storage.ResourceVariant
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.util.Date
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The original of a file of the server, for the preview and to open, download or share it. Never a still: a large image
 * prefetched as a still is downloaded here in full.
 */
@Singleton
class DownloadResourceUseCase @Inject constructor(
    private val restClient: IMkDocsRestClient,
    private val resourceStore: ResourceStore,
) {
    /**
     * A version kept on the device is used without a download. Cancelling the coroutine ends the download.
     *
     * @param modtime the version of the file
     * @param onProgress how far the download is, on a network thread
     * @param orStored whether a failed download returns this version when it was kept meanwhile
     */
    suspend operator fun invoke(
        resourceId: String,
        name: String,
        modtime: Date,
        onProgress: (TransferProgress) -> Unit = {},
        orStored: Boolean = true,
    ): Path {
        val files = resourceStore.current()
        val variant = ResourceVariant.Original(name)
        val stored = files.file(resourceId, modtime, variant)
        if (withContext(Dispatchers.IO) { stored.isFile }) {
            withContext(Dispatchers.IO) { files.markShown(resourceId, modtime) }
            return stored.toPath()
        }
        return try {
            val progress = TransferProgress.start(name, upload = false)
            onProgress(progress)
            val data = restClient.downloadResource(resourceId, percentSteps { done, total ->
                onProgress(progress.copy(doneBytes = done, totalBytes = total))
            }).get()
            withContext(Dispatchers.IO) { files.write(resourceId, modtime, variant, data) }.toPath()
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            if (orStored && stored.isFile) return stored.toPath()
            throw ex
        }
    }
}
