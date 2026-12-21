package de.markusressel.mkdocseditor.feature.editor.domain

import de.markusressel.mkdocseditor.feature.uploads.ui.markedAsFailed
import de.markusressel.mkdocseditor.feature.model.domain.ModelStills
import de.markusressel.mkdocseditor.feature.model.domain.isModel
import android.util.LruCache
import android.webkit.MimeTypeMap
import android.webkit.WebResourceResponse
import androidx.compose.ui.graphics.ImageBitmap
import de.markusressel.mkdocseditor.feature.editor.ui.compose.picker.DocumentTextLoader
import de.markusressel.mkdocseditor.feature.editor.ui.compose.preview.PreviewResourceLoader
import de.markusressel.mkdocseditor.feature.filebrowser.data.LinkPaths
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.tree.ThumbnailLoader
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeTextDocument
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.withIndex
import kotlinx.coroutines.runBlocking
import de.markusressel.mkdocseditor.feature.filebrowser.data.SectionData
import de.markusressel.mkdocseditor.feature.resource.domain.version
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import javax.inject.Inject

private const val THUMBNAIL_SIZE_PX = 128
private const val THUMBNAIL_CACHE_SIZE = 200

/**
 * What the pickers and the preview show from other pages and files, for one screen. Its ViewModel closes it.
 */
internal class EditorResources @Inject constructor(
    restClient: IMkDocsRestClient,
    localDocumentStore: LocalDocumentStore,
    private val previewFileCache: PreviewFileCache,
    private val modelStills: ModelStills,
) : AutoCloseable {
    /** the text of other documents, for their headings in the link picker */
    val documentTextLoader = DocumentTextLoader { documentId ->
        withContext(Dispatchers.IO) {
            restClient.getDocumentContent(documentId).fold(success = { it }, failure = { null })
                ?: localDocumentStore.load(documentId)?.let { AutomergeTextDocument.load(it.documentState).text }
        }
    }

    private val thumbnails = object : LruCache<String, ImageBitmap>(THUMBNAIL_CACHE_SIZE) {}

    /** small images of resources for the pickers */
    val thumbnailLoader = ThumbnailLoader { resource ->
        val key = "${resource.id}@${resource.modtime.time}"
        thumbnails.get(key) ?: withContext(Dispatchers.IO) {
            previewFileCache.get(resource)?.let { decodeThumbnail(it, THUMBNAIL_SIZE_PX) }
        }?.also { thumbnails.put(key, it) }
    }

    /** the width of an image of the wiki, from the file the preview uses too; null if it can not be read */
    val imageWidthLoader = ImageWidthLoader { resource ->
        withContext(Dispatchers.IO) { previewFileCache.get(resource)?.let { readImageWidth(it) } }
    }

    /**
     * Loads the images of the preview: wiki paths are resolved in the tree, the files come
     * from the server with the session, or from the offline cache. They show no progress: the page renders around
     * them, as in a browser. Files this device staged show from their staged copy until the tree has them.
     *
     * @param staged the files of this device on their way to the server, with where their bytes are
     */
    fun previewResourceLoader(
        tree: StateFlow<WikiTree?>,
        staged: StateFlow<List<StagedFile>> = MutableStateFlow(emptyList()),
    ) = object : PreviewResourceLoader {
        override val modelGeneration = tree.map { modelVersionsOf(it) }.distinctUntilChanged().withIndex().map { it.index }

        // a file that reached the server leaves the staged ones before the tree has it: the page keeps the image it
        // shows until the tree changes, instead of showing it as missing for a moment
        override val imageGeneration = combine(
            imageGenerationOf(tree),
            staged.map { files -> files.mapTo(HashSet()) { it.key } }.scan(emptySet<String>()) { seen, keys -> seen + keys },
        ) { files, stagedKeys ->
            if (stagedKeys.isEmpty()) files else files + "-" + imageGenerationOf(stagedKeys)
        }.distinctUntilChanged()

        override fun modelVersion(encodedPath: String): String? {
            val current = tree.value ?: return null
            val resource = (current.resolve(current.root, encodedPath) as? WikiItem.Resource)?.resource ?: return null
            return resource.takeIf { isModel(it.name) }?.version()
        }

        override fun load(encodedPath: String): WebResourceResponse? {
            val current = tree.value
            val resource = current?.let { (it.resolve(it.root, encodedPath) as? WikiItem.Resource)?.resource }
                ?: return loadStaged(encodedPath)
            if (isModel(resource.name)) {
                // a PNG rendered by the server; without one the preview shows a tile, and a tap opens the model on its page
                val still = runBlocking { modelStills.get(resource) } ?: return null
                return WebResourceResponse("image/png", null, still.inputStream())
            }
            val bytes = runBlocking { previewFileCache.get(resource) } ?: return null
            val extension = resource.name.substringAfterLast('.', "").lowercase()
            val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
            return WebResourceResponse(mimeType, null, bytes.inputStream())
        }

        private fun loadStaged(encodedPath: String): WebResourceResponse? {
            val path = LinkPaths.resolvePath("/", encodedPath) ?: return null
            val staged = staged.value.firstOrNull { path == it.path || path == it.finalPath } ?: return null
            val file = staged.file
            if (!file.isFile) return null
            // the uploader sees what everyone else sees: this file did not reach the server
            staged.failedLabel?.let { label ->
                markedAsFailed(file, label)?.let { return WebResourceResponse("image/png", null, it.inputStream()) }
            }
            val extension = path.substringAfterLast('.', "").lowercase()
            val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
            return WebResourceResponse(mimeType, null, file.inputStream())
        }
    }

    override fun close() = modelStills.close()
}

/**
 * A file this device staged, as the preview shows it
 *
 * @param path the path it was staged at, below the docs folder
 * @param finalPath where the server put it, once it said so
 * @param file its bytes
 * @param failedLabel the mark of a file the server rejected for good, null while it is on its way
 */
internal data class StagedFile(
    val path: String,
    val finalPath: String?,
    val file: java.io.File,
    val failedLabel: String? = null,
) {
    /** changes when the file shows somewhere else, or differently */
    val key: String get() = "$path $finalPath ${file.name} ${failedLabel != null}"
}

/** the versions of the 3D models in [tree]; they change whenever a model changes */
internal fun modelVersionsOf(tree: WikiTree?): List<String> {
    if (tree == null) return emptyList()
    val versions = mutableListOf<String>()
    fun collect(section: SectionData) {
        section.resources.filter { isModel(it.name) }.forEach { versions += "${it.id} ${it.version()}" }
        section.subsections.forEach(::collect)
    }
    collect(tree.root)
    return versions
}

/**
 * A hash of the files of the wiki, see [PreviewResourceLoader.imageGeneration]. It comes from the files, not from a
 * count: a count starts again for each preview, and an address seen before could then stand for other files.
 */
internal fun imageGenerationOf(tree: Flow<WikiTree?>): Flow<String> =
    tree.map { imageGenerationOf(resourceVersionsOf(it)) }.distinctUntilChanged()

private fun imageGenerationOf(versions: Set<String>): String {
    val digest = MessageDigest.getInstance("SHA-256")
    versions.sorted().forEach { digest.update(it.toByteArray()); digest.update(0) }
    return digest.digest().take(8).joinToString("") { "%02x".format(it) }
}

/** the paths and versions of the files in [tree]; they change whenever a file is added, moved or replaced */
internal fun resourceVersionsOf(tree: WikiTree?): Set<String> {
    if (tree == null) return emptySet()
    return tree.allItems().filterIsInstance<WikiItem.Resource>()
        .mapTo(HashSet()) { "${tree.pathOf(it)} ${it.resource.modtime.time}" }
}
