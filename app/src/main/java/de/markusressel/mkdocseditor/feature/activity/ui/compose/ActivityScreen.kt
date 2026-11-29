package de.markusressel.mkdocseditor.feature.activity.ui.compose

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.hilt.getViewModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import de.markusressel.mkdocseditor.feature.activity.ui.ActivityViewModel
import de.markusressel.mkdocseditor.feature.activity.ui.ActivityViewModel.ActivityEvent
import de.markusressel.mkdocseditor.feature.editor.ui.compose.CodeEditorScreen

/** all changes of the wiki, opened from the dashboard */
internal object ActivityScreen : Screen {

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val viewModel = getViewModel<ActivityViewModel>()
        val uiState by viewModel.uiState.collectAsState()

        LaunchedEffect(viewModel) {
            viewModel.events.collect { event ->
                when (event) {
                    is ActivityEvent.OpenDocument -> navigator.push(CodeEditorScreen(documentId = event.documentId, change = event.change))
                    is ActivityEvent.Toast -> Toast.makeText(context, event.text, Toast.LENGTH_SHORT).show()
                    ActivityEvent.Close -> navigator.pop()
                }
            }
        }

        ActivityScreenContent(uiState = uiState, onUiEvent = viewModel::onUiEvent, onBack = { navigator.pop() })
    }
}
