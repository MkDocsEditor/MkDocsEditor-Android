package de.markusressel.mkdocseditor.feature.backendconfig.list.ui.compose

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.hilt.getViewModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import de.markusressel.mkdocseditor.feature.auth.onboarding.ui.compose.ConnectServerScreen
import de.markusressel.mkdocseditor.feature.backendconfig.edit.ui.compose.BackendConfigEditScreen
import de.markusressel.mkdocseditor.feature.backendconfig.list.ui.BackendSelectionViewModel
import de.markusressel.mkdocseditor.feature.main.ui.compose.LocalMainScreenOnBack

object BackendConfigSelectionScreen : Screen {
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val onBack = LocalMainScreenOnBack.current

        val viewModel = getViewModel<BackendSelectionViewModel>()
        val uiState by viewModel.uiState.collectAsState()

        LaunchedEffect(viewModel) {
            viewModel.events.collect { event ->
                when (event) {
                    BackendSelectionViewModel.BackendSelectionEvent.CreateBackend -> {
                        // the address is enough, discovery fills in the rest
                        navigator.push(ConnectServerScreen())
                    }

                    is BackendSelectionViewModel.BackendSelectionEvent.EditBackend -> {
                        navigator.push(BackendConfigEditScreen(event.id))
                    }

                }
            }
        }

        // first run: no server yet, so ask for its address right away
        LaunchedEffect(uiState.isLoading, uiState.listItems.isEmpty()) {
            if (!uiState.isLoading && uiState.listItems.isEmpty() && navigator.lastItem == this@BackendConfigSelectionScreen) {
                navigator.replaceAll(ConnectServerScreen(firstRun = true))
            }
        }

        BackendSelectionScreenContent(
            modifier = Modifier.fillMaxSize(),
            uiState = uiState,
            onUiEvent = viewModel::onUiEvent,
            onDevBackendClicked = { navigator.push(ConnectServerScreen(devBackend = true)) },
            // once a server is selected, the list is not in the navigation bar and opens from the profile
            onBackClicked = onBack.takeIf { uiState.listItems.any { it.isSelected } },
        )
    }
}
