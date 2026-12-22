package de.markusressel.mkdocseditor.feature.uploads.domain

import android.net.Uri
import androidx.annotation.StringRes
import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.common.data.ServerFeatures
import de.markusressel.mkdocseditor.feature.common.data.TransferProgress
import de.markusressel.mkdocseditor.feature.common.ui.userMessage
import de.markusressel.mkdocseditor.feature.editor.domain.EditorFiles
import de.markusressel.mkdocseditor.feature.editor.domain.PickerMarkdown
import de.markusressel.mkdocseditor.feature.editor.domain.UploadSource
import de.markusressel.mkdocseditor.feature.editor.domain.imageWidthAttribute
import de.markusressel.mkdocseditor.feature.editor.domain.readImageWidth
import de.markusressel.mkdocseditor.feature.editor.domain.shrinkImage
import de.markusressel.mkdocseditor.feature.filebrowser.data.LinkPaths
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceKind
import de.markusressel.mkdocseditor.feature.uploads.data.LinkingPage
import de.markusressel.mkdocseditor.feature.uploads.data.PendingBlob
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocsrestclient.reservation.ReservationApi
import de.markusressel.mkdocsrestclient.reservation.ReservationState
import de.markusressel.mkdocsrestclient.sync.automerge.CopyLineage
import de.markusressel.mkdocsrestclient.sync.automerge.loadOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

private class EmptyFileException : Exception("The file is empty")

private class TooLargeException(size: Long, limit: Long) : Exception("The file has $size bytes, the server takes $limit")

/**
 * Where staged files go
 *
 * @param folderPath the folder below the docs folder, empty for the root
 * @param namesInFolder the names of the files and pages the tree shows in the folder
 * @param page the page that links to the files, null when the files are added without one (the file browser)
 */
internal data class StageTarget(
    val folderPath: String,
    val namesInFolder: Collection<String>,
    val page: LinkSource? = null,
)

/**
 * The page the links to staged files go into
 *
 * @param documentId the id of the page
 * @param path the page's path below the docs folder, like `garten/beete.md`
 * @param lineage the actor and lineage of the page's copy as the editor has it, null when it has none
 */
internal data class LinkSource(val documentId: String, val path: String, val lineage: CopyLineage? = null)

/**
 * @param snippets the Markdown for the staged files, relative to the page
 * @param failure why staging stopped, if it did. The files before it are in [snippets].
 */
internal data class StageResult(
    val snippets: List<String>,
    @param:StringRes val failure: Int? = null,
)

/**
 * Stages files: copies them into the staging directory of the server scope (large photos scaled down), under names
 * that are free, and creates the Markdown for them. Online and offline alike, the files go to the server in the
 * background afterwards (docs/offline-resources.md section 4 in the backend). A file stays on the device until the
 * server confirms it.
 *
 * One for the whole app: adds that run at the same time have to know the names of each other, see [FolderNames].
 */
@Singleton
internal class StageFilesUseCase(
    private val source: UploadSource,
    /** the paths others are uploading, null when the server can't be asked */
    private val reservedPaths: suspend (ReservationApi) -> Set<String>?,
    /** new files wait for a registration: the gate has to wait for it again */
    private val onStaged: suspend () -> Unit,
    /** the width of an image, null if it can not be read */
    private val imageWidth: (ByteArray) -> Int? = ::readImageWidth,
    private val maxUploadBytes: suspend (BoundWiki) -> Long? = { null },
    private val shrink: (name: String, bytes: ByteArray) -> ByteArray = ::shrinkImage,
    private val newReservationId: () -> String = { UUID.randomUUID().toString() },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    @Inject
    constructor(
        files: EditorFiles,
        registrations: PendingRegistrations,
        serverFeatures: ServerFeatures,
    ) : this(
        source = files,
        reservedPaths = { api ->
            api.listReservations().fold(
                success = { list -> list.filter { it.state !in FINISHED }.mapNotNullTo(mutableSetOf()) { it.path } },
                failure = { error ->
                    Timber.w(error) { "Could not ask the server for the files others upload" }
                    null
                },
            )
        },
        onStaged = { registrations.reset() },
        maxUploadBytes = { wiki -> serverFeatures.maxUploadBytes(wiki.backend) },
    )

    /**
     * Where files are staged. They stay there when another wiki is selected while they are copied.
     *
     * @param lineageOf the actor and lineage of the stored copy of a page of this wiki, null without one
     * @param maxUploadBytes the largest file the server takes, null if it does not say
     */
    class Wiki(
        val uploads: UploadTarget,
        val lineageOf: (documentId: String) -> CopyLineage? = { null },
        /** see [LocalPages.currentIdOf] */
        val currentIdOf: (documentId: String) -> String = { it },
        val maxUploadBytes: suspend () -> Long? = { null },
    )

    /**
     * See the other `invoke`
     *
     * @param wiki the one the files are added in: that of the open page, which can be another one than the selected
     */
    suspend operator fun invoke(
        wiki: BoundWiki,
        target: StageTarget,
        uris: List<Uri>,
        altText: String = "",
        maxWidth: Int? = null,
        onProgress: (TransferProgress) -> Unit = {},
    ): StageResult = invoke(
        Wiki(
            uploads = wiki.uploads,
            lineageOf = { documentId ->
                // the copy the page syncs with: its actor is bound to this account on the server
                wiki.documents.loadOrNull(documentId)
                    ?.takeUnless { it.isFromOtherServer(wiki.owner.origin) }
                    ?.let { CopyLineage(it.actorId, it.epoch) }
            },
            currentIdOf = wiki.localPages::currentIdOf,
            maxUploadBytes = { maxUploadBytes(wiki) },
        ),
        target, uris, altText, maxWidth, onProgress,
    )

    /**
     * The files are added all at once, after the last one is copied: the links to them follow right away, so there is no time
     * in which files are on their way to the server and the links to them can get lost. Cancelling the coroutine before that
     * ends it, and no file is added; after that it changes nothing any more.
     *
     * @param altText the text of the link, only for a single file
     * @param maxWidth the width limit of the images, null for their original size, see [imageWidthAttribute]
     * @param onProgress how far copying the current file is
     */
    suspend operator fun invoke(
        wiki: Wiki,
        target: StageTarget,
        uris: List<Uri>,
        altText: String = "",
        maxWidth: Int? = null,
        onProgress: (TransferProgress) -> Unit = {},
    ): StageResult {
        val folder = wiki.uploads.owner to target.folderPath
        // before the store is read: from then on, the names other adds put there are missing in what this one read
        val names = synchronized(running) { running.getOrPut(folder) { FolderNames() }.also { it.adds++ } }
        try {
            return stage(wiki, target, uris, altText, maxWidth, names.names, onProgress)
        } finally {
            synchronized(running) { if (--names.adds == 0) running -= folder }
        }
    }

    /**
     * The names files get in a folder. They are in the store only after the last file of an add is copied, so another one that
     * runs meanwhile finds them here. They stay until none runs any more: each reads the store only once.
     */
    private class FolderNames {
        var adds = 0
        val names = mutableSetOf<String>()
    }

    /** by the wiki and the path of the folder, guarded by itself */
    private val running = mutableMapOf<Pair<UploadOwner, String>, FolderNames>()

    /** @param running the names other adds chose in this folder, guarded by itself */
    private suspend fun stage(
        wiki: Wiki,
        target: StageTarget,
        uris: List<Uri>,
        altText: String,
        maxWidth: Int?,
        running: MutableSet<String>,
        onProgress: (TransferProgress) -> Unit,
    ): StageResult {
        val uploads = wiki.uploads
        val owner = uploads.owner
        val store = uploads.store
        // asked once; without an answer every name gets a part of its id, as offline
        val reserved = withContext(Dispatchers.IO) { reservedPaths(uploads.api) }
        val limit = wiki.maxUploadBytes()
        // the editor types the link with its next edit, which can be the first of a new actor, see [CopyLineage.actorId]
        val lineages = target.page?.let { page ->
            listOfNotNull(page.lineage, withContext(Dispatchers.IO) { wiki.lineageOf(page.documentId) }).distinctBy { it.actorId }
        }.orEmpty()
        val staged = withContext(Dispatchers.IO) { store.ofOwner(owner) }
        val taken = mutableSetOf<String>()
        taken += target.namesInFolder
        staged.flatMap { listOfNotNull(it.path, it.finalPath) }.filter { parentOf(it) == target.folderPath }.mapTo(taken) { nameOf(it) }
        reserved?.filter { parentOf(it) == target.folderPath }?.mapTo(taken) { nameOf(it) }

        val copied = mutableListOf<CopiedFile>()
        val created = mutableListOf<StagedUpload>()
        val widths = mutableMapOf<String, Int?>()
        var failure: Int? = null
        try {
            uris.forEach { uri ->
                val reservationId = newReservationId()
                val displayName = withContext(Dispatchers.IO) { source.name(uri) }
                val name = synchronized(running) {
                    chooseName(PickerMarkdown.sanitizeFileName(displayName), reservationId, offline = reserved == null, taken + running)
                        .also { running += it }
                }
                val progress = TransferProgress.start(name, upload = true)
                onProgress(progress)
                val image = ResourceKind.ofName(name) == ResourceKind.IMAGE
                if (!image && limit != null) {
                    // refused before copying: a large video would take long and could fill the storage
                    withContext(Dispatchers.IO) { source.size(uri) }?.let { size -> if (size > limit) throw TooLargeException(size, limit) }
                }
                val bytes: PendingBlob = withContext(Dispatchers.IO) {
                    if (image) {
                        val original = source.open(uri).use { it.readBytes() }
                        val content = withContext(Dispatchers.Default) { shrink(name, original) }
                        // of what is uploaded, a large photo is smaller now
                        widths[name] = withContext(Dispatchers.Default) { imageWidth(content) }
                        if (limit != null && content.size > limit) throw TooLargeException(content.size.toLong(), limit)
                        store.write(content.inputStream())
                    } else {
                        // copied while it is hashed, a large file never has to fit into memory
                        source.open(uri).use { input ->
                            store.write(input) { done -> onProgress(progress.copy(doneBytes = done)) }
                        }
                    }
                }
                // dropped unless the file is added, also when staging is cancelled meanwhile (bytes a cancel loses
                // before this point are swept at the next start)
                var unused: PendingBlob? = bytes
                try {
                    if (bytes.blob.size == 0L) throw EmptyFileException() // the server takes no empty files
                    if (limit != null && bytes.blob.size > limit) throw TooLargeException(bytes.blob.size, limit)
                    val path = if (target.folderPath.isEmpty()) name else "${target.folderPath}/$name"
                    val upload = StagedUpload(
                        reservationId = reservationId,
                        owner = owner,
                        path = path,
                        sha256 = bytes.blob.sha256,
                        size = bytes.blob.size,
                        mimeType = mimeTypeOf(name, withContext(Dispatchers.IO) { source.mimeType(uri) }),
                        documents = linkingPages(target.page, lineages, path),
                        createdAt = clock(),
                    )
                    copied += CopiedFile(uri, upload, bytes)
                    unused = null
                } finally {
                    unused?.discard()
                }
                onProgress(progress.copy(doneBytes = bytes.blob.size, totalBytes = bytes.blob.size))
            }
        } catch (ex: CancellationException) {
            copied.forEach { it.bytes.discard() }
            throw ex
        } catch (ex: EmptyFileException) {
            failure = R.string.upload_empty_file
        } catch (ex: TooLargeException) {
            Timber.w { ex.message ?: "Too large" }
            failure = R.string.upload_too_large
        } catch (ex: Exception) {
            Timber.e(ex) { "Could not stage a file" }
            failure = ex.userMessage()
        }
        if (!currentCoroutineContext().isActive) copied.forEach { it.bytes.discard() }
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            try {
                add(wiki, copied, created)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.e(ex) { "Could not add a file" }
                failure = ex.userMessage()
            } finally {
                // those that were not added
                copied.drop(created.size).forEach { it.bytes.discard() }
                if (created.isNotEmpty()) onStaged()
            }
        }

        val snippets = created.map { upload ->
            val name = upload.name
            val image = ResourceKind.ofName(name) == ResourceKind.IMAGE
            val label = PickerMarkdown.escapeLinkText(
                altText.trim().takeIf { created.size == 1 && it.isNotEmpty() }
                    ?: if (image) name.replace(Regex("\\.[^.]+$"), "") else name
            )
            val destination = destinationOf(target.page, upload.path)
            if (image) "![$label]($destination)" + imageWidthAttribute(maxWidth, widths[name]) else "[$label]($destination)"
        }
        return StageResult(snippets, failure)
    }

    private class CopiedFile(val uri: Uri, val upload: StagedUpload, val bytes: PendingBlob)

    /** @param added gets each file that was added */
    private suspend fun add(wiki: Wiki, files: List<CopiedFile>, added: MutableList<StagedUpload>) = withContext(Dispatchers.IO) {
        files.forEach { file ->
            // the page can have got another id while the files were copied
            val upload = file.upload.copy(documents = file.upload.documents.map { it.copy(id = wiki.currentIdOf(it.id)) })
            wiki.uploads.store.add(upload, file.bytes)
            added += upload
            source.onStaged(file.uri)
        }
    }

    private fun linkingPages(page: LinkSource?, lineages: List<CopyLineage>, path: String): List<LinkingPage> {
        page ?: return emptyList()
        if (lineages.isEmpty()) {
            // the file still goes to the server, only a rename on the server would not reach the link
            Timber.w { "The page ${page.documentId} has no local copy, its link is not registered" }
            return emptyList()
        }
        return lineages.map { LinkingPage(page.documentId, it.actorId, page.path, destinationOf(page, path)) }
    }

    /** the link from the page to the file, or the path from the root without a page */
    private fun destinationOf(page: LinkSource?, path: String): String =
        LinkPaths.linkPath(page?.path ?: "index.md", LinkPaths.Target(LinkPaths.TargetType.RESOURCE, path))

    companion object {
        private val FINISHED = setOf(ReservationState.DONE, ReservationState.EXPIRED, ReservationState.CANCELLED)

        private val GENERIC_NAME = Regex(
            "^(image|img|photo|picture|pic|screenshot|screen ?shot|file|download|unnamed|untitled|scan|video|movie|clip)" +
                "([ _-]?\\(?\\d*\\)?)?$"
        )
        private val CAMERA_NAME = Regex("^(img|pxl|dsc|dscn|dcim|vid|mvimg|photo|screenshot|signal|whatsapp ?image|pict?)[ _-].*")

        /**
         * Offline, or for a generic name (a pasted `image.png`, a camera's `IMG_…`), or a name that is taken, a file
         * gets 4 hex digits of its reservation id: `image-3fa2.png`. Two devices then hardly ever pick the same name,
         * so the server rarely has to rename (section 4 of docs/offline-resources.md in the backend).
         */
        internal fun chooseName(name: String, reservationId: String, offline: Boolean, taken: Collection<String>): String {
            val takenLower = taken.mapTo(mutableSetOf()) { it.lowercase(Locale.ROOT) }
            val tagged = offline || isGeneric(name) || name.lowercase(Locale.ROOT) in takenLower
            val candidate = if (tagged) withSuffix(name, reservationId.filter { it.isLetterOrDigit() }.take(4)) else name
            return PickerMarkdown.uniqueName(taken, candidate)
        }

        internal fun isGeneric(name: String): Boolean {
            val stem = name.substringBeforeLast('.').lowercase(Locale.ROOT).trim()
            return stem.isEmpty() || stem.all { it.isDigit() || it == '-' || it == '_' || it == ' ' } ||
                GENERIC_NAME.matches(stem) || CAMERA_NAME.matches(stem)
        }

        private fun withSuffix(name: String, suffix: String): String {
            val dot = name.lastIndexOf('.')
            return if (dot > 0) "${name.substring(0, dot)}-$suffix${name.substring(dot)}" else "$name-$suffix"
        }

        private val KNOWN_TYPES = mapOf(
            "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "gif" to "image/gif",
            "webp" to "image/webp", "svg" to "image/svg+xml", "bmp" to "image/bmp", "avif" to "image/avif",
            "heic" to "image/heic", "pdf" to "application/pdf", "txt" to "text/plain", "zip" to "application/zip",
            "mp4" to "video/mp4", "mp3" to "audio/mpeg", "stl" to "model/stl", "scad" to "application/x-openscad",
        )

        /** from the name first: the server decides by the name too */
        internal fun mimeTypeOf(name: String, reported: String?): String {
            val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return KNOWN_TYPES[extension]
                ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
                ?: reported?.takeIf { it.isNotBlank() && it != "*/*" }
                ?: "application/octet-stream"
        }

        private fun parentOf(path: String) = path.substringBeforeLast('/', "")
        private fun nameOf(path: String) = path.substringAfterLast('/')
    }
}
