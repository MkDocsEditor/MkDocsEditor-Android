package de.markusressel.mkdocseditor.feature.resource.ui.compose

import android.content.ActivityNotFoundException
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.core.screen.ScreenKey
import cafe.adriel.voyager.core.screen.uniqueScreenKey
import cafe.adriel.voyager.hilt.getViewModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.editor.ui.compose.CodeEditorScreen
import de.markusressel.mkdocseditor.feature.main.data.rememberMainNavigationRequests
import de.markusressel.mkdocseditor.feature.main.data.upToFolder
import de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.dialog.ItemDialogs
import de.markusressel.mkdocseditor.feature.main.data.WikiPage
import de.markusressel.mkdocseditor.feature.main.data.rememberWikiPages
import de.markusressel.mkdocseditor.feature.resource.ui.ResourceViewModel
import de.markusressel.mkdocseditor.feature.resource.ui.ResourceViewModel.ResourceEvent
import de.markusressel.mkdocseditor.feature.resource.ui.ResourceViewModel.UiEvent
import de.markusressel.mkdocseditor.feature.uploads.domain.WikiRef
import de.markusressel.mkdocseditor.feature.uploads.ui.compose.UploadsScreen
import timber.log.Timber

/**
 * The page of a file of the wiki, like the one of the web client: preview, facts, what uses it, and what can be done with
 * it
 */
class ResourceScreen(val resourceId: String) : Screen, WikiPage {

    /**
     * the key scopes the view model: the pages of two files, or of the same id in two wikis, are on the stack together.
     * For the same reason this is no data class.
     */
    override val key: ScreenKey = uniqueScreenKey

    override var wiki: WikiRef? = null

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val requests = rememberMainNavigationRequests()
        val viewModel = getViewModel<ResourceViewModel>()
        val uiState by viewModel.uiState.collectAsState()

        val wikiPages = rememberWikiPages()
        LaunchedEffect(viewModel, resourceId) {
            viewModel.initialize(resourceId)
            viewModel.wiki()?.let { wikiPages.assign(this@ResourceScreen, it) }
        }

        val lifecycleOwner = LocalLifecycleOwner.current
        LaunchedEffect(viewModel, lifecycleOwner) {
            // only while visible: nothing needs the socket in the background
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) { viewModel.followTreeChanges() }
        }

        // the contract takes the type with each launch
        val replacementPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) viewModel.onUiEvent(UiEvent.ReplacementChosen(uri))
        }

        LaunchedEffect(viewModel) {
            viewModel.events.collect { event ->
                when (event) {
                    is ResourceEvent.OpenDocument -> navigator.push(CodeEditorScreen(documentId = event.documentId).also { it.wiki = wiki })
                    is ResourceEvent.Toast -> Toast.makeText(context, event.text, Toast.LENGTH_SHORT).show()
                    is ResourceEvent.PickReplacement -> try {
                        replacementPicker.launch(event.mimeType)
                    } catch (e: ActivityNotFoundException) {
                        Timber.w(e, "No app to pick a file with")
                        Toast.makeText(context, R.string.resource_no_app, Toast.LENGTH_SHORT).show()
                    }
                    ResourceEvent.OpenUploads -> navigator.push(UploadsScreen)
                    ResourceEvent.Close -> navigator.pop()
                }
            }
        }

        ResourceScreenContent(
            uiState = uiState,
            onUiEvent = viewModel::onUiEvent,
            // Up: the folder of the file; Back goes to the previous screen
            onBack = { navigator.upToFolder(requests, viewModel.folderOfResource()) },
        )

        ItemDialogs(
            dialogState = uiState.dialog,
            onAction = { _, action -> viewModel.onUiEvent(UiEvent.ActionClicked(action)) },
            onMovePreview = { parentId, name -> viewModel.onUiEvent(UiEvent.MovePreviewRequested(parentId, name)) },
            onMoveBack = { viewModel.onUiEvent(UiEvent.MoveBackClicked) },
            onMoveApply = { viewModel.onUiEvent(UiEvent.MoveApplyClicked) },
            onBacklinkClicked = { viewModel.onUiEvent(UiEvent.DocumentClicked(it)) },
            onDeleteConfirmed = { viewModel.onUiEvent(UiEvent.DeleteConfirmed) },
            onDismissRequest = { viewModel.onUiEvent(UiEvent.DismissDialog) },
        )
    }
}
