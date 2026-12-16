package de.markusressel.mkdocseditor.feature.editor.domain

import timber.log.Timber
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.feature.model.domain.isModel
import android.util.LruCache
import android.webkit.MimeTypeMap
import android.webkit.WebResourceResponse
import androidx.compose.ui.graphics.ImageBitmap
import de.markusressel.mkdocseditor.feature.editor.ui.compose.picker.DocumentTextLoader
import de.markusressel.mkdocseditor.feature.editor.ui.compose.preview.PreviewResourceLoader
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.tree.ThumbnailLoader
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeTextDocument
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import javax.inject.Inject

private const val THUMBNAIL_SIZE_PX = 128
private const val THUMBNAIL_CACHE_SIZE = 200

/** the edge of the still of a 3D model in the preview, as in the web client */
private const val MODEL_STILL_SIZE_PX = 256

/** the stills of 3D models kept in memory */
private const val MODEL_STILL_CACHE_SIZE = 50

/**
 * What the pickers and the preview show from other pages and files
 */
internal class EditorResources @Inject constructor(
    private val restClient: IMkDocsRestClient,
    localDocumentStore: LocalDocumentStore,
    private val previewFileCache: PreviewFileCache,
) {
    /** the text of other documents, for their headings in the link picker */
    val documentTextLoader = DocumentTextLoader { documentId ->
        withContext(Dispatchers.IO) {
            restClient.getDocumentContent(documentId).fold(success = { it }, failure = { null })
                ?: localDocumentStore.load(documentId)?.let { AutomergeTextDocument.load(it.documentState).text }
        }
    }

    private val thumbnails = object : LruCache<String, ImageBitmap>(THUMBNAIL_CACHE_SIZE) {}

    private val modelStills = object : LruCache<String, ByteArray>(MODEL_STILL_CACHE_SIZE) {}

    /**
     * A PNG still of a 3D model, rendered by the server; null when it can not (an older server, offline). A tap opens
     * the model on the page of the file.
     */
    private suspend fun modelStill(resource: ResourceData): ByteArray? {
        val key = "${resource.id}@${resource.modtime.time}"
        modelStills.get(key)?.let { return it }
        return restClient.getResourceThumbnail(resource.id, MODEL_STILL_SIZE_PX).fold(
            success = { it.also { modelStills.put(key, it) } },
            failure = { e ->
                Timber.w(e, "Could not load the still of a model")
                null
            },
        )
    }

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
     * them, as in a browser.
     */
    fun previewResourceLoader(tree: () -> WikiTree?) = PreviewResourceLoader { encodedPath ->
        val current = tree() ?: return@PreviewResourceLoader null
        val resource = (current.resolve(current.root, encodedPath) as? WikiItem.Resource)?.resource
            ?: return@PreviewResourceLoader null
        if (isModel(resource.name)) {
            val still = runBlocking { modelStill(resource) } ?: return@PreviewResourceLoader null
            return@PreviewResourceLoader WebResourceResponse("image/png", null, still.inputStream())
        }
        val bytes = runBlocking { previewFileCache.get(resource) } ?: return@PreviewResourceLoader null
        val extension = resource.name.substringAfterLast('.', "").lowercase()
        val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
        WebResourceResponse(mimeType, null, bytes.inputStream())
    }
}
