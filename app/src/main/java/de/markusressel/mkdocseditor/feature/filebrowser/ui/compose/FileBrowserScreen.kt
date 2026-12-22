package de.markusressel.mkdocseditor.feature.filebrowser.ui.compose

import de.markusressel.mkdocseditor.feature.uploads.ui.compose.UploadsScreen
import android.widget.Toast
import de.markusressel.mkdocseditor.feature.print.ui.FolderPrintDialog
import de.markusressel.mkdocseditor.feature.print.ui.printFolder
import de.markusressel.mkdocseditor.feature.print.ui.printPage
import androidx.compose.runtime.Composable
import de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.dialog.LocalItemActionsDialog
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.luminance
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import de.markusressel.mkdocseditor.feature.resource.ui.compose.ResourceScreen
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.hilt.getViewModel
import de.markusressel.mkdocseditor.feature.uploads.ui.RejectedUploadsViewModel
import de.markusressel.mkdocseditor.feature.uploads.ui.compose.RejectedUploadNotice
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import de.markusressel.mkdocseditor.feature.auth.account.ui.compose.AccountScreen
import de.markusressel.mkdocseditor.feature.auth.login.ui.compose.LoginScreen
import de.markusressel.mkdocseditor.feature.editor.ui.compose.CodeEditorScreen
import de.markusressel.mkdocseditor.feature.filebrowser.ui.DialogState
import de.markusressel.mkdocseditor.feature.filebrowser.ui.FileBrowserEvent
import de.markusressel.mkdocseditor.feature.filebrowser.ui.FileBrowserViewModel
import de.markusressel.mkdocseditor.feature.filebrowser.ui.UiEvent
import de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.dialog.CreateItemDialog
import de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.dialog.ItemDialogs
import de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.dialog.text
import de.markusressel.mkdocseditor.feature.filepicker.ui.compose.FilePickerScreen
import de.markusressel.mkdocseditor.feature.search.ui.compose.SearchScreen
import kotlinx.coroutines.flow.collectLatest

object FileBrowserScreen : Screen {
    @Composable
    override fun Content() {
        val context = LocalContext.current
        // the print asks about missing images in a dialog of the app theme
        val darkTheme by rememberUpdatedState(MaterialTheme.colorScheme.background.luminance() < 0.5f)
        val navigator = LocalNavigator.currentOrThrow

        val viewModel = getViewModel<FileBrowserViewModel>()
        val uiState by viewModel.uiState.collectAsState()

        val lifecycleOwner = LocalLifecycleOwner.current
        LaunchedEffect(lifecycleOwner) {
            // only while visible: nothing needs the socket in the background
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) { viewModel.followTreeChanges() }
        }

        // Runs only on initial composition
        LaunchedEffect(Unit) {
            viewModel.events.collectLatest { event ->
                when (event) {
                    is FileBrowserEvent.OpenSearch -> {
                        navigator.push(SearchScreen)
                    }

                    is FileBrowserEvent.OpenUploads -> navigator.push(UploadsScreen)

                    is FileBrowserEvent.OpenDocumentEditor -> {
                        navigator.push(CodeEditorScreen(documentId = event.documentId, created = event.created))
                    }

                    is FileBrowserEvent.OpenResource -> {
                        navigator.push(ResourceScreen(event.resourceId))
                    }

                    is FileBrowserEvent.OpenAccount -> {
                        navigator.push(AccountScreen(backendId = event.backendId, showServers = true))
                    }

                    is FileBrowserEvent.OpenLogin -> {
                        navigator.push(LoginScreen(backendId = event.backendId))
                    }

                    is FileBrowserEvent.OpenResourceSelection -> {
                        navigator.push(FilePickerScreen())
                    }

                    is FileBrowserEvent.Print -> printPage(context, event.page, darkTheme)

                    is FileBrowserEvent.PrintFolder -> printFolder(context, event.sectionId, event.title)

                    is FileBrowserEvent.Toast -> {
                        Toast.makeText(context, event.message.text(context), Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        val rejectedUploads = getViewModel<RejectedUploadsViewModel>()
        val rejected by rejectedUploads.rejected.collectAsState()
        FileBrowserScreenContent(
            uiState = uiState,
            onUiEvent = viewModel::onUiEvent,
            notices = { RejectedUploadNotice(rejected, rejectedUploads::retry, rejectedUploads::discard) },
        )

        FolderPrintDialog()

        when (val dialogState = uiState.currentDialogState) {
            is DialogState.CreateItem -> {
                CreateItemDialog(
                    kind = dialogState.kind,
                    folder = uiState.folderContent,
                    onCreateClicked = { name ->
                        viewModel.onUiEvent(UiEvent.CreateItemConfirmed(dialogState, name))
                    },
                    onDismissRequest = { viewModel.onUiEvent(UiEvent.DismissDialog) },
                )
            }

            is DialogState.LocalItemActions -> {
                val item = dialogState.item
                val local = uiState.localItems[item.id]
                // the server has it by now
                if (local == null) LaunchedEffect(item.id) { viewModel.onUiEvent(UiEvent.DismissDialog) }
                else LocalItemActionsDialog(
                    item = item,
                    state = local.state,
                    contents = uiState.localItems.values.count { it.path.startsWith(local.path + "/") },
                    onRetry = { viewModel.onUiEvent(UiEvent.RetryLocalItemClicked(item.id)) },
                    onShare = { viewModel.onUiEvent(UiEvent.ShareLocalItemClicked(item)) },
                    onDiscard = { viewModel.onUiEvent(UiEvent.DiscardLocalItemConfirmed(item.id)) },
                    onDismissRequest = { viewModel.onUiEvent(UiEvent.DismissDialog) },
                )
            }

            else -> ItemDialogs(
                dialogState = dialogState,
                onAction = { item, action -> viewModel.onUiEvent(UiEvent.ItemActionClicked(item, action)) },
                onMovePreview = { parentId, name -> viewModel.onUiEvent(UiEvent.MovePreviewRequested(parentId, name)) },
                onMoveBack = { viewModel.onUiEvent(UiEvent.MoveBackClicked) },
                onMoveApply = { viewModel.onUiEvent(UiEvent.MoveApplyClicked) },
                onBacklinkClicked = { viewModel.onUiEvent(UiEvent.BacklinkClicked(it)) },
                onDeleteConfirmed = { viewModel.onUiEvent(UiEvent.DeleteConfirmed) },
                onDismissRequest = { viewModel.onUiEvent(UiEvent.DismissDialog) },
                onPinChanged = { scope, pinned -> viewModel.onUiEvent(UiEvent.PinChanged(scope, pinned)) },
                onAudienceChosen = { viewModel.onUiEvent(UiEvent.AudienceChosen(it)) },
                onAudiencePeopleChosen = { viewModel.onUiEvent(UiEvent.AudiencePeopleChosen) },
            )
        }
    }


}
