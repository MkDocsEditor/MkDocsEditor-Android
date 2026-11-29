package de.markusressel.mkdocseditor.feature.model.ui

import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import de.markusressel.mkdocseditor.extensions.common.android.launch
import de.markusressel.mkdocseditor.feature.common.data.TransferProgress
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.DownloadResourceUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.ShareFileUseCase
import de.markusressel.mkdocseditor.feature.model.domain.MAX_MODEL_TRIANGLES
import de.markusressel.mkdocseditor.feature.model.domain.StlMesh
import de.markusressel.mkdocseditor.feature.model.domain.StlParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.nio.file.Files
import java.nio.file.Path
import javax.inject.Inject

/**
 * Downloads a 3D model and reads it for [de.markusressel.mkdocseditor.feature.model.ui.compose.ModelPreviewScreen]
 */
@HiltViewModel
internal class ModelPreviewViewModel @Inject constructor(
    private val downloadResourceUseCase: DownloadResourceUseCase,
    private val shareFileUseCase: ShareFileUseCase,
) : ViewModel() {

    private val _uiState = MutableStateFlow(UiState())
    val uiState = _uiState.asStateFlow()

    private var resourceId: String? = null
    private var file: Path? = null

    fun initialize(resourceId: String, name: String) {
        if (this.resourceId == resourceId) return
        this.resourceId = resourceId
        launch {
            val path = try {
                downloadResourceUseCase(resourceId, name) { progress -> _uiState.update { it.copy(progress = progress) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Could not download the model")
                _uiState.update { it.copy(progress = null, failure = Failure.Download) }
                return@launch
            }
            file = path
            val mesh = try {
                withContext(Dispatchers.Default) {
                    StlParser.parse(withContext(Dispatchers.IO) { Files.readAllBytes(path) }, MAX_MODEL_TRIANGLES)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // also an OutOfMemoryError is no reason to end the app, see below
                Timber.w(e, "Could not read the model")
                null
            } catch (e: OutOfMemoryError) {
                Timber.w(e, "The model does not fit into memory")
                null
            }
            _uiState.update { it.copy(progress = null, mesh = mesh, failure = if (mesh == null) Failure.Unreadable else null) }
        }
    }

    fun onUiEvent(event: UiEvent) {
        launch {
            when (event) {
                UiEvent.OpenWithClicked -> file?.let { shareFileUseCase(it) }
                UiEvent.ResetViewClicked -> _uiState.update { it.copy(resetKey = it.resetKey + 1) }
            }
        }
    }

    enum class Failure { Download, Unreadable }

    /**
     * @param progress the download, while it runs
     * @param resetKey shows the whole model again when it changes
     */
    data class UiState(
        val progress: TransferProgress? = null,
        val mesh: StlMesh? = null,
        val failure: Failure? = null,
        val resetKey: Int = 0,
    ) {
        /** the file is here, and another app can open it */
        val canOpenWith: Boolean get() = failure != Failure.Download && progress == null
    }

    sealed interface UiEvent {
        data object OpenWithClicked : UiEvent
        data object ResetViewClicked : UiEvent
    }
}
