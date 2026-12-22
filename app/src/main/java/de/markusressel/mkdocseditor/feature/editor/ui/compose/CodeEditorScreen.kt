package de.markusressel.mkdocseditor.feature.editor.ui.compose

import de.markusressel.mkdocseditor.feature.resource.ui.compose.ResourceScreen
import de.markusressel.mkdocseditor.feature.editor.domain.ChangeLocation
import de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.dialog.ItemDialogs
import android.content.Intent
import de.markusressel.mkdocseditor.feature.print.ui.printPage
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.luminance
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import dagger.hilt.android.EntryPointAccessors
import de.markusressel.mkdocseditor.feature.main.data.MainNavigationRequests
import de.markusressel.mkdocseditor.feature.main.data.upToFolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.core.screen.ScreenKey
import cafe.adriel.voyager.core.screen.uniqueScreenKey
import cafe.adriel.voyager.hilt.getViewModel
import de.markusressel.mkdocseditor.feature.uploads.ui.RejectedUploadsViewModel
import de.markusressel.mkdocseditor.feature.uploads.ui.compose.RejectedUploadNotice
import cafe.adriel.voyager.navigator.LocalNavigator
import de.markusressel.mkdocseditor.feature.auth.login.ui.compose.LoginScreen
import cafe.adriel.voyager.navigator.currentOrThrow
import de.markusressel.mkdocseditor.feature.editor.ui.CodeEditorViewModel
import de.markusressel.mkdocseditor.feature.editor.ui.compose.picker.LinkPickerDialog
import de.markusressel.mkdocseditor.feature.editor.ui.compose.picker.PageReferencesDialog
import de.markusressel.mkdocseditor.feature.editor.ui.compose.picker.ResourcePickerDialog
import androidx.compose.ui.res.stringResource
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.qr.domain.QrLink
import de.markusressel.mkdocseditor.feature.history.ui.compose.ChangesSinceSeenSheet
import de.markusressel.mkdocseditor.feature.history.ui.compose.LineAuthorSheet
import de.markusressel.mkdocseditor.feature.history.ui.compose.HistoryScreen
import de.markusressel.mkdocseditor.feature.main.data.WikiPage
import de.markusressel.mkdocseditor.feature.main.data.rememberWikiPages
import de.markusressel.mkdocseditor.feature.qr.ui.compose.PageQrCodesDialog
import de.markusressel.mkdocseditor.feature.uploads.domain.WikiRef
import de.markusressel.mkdocseditor.feature.uploads.ui.compose.UploadsScreen

/**
 * Not a data class, like the page of a file: two editors with the same id are two screens, as wikis share ids and a page
 * can be open twice. The navigator would go on showing the first one.
 */
internal class CodeEditorScreen(
    val documentId: String,
    /** opened through a join link, see [CodeEditorViewModel.onOpenedByJoinLink] */
    private val joinLink: Boolean = false,
    /** the account of the one who sent the join link */
    private val joinFrom: String? = null,
    /** the client instance of the sender to follow */
    private val joinInstance: String? = null,
    /** opened at a change, from the feed or a notification, see [CodeEditorViewModel.onOpenedAtChange] */
    val change: ChangeLocation? = null,
    /** the user has just created the document, see [CodeEditorViewModel.onOpenedNew] */
    private val created: Boolean = false,
) : Screen, WikiPage {

    /**
     * Each editor on the stack needs its own key: links in the preview open other documents
     * on top, and the key scopes the view model
     */
    override val key: ScreenKey = uniqueScreenKey

    override var wiki: WikiRef? = null

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current
        // the print asks about missing images in a dialog of the app theme
        val darkTheme by rememberUpdatedState(MaterialTheme.colorScheme.background.luminance() < 0.5f)

        val viewModel = getViewModel<CodeEditorViewModel>()
        val uiState by viewModel.uiState.collectAsState()

        BackHandler(
            enabled = true,
            onBack = { navigator.pop() },
        )

        LaunchedEffect(documentId) {
            viewModel.setCurrentDocumentId(documentId)
            if (joinLink) viewModel.onOpenedByJoinLink(joinFrom, joinInstance)
            viewModel.onOpenedAtChange(change)
            if (created) viewModel.onOpenedNew()
        }

        // a later join link for this document comes to this editor, see OpenJoinedDocument
        val editorJoins = remember(context) {
            EntryPointAccessors.fromApplication(context.applicationContext, MainNavigationRequests.Accessor::class.java).editorJoins()
        }
        val join by editorJoins.request.collectAsState()
        LaunchedEffect(join) {
            join?.takeIf { it.screenKey == key }?.let {
                editorJoins.taken(it)
                viewModel.onJoinLinkOpened(it.from, it.instance)
            }
        }

        // a later notification for this document comes to this editor, see OpenRequestedDocument
        val navigationRequests = remember(context) {
            EntryPointAccessors.fromApplication(context.applicationContext, MainNavigationRequests.Accessor::class.java).mainNavigationRequests()
        }
        val change by navigationRequests.editorChange.collectAsState()
        LaunchedEffect(change) {
            change?.takeIf { it.screenKey == key }?.let {
                navigationRequests.changeTaken(it)
                viewModel.onChangeOpened(it.change)
            }
        }

        val wikiPages = rememberWikiPages()
        LaunchedEffect(viewModel) { viewModel.onShown(key)?.let { wikiPages.assign(this@CodeEditorScreen, it) } }

        LaunchedEffect(viewModel) {
            viewModel.navigationEvents.collect { request ->
                when (request) {
                    is CodeEditorViewModel.NavigationRequest.Login ->
                        navigator.push(LoginScreen(backendId = request.backendId))

                    is CodeEditorViewModel.NavigationRequest.OpenDocument ->
                        navigator.push(CodeEditorScreen(documentId = request.documentId).also { it.wiki = wiki })

                    is CodeEditorViewModel.NavigationRequest.OpenResource ->
                        navigator.push(ResourceScreen(request.resourceId).also { it.wiki = wiki })

                    is CodeEditorViewModel.NavigationRequest.OpenHistory ->
                        navigator.push(
                            HistoryScreen(
                                wiki = request.wiki,
                                documentId = request.documentId,
                                canRestore = request.canRestore,
                                canRevert = request.canRevert,
                                canRestoreSection = request.canRestoreSection,
                                canCheckRevert = request.canCheckRevert,
                            )
                        )

                    is CodeEditorViewModel.NavigationRequest.OpenUploads -> navigator.push(UploadsScreen)

                    is CodeEditorViewModel.NavigationRequest.Close -> navigator.pop()

                    is CodeEditorViewModel.NavigationRequest.ShowFolder -> navigator.upToFolder(navigationRequests, request.sectionId)

                    is CodeEditorViewModel.NavigationRequest.ShareLink -> {
                        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, request.link)
                        context.startActivity(Intent.createChooser(intent, null))
                    }

                    is CodeEditorViewModel.NavigationRequest.Print -> printPage(context, request.page, darkTheme)
                }
            }
        }

        // persist the local copy when the app goes to the background, and sync right away when it comes back
        val lifecycleOwner = LocalLifecycleOwner.current
        DisposableEffect(lifecycleOwner) {
            // the observer gets ON_START when it is added too, while the editor connects already
            var stopped = false
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_STOP -> {
                        stopped = true
                        viewModel.onStop()
                    }
                    Lifecycle.Event.ON_START -> {
                        if (stopped) viewModel.onRestart()
                        // someone may have changed who sees this page meanwhile
                        viewModel.refreshFeedAudiences()
                    }
                    else -> Unit
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }

        LaunchedEffect(viewModel, lifecycleOwner) {
            // only while visible: nothing needs the socket in the background
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) { viewModel.followTreeChanges() }
        }

        val rejectedUploads = getViewModel<RejectedUploadsViewModel>()
        val rejected by rejectedUploads.rejected.collectAsState()
        CodeEditorScreenContent(
            notices = { RejectedUploadNotice(rejected, rejectedUploads::retry, rejectedUploads::discard) },
            modifier = Modifier,
            uiState = uiState,
            editorState = viewModel.editorState,
            remotePeers = viewModel.editorPeers,
            authorRuns = viewModel.editorAuthorRuns,
            authorColors = viewModel::editorAuthorColors,
            onUiEvent = viewModel::onUiEvent,
            previewResourceLoader = viewModel.previewResourceLoader,
            onViewMoved = viewModel::onViewMoved,
            onRevealAllowed = viewModel::onRevealAllowed,
            onEditorLayout = viewModel::onEditorLayout,
            agentReveals = viewModel.agentReveals,
        )

        ItemDialogs(
            dialogState = uiState.itemDialog,
            onAction = { item, action -> viewModel.onUiEvent(CodeEditorViewModel.UiEvent.ItemActionClicked(item, action)) },
            onMovePreview = { parentId, name ->
                viewModel.onUiEvent(CodeEditorViewModel.UiEvent.ItemMovePreviewRequested(parentId, name))
            },
            onMoveBack = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.ItemMoveBackClicked) },
            onMoveApply = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.ItemMoveApplyClicked) },
            onBacklinkClicked = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.ItemBacklinkClicked(it)) },
            onDeleteConfirmed = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.ItemDeleteConfirmed) },
            onDismissRequest = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.ItemDialogDismissed) },
            onPinChanged = { scope, pinned -> viewModel.onUiEvent(CodeEditorViewModel.UiEvent.ItemPinChanged(scope, pinned)) },
            onAudienceChosen = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.ItemAudienceChosen(it)) },
            onAudiencePeopleChosen = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.ItemAudiencePeopleChosen) },
        )

        val tree by viewModel.pickerTree.collectAsState()
        val documentId = uiState.documentId
        when (val dialogState = uiState.currentDialogState) {
            is CodeEditorViewModel.DialogState.LinkPicker -> if (tree != null && documentId != null) {
                LinkPickerDialog(
                    tree = tree!!,
                    documentId = documentId,
                    documentText = dialogState.documentText,
                    selection = dialogState.selection,
                    textLoader = viewModel.documentTextLoader,
                    thumbnailLoader = viewModel.thumbnailLoader,
                    onInsert = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.InsertMarkdown(it)) },
                    onDismiss = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.DismissDialog) },
                )
            }

            is CodeEditorViewModel.DialogState.ResourcePicker -> if (tree != null && documentId != null) {
                ResourcePickerDialog(
                    tree = tree!!,
                    documentId = documentId,
                    selection = dialogState.selection,
                    imagesOnly = dialogState.imagesOnly,
                    startTab = dialogState.startTab,
                    onTabChange = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.ResourcePickerTabChanged(it)) },
                    uploading = uiState.uploading,
                    uploadProgress = uiState.uploadProgress,
                    onCancelUpload = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.CancelUploadClicked) },
                    thumbnailLoader = viewModel.thumbnailLoader,
                    photoUriFactory = viewModel.photoUriFactory,
                    imageMaxWidth = viewModel.imageMaxWidth.collectAsState().value,
                    onImageMaxWidthChange = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.ImageSizeChanged(it)) },
                    imageWidthLoader = viewModel.imageWidthLoader,
                    onInsert = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.InsertMarkdown(it)) },
                    onUpload = { sectionId, uris, altText ->
                        viewModel.onUiEvent(CodeEditorViewModel.UiEvent.UploadFiles(sectionId, uris, altText))
                    },
                    onDismiss = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.DismissDialog) },
                )
            }

            // in the content, which knows whether a split is open
            is CodeEditorViewModel.DialogState.ViewSettings -> Unit

            is CodeEditorViewModel.DialogState.ChangesSinceSeen -> ChangesSinceSeenSheet(
                changes = dialogState.changes,
                onHunkClicked = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.ChangeHunkClicked(it)) },
                onDismiss = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.DismissDialog) },
            )

            is CodeEditorViewModel.DialogState.LineAuthor -> LineAuthorSheet(
                block = dialogState.block,
                onOpenHistory = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.LineAuthorHistoryClicked) }
                    .takeIf { uiState.historyAvailable },
                onDismiss = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.DismissDialog) },
            )

            is CodeEditorViewModel.DialogState.KeptTexts -> KeptTextsSheet(
                texts = dialogState.texts,
                onCopy = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.CopyKeptTextClicked(it)) },
                onShare = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.ShareKeptTextsClicked) },
                onDismiss = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.DismissDialog) },
            )

            is CodeEditorViewModel.DialogState.DiscardKeptTexts -> DiscardKeptTextsDialog(
                count = dialogState.texts.size,
                onConfirm = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.DiscardKeptTextConfirmed(dialogState.texts)) },
                onDismiss = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.DismissDialog) },
            )

            is CodeEditorViewModel.DialogState.PageReferencesPanel -> if (tree != null && documentId != null) {
                PageReferencesDialog(
                    tree = tree!!,
                    documentId = documentId,
                    state = dialogState.data,
                    thumbnailLoader = viewModel.thumbnailLoader,
                    onInsert = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.InsertMarkdownAfterSelection(it)) },
                    onJump = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.ReferenceClicked(it)) },
                    onFix = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.ReferenceFixClicked(it)) },
                    onOpenDocument = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.OpenDocumentClicked(it)) },
                    onUpload = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.PanelUploadClicked) },
                    onDismiss = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.DismissDialog) },
                )
            }

            is CodeEditorViewModel.DialogState.QrCodes -> {
                val clientUrl = stringResource(R.string.auth_web_client_url)
                PageQrCodesDialog(
                    state = dialogState,
                    readOnly = !uiState.canEdit,
                    stickerUrl = { QrLink.build(clientUrl, it) },
                    onKeyChanged = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.QrKeyChanged(it)) },
                    onLabelChanged = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.QrLabelChanged(it)) },
                    onAdd = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.QrAddClicked) },
                    onRemove = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.QrRemoveClicked(it)) },
                    onDismiss = { viewModel.onUiEvent(CodeEditorViewModel.UiEvent.DismissDialog) },
                )
            }

            null -> {}
        }
    }
}
