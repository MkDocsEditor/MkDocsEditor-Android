package de.markusressel.mkdocseditor.feature.model.domain

import de.markusressel.mkdocsrestclient.IMkDocsRestClient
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

    data object Failed : ServerModel
}

/**
 * Loads a 3D model the server renders, an OpenSCAD file, as STL from `/resource/{id}/model/`
 */
internal class LoadServerModelUseCase @Inject constructor(
    private val restClient: IMkDocsRestClient,
) {
    suspend operator fun invoke(resourceId: String): ServerModel = restClient.getResourceModel(resourceId).fold(
        success = { bytes ->
            withContext(Dispatchers.IO) {
                try {
                    ServerModel.Loaded(StlParser.parse(bytes, MAX_MODEL_TRIANGLES))
                } catch (e: Exception) {
                    Timber.w(e, "Could not read the model of the server")
                    ServerModel.Failed
                }
            }
        },
        failure = { error ->
            if (error.response.statusCode == 404) return@fold ServerModel.Unavailable
            error.modelRenderError()?.let { ServerModel.RenderFailed(it) } ?: run {
                Timber.w(error, "Could not load the model")
                ServerModel.Failed
            }
        },
    )
}
