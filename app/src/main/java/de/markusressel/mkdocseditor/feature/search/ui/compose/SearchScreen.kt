package de.markusressel.mkdocseditor.feature.search.ui.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.hilt.getViewModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import de.markusressel.mkdocseditor.feature.editor.ui.compose.CodeEditorScreen
import de.markusressel.mkdocseditor.feature.resource.ui.compose.ResourceScreen
import de.markusressel.mkdocseditor.feature.search.ui.SearchViewModel

object SearchScreen : Screen {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val viewModel = getViewModel<SearchViewModel>()
        val uiState by viewModel.uiState.collectAsState()

        LaunchedEffect(Unit) {
            viewModel.events.collect { event ->
                when (event) {
                    is SearchViewModel.UiAction.NavigateBack -> {
                        navigator.pop()
                    }

                    is SearchViewModel.UiAction.OpenDocument -> {
                        navigator.replace(CodeEditorScreen(documentId = event.documentId))
                    }

                    is SearchViewModel.UiAction.OpenResource -> {
                        navigator.replace(ResourceScreen(event.resourceId))
                    }
                }
            }
        }

        SearchScreenContent(
            uiState = uiState,
            onUiEvent = viewModel::onUiEvent,
        )
    }
}