package de.markusressel.mkdocseditor.feature.uploads.domain

import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.feature.editor.domain.PreviewFileCache
import de.markusressel.mkdocseditor.feature.uploads.data.SentItem
import de.markusressel.mkdocseditor.feature.uploads.data.SentItemStore
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUploadStore
import de.markusressel.mkdocseditor.storage.ResourceFiles
import de.markusressel.mkdocseditor.storage.ResourceVariant
import de.markusressel.mkdocsrestclient.resource.ResourceModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Date

/**
 * The server has a staged file: its bytes go into the caches under the final id, so the preview switches without a
 * second download, then the staged copy is dropped (docs/offline-resources.md section 8 in the backend)
 */
internal class CompleteStagedUpload(
    private val store: StagedUploadStore,
    /** keeps a copy of the file under the resource's id, as if it was downloaded */
    private val keepFile: (id: String, modtime: Date, name: String, file: File) -> Unit,
    /** keeps the bytes for the preview */
    private val keepPreview: (id: String, modtime: Date, bytes: ByteArray) -> Unit,
    /** what a replace did, see [ReplaceOutcomes]; false when that can not be told yet */
    private val onReplaced: suspend (StagedUpload, ResourceModel?) -> Boolean,
    /** a new file is on the server: the links to it can still need it, see [SentItem] */
    private val onSent: (StagedUpload) -> Unit,
) : UploadCompletion {

    /** @param files where [store]'s server and account keep their files */
    constructor(
        store: StagedUploadStore, files: ResourceFiles, previewFileCache: PreviewFileCache, replaceOutcomes: ReplaceOutcomes, sent: SentItemStore,
    ) : this(
        store = store,
        keepFile = { id, modtime, name, file ->
            // the page shows it right away
            files.copy(id, modtime, ResourceVariant.Original(name), file, shown = System.currentTimeMillis())
        },
        keepPreview = { id, modtime, bytes -> previewFileCache.put(files, id, modtime, bytes) },
        onReplaced = replaceOutcomes::onDone,
        onSent = { sent.add(SentItem.of(it, System.currentTimeMillis())) },
    )

    override suspend fun complete(upload: StagedUpload, resource: ResourceModel?, justCreated: Boolean): Boolean {
        // before the staged file goes: its notice keeps the bytes
        if (upload.replace != null && !onReplaced(upload, resource)) return false
        withContext(Dispatchers.IO) {
            // a repeated answer names the file as it is now, which can be a newer version of someone else
            if (resource != null && justCreated) seedCaches(upload, resource)
            // first: a page that gets a new actor meanwhile finds the file in one of the two
            if (upload.replace == null) onSent(upload)
            val removed = store.remove(upload.reservationId)
            // changed right before: the new actor is only in this one
            val relinked = removed != null && (removed.revision != upload.revision || removed.addedLinks != upload.addedLinks)
            if (removed != null && relinked && removed.replace == null) onSent(removed)
        }
        return true
    }

    private fun seedCaches(upload: StagedUpload, resource: ResourceModel) {
        // only images the page shows: a large video would push files the user looked at out of the budget
        if (!upload.isImage || upload.size > MAX_PREVIEW_SEED_BYTES) return
        try {
            val file = store.bytesOf(upload)
            if (!file.isFile) return
            keepFile(resource.id, resource.modtime, resource.name, file)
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
