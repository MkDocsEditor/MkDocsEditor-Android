package de.markusressel.mkdocseditor.feature.model.domain

import com.github.kittinunf.fuel.core.FuelError
import de.markusressel.mkdocseditor.feature.model.data.ModelCache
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
 * with their ETag, so opening one again only asks the server whether it changed.
 */
internal class LoadServerModelUseCase @Inject constructor(
    private val restClient: IMkDocsRestClient,
    private val cache: ModelCache,
) {
    suspend operator fun invoke(resourceId: String): ServerModel {
        val cached = cache.models[resourceId]
        return restClient.getResourceModel(resourceId, MAX_MODEL_BYTES, cached).fold(
            success = { model ->
                cache.models[resourceId] = model
                parse(model.bytes)
            },
            failure = { error ->
                // offline the last render is better than none
                if (error.response.statusCode == -1 && cached != null && error.exception !is ResponseTooLargeException) {
                    return@fold parse(cached.bytes)
                }
                cache.models.remove(resourceId)
                failure(error)
            },
        )
    }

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
