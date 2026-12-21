package de.markusressel.mkdocseditor.feature.model.domain

import com.github.kittinunf.fuel.core.FuelError
import de.markusressel.mkdocseditor.feature.model.data.ModelFiles
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocsrestclient.CachedDownload
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.ResponseTooLargeException
import de.markusressel.mkdocsrestclient.resource.modelRenderError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/** what the server made of a model file */
internal sealed interface ServerModel {
    data class Loaded(val mesh: StlMesh) : ServerModel

    /** OpenSCAD could not render the file; [message] is its output */
    data class RenderFailed(val message: String) : ServerModel

    /** the server does not render this file: OpenSCAD is off or missing there, or the server is older */
    data object Unavailable : ServerModel

    /** the model is larger than [MAX_MODEL_BYTES] */
    data object TooLarge : ServerModel

    data object Failed : ServerModel
}

/**
 * Loads a 3D model the server renders, an OpenSCAD file, as STL from `/resource/{id}/model/`. The last models are kept
 * on disk with their ETag, so opening one again only asks the server whether it changed.
 */
internal class LoadServerModelUseCase(
    /** the selected wiki now: its key in [files] and its client, always together */
    private val wiki: suspend () -> Pair<String, IMkDocsRestClient>?,
    private val files: ModelFiles,
) {
    @Inject
    constructor(wikis: BoundWikis, files: ModelFiles) : this({ wikis.current()?.let { it.key to it.client } }, files)

    suspend operator fun invoke(resourceId: String): ServerModel {
        val (wiki, client) = wiki() ?: return ServerModel.Failed
        // only the ETag: the stored model is read when the server says it is current, not while a new one downloads
        val stored = withContext(Dispatchers.IO) { files.etag(wiki, resourceId) }?.let { CachedDownload(ByteArray(0), it) }
        return client.getResourceModel(resourceId, MAX_MODEL_BYTES, stored).fold(
            success = { model ->
                if (model === stored) return@fold readStored(wiki, resourceId)
                withContext(Dispatchers.IO) { files.write(wiki, resourceId, model.bytes, model.etag) }
                parse(model.bytes)
            },
            failure = { error ->
                // offline the last render is better than none
                if (error.response.statusCode == -1 && stored != null && error.exception !is ResponseTooLargeException) {
                    return@fold readStored(wiki, resourceId)
                }
                withContext(Dispatchers.IO) { files.remove(wiki, resourceId) }
                failure(error)
            },
        )
    }

    private suspend fun readStored(wiki: String, resourceId: String): ServerModel =
        withContext(Dispatchers.IO) { files.read(wiki, resourceId) }?.let { parse(it) } ?: ServerModel.Failed

    private fun failure(error: FuelError): ServerModel {
        if (error.exception is ResponseTooLargeException) return ServerModel.TooLarge
        if (error.response.statusCode == 404) return ServerModel.Unavailable
        error.modelRenderError()?.let { return ServerModel.RenderFailed(it) }
        Timber.w(error, "Could not load the model")
        return ServerModel.Failed
    }

    private suspend fun parse(bytes: ByteArray): ServerModel = withContext(Dispatchers.IO) {
        try {
            ServerModel.Loaded(StlParser.parse(bytes, MAX_MODEL_TRIANGLES))
        } catch (e: Exception) {
            Timber.w(e, "Could not read the model of the server")
            ServerModel.Failed
        }
    }
}
