package de.markusressel.mkdocseditor.feature.editor.domain

import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFile
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingState
import de.markusressel.mkdocseditor.feature.uploads.ui.markedAsFailed
import de.markusressel.mkdocseditor.feature.uploads.ui.pendingPlaceholder
import de.markusressel.mkdocseditor.feature.model.domain.ModelStills
import de.markusressel.mkdocseditor.feature.model.domain.isModel
import android.util.LruCache
import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.feature.print.domain.PrintKind
import de.markusressel.mkdocseditor.feature.print.domain.PrintPictures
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
    private val restClient: IMkDocsRestClient,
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
        val pending = resource.pending
        // a file someone else uploads has no bytes yet; an own one has its staged copy
        if (pending != null && pending.file == null) return@ThumbnailLoader null
        val key = "${resource.id}@${resource.modtime.time}"
        thumbnails.get(key) ?: withContext(Dispatchers.IO) {
            val bytes = pending?.file?.takeIf { it.isFile }?.readBytes() ?: if (pending == null) previewFileCache.get(resource) else null
            bytes?.let { decodeThumbnail(it, THUMBNAIL_SIZE_PX) }
        }?.also { thumbnails.put(key, it) }
    }

    /** the width of an image of the wiki, from the file the preview uses too; null if it can not be read */
    val imageWidthLoader = ImageWidthLoader { resource ->
        withContext(Dispatchers.IO) {
            val pending = resource.pending
            // never ask the server for a file it doesn't have yet
            val bytes = if (pending == null) previewFileCache.get(resource) else pending.file?.takeIf { it.isFile }?.readBytes()
            bytes?.let { readImageWidth(it) }
        }
    }

    /**
     * Loads the images of the preview: wiki paths are resolved in the tree, the files come
     * from the server with the session, or from the offline cache. They show no progress: the page renders around
     * them, as in a browser. Files on their way to the server ([WikiTree.withPending]) show from their staged copy
     * (this device's), or as a placeholder that says whose upload they wait for (section 11 of
     * docs/offline-resources.md in the backend).
     *
     * @param tree the tree with the files on their way to the server
     * @param pending those files as they are now: the tree is not built again for each chunk that arrives
     * @param print for a print (`docs/pdf.md` of the backend, sections 4 and 7): large photos (in a folder print all
     * photos) come as their 1024 px thumbnail, 3D models as a still of the same size, see [PrintPictures]
     * @param sameServer for a print: whether its server is still the selected one; nothing loads after a switch
     * @param pendingLabel the text of the placeholder of someone else's file, and of the mark of an own rejected one
     */
    fun previewResourceLoader(
        tree: StateFlow<WikiTree?>,
        pending: StateFlow<List<PendingFile>> = MutableStateFlow(emptyList()),
        print: PrintKind? = null,
        sameServer: suspend () -> Boolean = { true },
        pendingLabel: (PendingFile) -> String = { "" },
    ) = object : PreviewResourceLoader {
        private val printPictures = print?.let { printPictures(sameServer, it) }

        override val modelGeneration = tree.map { modelVersionsOf(it) }.distinctUntilChanged().withIndex().map { it.index }

        // an own file that reached the server leaves the pending ones before the tree has it: the page keeps the image
        // it shows until the tree changes, instead of showing it as missing for a moment
        override val imageGeneration = combine(
            imageGenerationOf(tree),
            pending.map { pendingKeysOf(it) }.scan(emptySet<String>()) { seen, keys -> seen + keys },
        ) { files, pendingKeys ->
            if (pendingKeys.isEmpty()) files else files + "-" + imageGenerationOf(pendingKeys)
        }.distinctUntilChanged()

        override fun modelVersion(encodedPath: String): String? {
            val current = tree.value ?: return null
            val resource = (current.resolve(current.root, encodedPath) as? WikiItem.Resource)?.resource ?: return null
            return resource.takeIf { isModel(it.name) && it.pending == null }?.version()
        }

        override fun load(encodedPath: String): WebResourceResponse? {
            val current = tree.value ?: return null
            val resource = (current.resolve(current.root, encodedPath) as? WikiItem.Resource)?.resource ?: return null
            resource.pending?.let { inTree ->
                return loadPending(pending.value.firstOrNull { it.reservationId == inTree.reservationId } ?: inTree)
            }
            if (isModel(resource.name)) {
                // a PNG rendered by the server; without one the preview shows a tile, and a tap opens the model on its page
                val still = runBlocking { printPictures?.still(resource) ?: modelStills.get(resource) } ?: return null
                return WebResourceResponse("image/png", null, still.inputStream())
            }
            // the new version of the file staged on this device, already before the server has it
            pending.value.firstOrNull { it.replaces == resource.id }?.let { return loadPending(it) }
            printPictures?.let { pictures ->
                val picture = runBlocking { pictures.image(resource) } ?: return null
                return WebResourceResponse(picture.mimeType ?: mimeTypeOf(resource.name), null, picture.bytes.inputStream())
            }
            val bytes = runBlocking { previewFileCache.get(resource) } ?: return null
            return WebResourceResponse(mimeTypeOf(resource.name), null, bytes.inputStream())
        }

        private fun loadPending(file: PendingFile): WebResourceResponse? {
            val bytes = file.file
            if (!file.own || bytes == null) {
                return WebResourceResponse("image/png", null, pendingPlaceholder(pendingLabel(file), file.progress).inputStream())
            }
            if (!bytes.isFile) return null
            // the uploader sees what everyone else sees: this file did not reach the server
            if (file.state == PendingState.Failed) {
                markedAsFailed(bytes, pendingLabel(file))?.let { return WebResourceResponse("image/png", null, it.inputStream()) }
            }
            return WebResourceResponse(mimeTypeOf(file.name), null, bytes.inputStream())
        }
    }

    private fun printPictures(sameServer: suspend () -> Boolean, kind: PrintKind) = PrintPictures(
        thumbnail = { resource, size ->
            restClient.getResourceThumbnail(resource.id, size).fold(
                success = { it.bytes },
                failure = { e ->
                    Timber.w(e) { "No thumbnail of ${resource.id} for the print, taking what the preview shows" }
                    null
                },
            )
        },
        inMemory = previewFileCache::peek,
        original = previewFileCache::get,
        previewStill = { modelStills.get(it) },
        sameServer = sameServer,
        kind = kind,
    )

    private fun mimeTypeOf(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

    override fun close() = modelStills.close()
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
        .filter { it.resource.pending == null }
        .mapTo(HashSet()) { "${tree.pathOf(it)} ${it.resource.modtime.time}" }
}

/** the files on their way to the server as the preview shows them: a new key when one shows differently */
private fun pendingKeysOf(pending: List<PendingFile>): Set<String> =
    pending.mapTo(HashSet()) { "${it.path} ${it.own} ${it.state} ${((it.progress ?: 0f) * 10).toInt()} ${it.replaces?.let { _ -> it.reservationId }}" }
