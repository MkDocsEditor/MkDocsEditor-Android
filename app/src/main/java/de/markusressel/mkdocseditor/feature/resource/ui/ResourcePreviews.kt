package de.markusressel.mkdocseditor.feature.resource.ui

import de.markusressel.mkdocseditor.feature.common.data.TransferProgress
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.feature.model.domain.MAX_MODEL_BYTES
import de.markusressel.mkdocseditor.feature.model.domain.MAX_MODEL_TRIANGLES
import de.markusressel.mkdocseditor.feature.model.domain.ServerModel
import de.markusressel.mkdocseditor.feature.model.domain.StlParser
import de.markusressel.mkdocseditor.feature.model.domain.isOpenScad
import de.markusressel.mkdocseditor.feature.resource.domain.MAX_SVG_BYTES
import de.markusressel.mkdocseditor.feature.resource.domain.MAX_TEXT_PREVIEW_BYTES
import de.markusressel.mkdocseditor.feature.resource.domain.PreviewKind
import de.markusressel.mkdocseditor.feature.resource.domain.previewKindOf
import de.markusressel.mkdocseditor.feature.resource.domain.textPreviewOf
import de.markusressel.mkdocseditor.feature.resource.domain.version
import de.markusressel.mkdocseditor.feature.resource.ui.ResourceViewModel.Preview
import de.markusressel.mkdocseditor.feature.resource.ui.ResourceViewModel.UiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.nio.file.Files
import java.nio.file.Path

/**
 * Loads the preview of the file on its page, again for each new version. A new version of a 3D model replaces the
 * shown one in the same view: the old model stays until the new one is read, and when that fails, the page keeps it
 * and says so in [UiState.failedUpdate].
 *
 * @param downloadFile downloads the file, telling the progress
 * @param loadServerModel the model the server renders from an OpenSCAD file
 * @param onDownloaded the file is on the device, for the other apps
 */
internal class ResourcePreviews(
    private val state: MutableStateFlow<UiState>,
    private val downloadFile: suspend (ResourceData, (TransferProgress) -> Unit) -> Path,
    private val loadServerModel: suspend (resourceId: String) -> ServerModel,
    private val onDownloaded: (ResourceData, Path) -> Unit,
    private val read: (PreviewKind, Path) -> Preview = ::readPreview,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /** loads the preview of each new version of the file, until cancelled; a newer version stops the older load */
    suspend fun follow(resources: Flow<ResourceData>) {
        resources.map { PreviewRequest(it) }.distinctUntilChanged().collectLatest { load(it.resource) }
    }

    /** a new id or a new version of the file loads its preview again; a rename alone does not */
    private class PreviewRequest(val resource: ResourceData) {
        private val key = resource.id to resource.version()
        override fun equals(other: Any?) = other is PreviewRequest && other.key == key
        override fun hashCode() = key.hashCode()
    }

    private suspend fun load(resource: ResourceData) {
        val kind = previewKindOf(resource.name)
        if (kind == PreviewKind.None) return show(Preview.None, updating = false)
        val updating = kind == PreviewKind.Model && state.value.preview is Preview.Model
        if (isOpenScad(resource.name)) loadServerModel(resource, updating) else loadFile(resource, kind, updating)
    }

    private suspend fun loadFile(resource: ResourceData, kind: PreviewKind, updating: Boolean) {
        if (kind == PreviewKind.Model && resource.filesize > MAX_MODEL_BYTES) return show(Preview.TooLarge, updating)
        if (kind == PreviewKind.Svg && resource.filesize > MAX_SVG_BYTES) return show(Preview.TooLarge, updating)
        if (!updating) show(Preview.Loading, updating = false)
        val path = try {
            downloadFile(resource) { progress -> if (!updating) state.update { it.copy(previewProgress = progress) } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Could not download the file")
            return show(Preview.Failed, updating)
        }
        onDownloaded(resource, path)
        val preview = try {
            withContext(ioDispatcher) { read(kind, path) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Could not read the file")
            Preview.Failed
        } catch (e: OutOfMemoryError) {
            // no reason to end the app
            Timber.w(e, "The file does not fit into memory")
            Preview.Failed
        }
        show(preview, updating)
    }

    /** the server renders an OpenSCAD file; the file itself is only its source */
    private suspend fun loadServerModel(resource: ResourceData, updating: Boolean) {
        if (!updating) show(Preview.Loading, updating = false)
        // without a model the source is text, and still worth a look
        val preview = previewOf(loadServerModel(resource.id)) ?: return loadFile(resource, PreviewKind.Text, updating = false)
        show(preview, updating)
    }

    /** while [updating] a shown model, only a new model replaces it */
    private fun show(preview: Preview, updating: Boolean) = state.update {
        if (updating && preview !is Preview.Model) it.copy(previewProgress = null, failedUpdate = preview)
        else it.copy(preview = preview, previewProgress = null, failedUpdate = null)
    }
}

private fun readPreview(kind: PreviewKind, path: Path): Preview = when (kind) {
    PreviewKind.Image -> Preview.Image(path)
    PreviewKind.Pdf -> Preview.Pdf(path)
    PreviewKind.Svg -> Preview.Svg(Files.readAllBytes(path).toString(Charsets.UTF_8))
    PreviewKind.Text -> Preview.Text(Files.newInputStream(path).use { textPreviewOf(it.readNBytes(MAX_TEXT_PREVIEW_BYTES + 1)) })
    PreviewKind.Model -> Preview.Model(StlParser.parse(Files.readAllBytes(path), MAX_MODEL_TRIANGLES))
    PreviewKind.None -> Preview.None
}

/** the preview of a model the server rendered; null when it renders none, and the page shows the source instead */
internal fun previewOf(model: ServerModel): Preview? = when (model) {
    is ServerModel.Loaded -> Preview.Model(model.mesh)
    is ServerModel.RenderFailed -> Preview.RenderFailed(model.message)
    ServerModel.Unavailable -> null
    ServerModel.TooLarge -> Preview.TooLarge
    ServerModel.Failed -> Preview.Failed
}
