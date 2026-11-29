package de.markusressel.mkdocseditor.feature.model.ui.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CenterFocusStrong
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.hilt.getViewModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.common.ui.compose.TabContentScaffold
import de.markusressel.mkdocseditor.feature.common.ui.compose.TransferProgressBar
import de.markusressel.mkdocseditor.feature.common.ui.compose.topbar.MkDocsEditorTopAppBar
import de.markusressel.mkdocseditor.feature.model.domain.dimensionsOf
import de.markusressel.mkdocseditor.feature.model.domain.formatCount
import de.markusressel.mkdocseditor.feature.model.ui.ModelPreviewViewModel
import de.markusressel.mkdocseditor.feature.model.ui.ModelPreviewViewModel.Failure
import de.markusressel.mkdocseditor.feature.model.ui.ModelPreviewViewModel.UiEvent
import de.markusressel.mkdocseditor.feature.model.ui.ModelPreviewViewModel.UiState

/**
 * Shows a 3D model (STL) of the wiki, see [ModelViewer]. Other apps can still open the file.
 */
data class ModelPreviewScreen(val resourceId: String, val name: String) : Screen {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val viewModel = getViewModel<ModelPreviewViewModel>()
        val uiState by viewModel.uiState.collectAsState()

        LaunchedEffect(viewModel, resourceId) { viewModel.initialize(resourceId, name) }

        ModelPreviewScreenContent(
            name = name,
            uiState = uiState,
            onUiEvent = viewModel::onUiEvent,
            onBack = { navigator.pop() },
        )
    }
}

@Composable
internal fun ModelPreviewScreenContent(name: String, uiState: UiState, onUiEvent: (UiEvent) -> Unit, onBack: () -> Unit) {
    TabContentScaffold(
        topBar = { MkDocsEditorTopAppBar(title = name, canGoBack = true, onBackClicked = onBack) },
    ) { paddingValues ->
        Column(modifier = Modifier.fillMaxSize().padding(paddingValues)) {
            uiState.progress?.let { TransferProgressBar(progress = it, onCancel = null) }
            val mesh = uiState.mesh
            if (mesh != null) {
                Text(
                    text = stringResource(R.string.model_dimensions, dimensionsOf(mesh.bounds), formatCount(mesh.triangleCount)),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
                ModelViewer(mesh = mesh, resetKey = uiState.resetKey, modifier = Modifier.weight(1f).fillMaxWidth())
                Text(
                    text = stringResource(R.string.model_gestures),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (uiState.progress == null && uiState.failure == null) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            uiState.failure?.let { failure ->
                Text(
                    text = stringResource(if (failure == Failure.Download) R.string.model_download_failed else R.string.model_unreadable),
                    modifier = Modifier.padding(16.dp),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, androidx.compose.ui.Alignment.End),
            ) {
                if (mesh != null) {
                    OutlinedButton(onClick = { onUiEvent(UiEvent.ResetViewClicked) }) {
                        Icon(Icons.Outlined.CenterFocusStrong, contentDescription = null)
                        Text(stringResource(R.string.model_reset_view), modifier = Modifier.padding(start = 8.dp))
                    }
                }
                if (uiState.canOpenWith) {
                    OutlinedButton(onClick = { onUiEvent(UiEvent.OpenWithClicked) }) {
                        Icon(Icons.Outlined.OpenInNew, contentDescription = null)
                        Text(stringResource(R.string.model_open_with), modifier = Modifier.padding(start = 8.dp))
                    }
                }
            }
        }
    }
}
