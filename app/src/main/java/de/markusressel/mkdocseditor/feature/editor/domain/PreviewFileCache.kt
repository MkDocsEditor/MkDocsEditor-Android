package de.markusressel.mkdocseditor.feature.editor.domain

import android.util.LruCache
import com.github.ajalt.timberkt.Timber
import kotlinx.coroutines.CancellationException
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.DownloadResourceUseCase
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWiki
import de.markusressel.mkdocseditor.storage.ResourceFiles
import de.markusressel.mkdocseditor.storage.ResourceStore
import de.markusressel.mkdocseditor.storage.ResourceVariant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.Date
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The resources (images) shown by the preview. The preview renders again while the user types,
 * so files are kept in memory and downloaded only once per version. Downloads use the session
 * and also land in the files kept on the device ([ResourceStore]), which are used without a download. A large image
 * prefetched only as a still shows as that still.
 */
@Singleton
class PreviewFileCache internal constructor(
    /** the original, kept or downloaded */
    private val download: suspend (ResourceData) -> Path,
    /** the files kept for the selected server and account */
    private val currentFiles: () -> ResourceFiles,
    private val cache: LruCache<String, ByteArray> = newCache(),
) {
    @Inject
    constructor(downloadResourceUseCase: DownloadResourceUseCase, resourceStore: ResourceStore) : this(
        download = { resource -> downloadResourceUseCase(resource.id, resource.name, resource.modtime) },
        currentFiles = resourceStore::current,
    )

    /** the files of [wiki], also after another one was selected; what is in memory is shared */
    internal fun of(wiki: BoundWiki): PreviewFileCache {
        val download = DownloadResourceUseCase({ DownloadResourceUseCase.Source(wiki.client, wiki.files) })
        return PreviewFileCache(
            download = { resource -> download(resource.id, resource.name, resource.modtime) },
            currentFiles = { wiki.files },
            cache = cache,
        )
    }

    /**
     * @return the content of the resource, or null if it can't be loaded
     */
    suspend fun get(resource: ResourceData): ByteArray? {
        val files = currentFiles()
        val key = keyOf(files, resource.id, resource.modtime)
        cache.get(key)?.let { return it }
        return try {
            val path = keptStill(files, resource) ?: download(resource)
            Files.readAllBytes(path).also {
                // another wiki selected meanwhile: the download may be of its file with the same id
                if (it.size <= MAX_BYTES / 4 && currentFiles() === files) cache.put(key, it)
            }
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            Timber.w(ex) { "Could not load resource ${resource.id} for the preview" }
            null
        }
    }

    /** the still of a large image that was prefetched without its original */
    private suspend fun keptStill(files: ResourceFiles, resource: ResourceData): Path? = withContext(Dispatchers.IO) {
        if (files.has(resource.id, resource.modtime, ResourceVariant.Original(resource.name))) return@withContext null
        val still = ResourceVariant.Still(ResourceVariant.THUMBNAIL_PX)
        files.file(resource.id, resource.modtime, still).takeIf { it.isFile }?.also { files.markShown(resource.id, resource.modtime) }?.toPath()
    }

    /** the content of the resource if it is in memory already, without a download */
    fun peek(resource: ResourceData): ByteArray? = cache.get(keyOf(currentFiles(), resource.id, resource.modtime))

    /**
     * Keeps the bytes of a file that was just uploaded, so the preview does not download them again
     *
     * @param files of the server and account it was uploaded for
     */
    fun put(files: ResourceFiles, resourceId: String, modtime: Date, bytes: ByteArray) {
        if (bytes.size <= MAX_BYTES / 4) cache.put(keyOf(files, resourceId, modtime), bytes)
    }

    /** two wikis can have a file with the same id, and even with the same time */
    private fun keyOf(files: ResourceFiles, resourceId: String, modtime: Date) = "${files.root.path}/$resourceId@${modtime.time}"

    /** forgets a resource, after it was replaced */
    fun evictAll() = cache.evictAll()

    private companion object {
        const val MAX_BYTES = 24 * 1024 * 1024

        fun newCache() = object : LruCache<String, ByteArray>(MAX_BYTES) {
            override fun sizeOf(key: String, value: ByteArray) = value.size
        }
    }
}
