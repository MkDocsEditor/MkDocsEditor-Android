package de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase

import de.markusressel.mkdocseditor.feature.common.data.TransferProgress
import de.markusressel.mkdocseditor.feature.common.data.percentSteps
import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocseditor.storage.ResourceFiles
import de.markusressel.mkdocseditor.storage.ResourceVariant
import de.markusressel.mkdocsrestclient.BackendNotConfiguredException
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Path
import java.util.Date
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The original of a file of the server, for the preview and to open, download or share it. Never a still: a large image
 * prefetched as a still is downloaded here in full.
 */
@Singleton
class DownloadResourceUseCase internal constructor(
    /** the selected server and account now: its client and the files kept of it, always together */
    private val source: suspend () -> Source,
    private val now: () -> Long = System::currentTimeMillis,
) {
    internal class Source(val client: IMkDocsRestClient, val files: ResourceFiles)

    @Inject
    internal constructor(wikis: BoundWikis) : this(
        source = { wikis.current()?.let { Source(it.client, it.files) } ?: throw BackendNotConfiguredException() },
    )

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
        val source = source()
        val files = source.files
        val variant = ResourceVariant.Original(name)
        val stored = files.file(resourceId, modtime, variant)
        if (withContext(Dispatchers.IO) { stored.isFile }) {
            withContext(Dispatchers.IO) { files.markShown(resourceId, modtime) }
            return stored.toPath()
        }
        // into a file as it arrives: a large video would not fit into memory
        val incoming = withContext(Dispatchers.IO) { files.incoming() }
        return try {
            val progress = TransferProgress.start(name, upload = false)
            onProgress(progress)
            source.client.downloadResourceTo(resourceId, incoming, percentSteps { done, total ->
                onProgress(progress.copy(doneBytes = done, totalBytes = total))
            }).get()
            val kept = withContext(Dispatchers.IO) { files.moveIn(resourceId, modtime, variant, incoming, shown = now()) }
                ?: throw IOException(
                    if (files.isRemoved) "The files of this server were removed meanwhile"
                    else "The file was deleted on the server while it downloaded"
                )
            kept.toPath()
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            if (orStored && stored.isFile) return stored.toPath()
            throw ex
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                if (incoming.exists() && !incoming.delete()) Timber.w { "Could not delete the download ${incoming.name}" }
            }
        }
    }
}
