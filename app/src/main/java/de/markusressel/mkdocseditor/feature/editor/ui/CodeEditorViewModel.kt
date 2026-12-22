package de.markusressel.mkdocseditor.feature.editor.ui

import kotlinx.coroutines.flow.conflate
import de.markusressel.mkdocsrestclient.sync.events.ServerEvent
import de.markusressel.mkdocseditor.feature.dashboard.domain.pageBarAudience
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.ServerEvents
import de.markusressel.kodeeditor.library.compose.layout.KodeEditorLayout
import de.markusressel.kodeeditor.library.compose.reveal.KodeEditorReveal
import de.markusressel.mkdocseditor.feature.print.domain.PrintPage
import de.markusressel.mkdocseditor.feature.print.domain.PrintPageUseCase
import de.markusressel.mkdocseditor.feature.print.ui.PagePrinter
import de.markusressel.mkdocseditor.feature.editor.domain.placeIn
import de.markusressel.mkdocseditor.feature.editor.domain.captureView
import de.markusressel.mkdocseditor.data.persistence.SavedDocumentView
import de.markusressel.mkdocseditor.auth.api.ServerFeature
import de.markusressel.mkdocseditor.feature.common.data.ServerFeatures
import de.markusressel.mkdocseditor.feature.history.domain.LineAuthorUseCase
import de.markusressel.mkdocseditor.feature.history.domain.SeenChangesUseCase
import de.markusressel.mkdocseditor.feature.history.domain.changeLocation
import de.markusressel.mkdocsrestclient.history.BlameBlockModel
import de.markusressel.mkdocsrestclient.history.DiffHunkModel
import de.markusressel.mkdocsrestclient.history.DocumentChangesModel
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.transformWhile
import de.markusressel.mkdocseditor.feature.editor.domain.ChangeLocation
import de.markusressel.mkdocseditor.feature.editor.domain.newDocumentCursor
import de.markusressel.mkdocsrestclient.dashboard.PinScope
import de.markusressel.mkdocseditor.feature.dashboard.domain.PinActions
import de.markusressel.mkdocseditor.feature.common.ui.userMessage
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.DeleteItemUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.GetBacklinksUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.LoadWikiTreeUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.MoveItemUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.ui.AudienceChoice
import de.markusressel.mkdocseditor.feature.filebrowser.ui.DialogSlot
import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedAudience
import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedAudienceActions
import de.markusressel.mkdocseditor.feature.dashboard.domain.audienceOfItem
import de.markusressel.mkdocsrestclient.dashboard.FeedAuthorModel
import de.markusressel.mkdocseditor.feature.filebrowser.ui.ItemAction
import de.markusressel.mkdocseditor.feature.filebrowser.ui.ItemActions
import de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.dialog.text
import de.markusressel.mkdocseditor.feature.filebrowser.ui.DialogState as FileBrowserDialogState
import de.markusressel.mkdocseditor.feature.editor.domain.AuthorRuns
import de.markusressel.mkdocseditor.feature.editor.domain.ChangeTarget
import de.markusressel.mkdocseditor.feature.editor.domain.GetAuthorshipUseCase
import de.markusressel.mkdocseditor.feature.editor.domain.PageInserter
import de.markusressel.mkdocseditor.feature.editor.domain.PageInsertion
import de.markusressel.mkdocseditor.feature.editor.domain.PageMeta
import de.markusressel.mkdocseditor.feature.editor.domain.editorTitle
import de.markusressel.mkdocseditor.feature.editor.data.ScrollSyncSetting
import de.markusressel.mkdocseditor.feature.editor.ui.compose.AuthorHighlightMode
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.drop
import de.markusressel.mkdocseditor.feature.editor.data.EditorModeMemory
import de.markusressel.mkdocseditor.feature.editor.ui.compose.EditorSettings
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import de.markusressel.mkdocseditor.feature.editor.domain.TextPositions
import de.markusressel.mkdocseditor.feature.editor.ui.compose.DEFAULT_SPLIT_RATIO
import de.markusressel.mkdocseditor.feature.editor.ui.compose.MAX_SPLIT_RATIO
import de.markusressel.mkdocseditor.feature.editor.ui.compose.MIN_SPLIT_RATIO
import de.markusressel.mkdocseditor.feature.editor.ui.compose.SplitMode
import de.markusressel.mkdocseditor.feature.editor.ui.compose.picker.PageReferences
import de.markusressel.mkdocsrestclient.reference.ReferenceModel
import androidx.compose.runtime.State
import de.markusressel.kodeeditor.library.compose.state.KodeEditorState
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.ajalt.timberkt.Timber
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import de.markusressel.mkdocseditor.feature.editor.domain.localViewport
import kotlinx.coroutines.CancellationException
import com.mikepenz.iconics.typeface.library.materialdesigniconic.MaterialDesignIconic
import dagger.hilt.android.lifecycle.HiltViewModel
import de.markusressel.mkdocseditor.R
import java.io.IOException
import de.markusressel.mkdocseditor.auth.api.AuthApiException
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.text.TextRange
import de.markusressel.mkdocseditor.extensions.common.android.launch
import de.markusressel.mkdocseditor.feature.common.ui.compose.topbar.TopAppBarAction
import de.markusressel.mkdocseditor.feature.editor.domain.EditorFiles
import de.markusressel.mkdocseditor.feature.editor.domain.EditorResources
import de.markusressel.mkdocseditor.feature.editor.domain.ExternalLinkOpener
import de.markusressel.mkdocseditor.feature.editor.domain.WikiTreeHolder
import de.markusressel.mkdocseditor.feature.editor.data.ResourcePickerTabStore
import de.markusressel.mkdocseditor.feature.editor.ui.compose.picker.ResourcePickerTab
import de.markusressel.mkdocseditor.feature.editor.domain.FormatAction
import de.markusressel.mkdocseditor.feature.editor.domain.PreviewLinkTarget
import de.markusressel.mkdocseditor.feature.editor.domain.PreviewLinks
import de.markusressel.mkdocseditor.feature.editor.domain.PageReferencesLoader
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFiles
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadsBadge
import de.markusressel.mkdocseditor.feature.uploads.domain.ObserveUploadsBadgeUseCase
import de.markusressel.mkdocseditor.feature.uploads.ui.pendingLabel
import de.markusressel.mkdocseditor.feature.filebrowser.data.withPending
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import de.markusressel.mkdocseditor.feature.uploads.domain.LinkSource
import de.markusressel.mkdocseditor.feature.uploads.domain.OwnStagedFiles
import de.markusressel.mkdocseditor.feature.uploads.domain.StageFilesUseCase
import de.markusressel.mkdocseditor.feature.uploads.domain.StageTarget
import de.markusressel.mkdocseditor.feature.editor.data.ImageSizeStore
import de.markusressel.mkdocseditor.feature.editor.domain.withFixedReference
import de.markusressel.mkdocseditor.feature.editor.domain.CreateJoinLinkUseCase
import de.markusressel.mkdocseditor.feature.editor.data.ClientInstanceId
import de.markusressel.mkdocseditor.feature.editor.data.LocalCursorColor
import de.markusressel.mkdocseditor.feature.editor.domain.isPresent
import de.markusressel.mkdocseditor.feature.editor.domain.joinFollowInstance
import de.markusressel.mkdocseditor.feature.editor.domain.lastSenderPosition
import de.markusressel.mkdocseditor.feature.editor.ui.compose.asPeer
import de.markusressel.mkdocseditor.feature.editor.ui.compose.label
import de.markusressel.mkdocsrestclient.sync.automerge.RemoteGhost
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import android.content.Context
import cafe.adriel.voyager.core.screen.ScreenKey
import de.markusressel.mkdocseditor.feature.filebrowser.data.DataRepository
import de.markusressel.mkdocseditor.feature.preferences.data.KutePreferencesHolder
import de.markusressel.mkdocseditor.feature.preferences.data.EDITOR_TEXT_SIZE_RANGE
import de.markusressel.mkdocseditor.ui.activity.SnackbarData
import de.markusressel.mkdocseditor.ui.fragment.base.FabConfig
import de.markusressel.mkdocseditor.util.Resource
import de.markusressel.mkdocsrestclient.sync.automerge.RemotePeer
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import de.markusressel.mkdocseditor.feature.common.data.TransferProgress
import de.markusressel.mkdocseditor.feature.main.data.WikiPages
import de.markusressel.mkdocseditor.feature.qr.data.PendingQrKey
import de.markusressel.mkdocseditor.feature.qr.data.QrCodesSupport
import de.markusressel.mkdocseditor.feature.qr.domain.QrKey
import de.markusressel.mkdocseditor.feature.qr.domain.QrKeys
import de.markusressel.mkdocseditor.feature.qr.domain.QrLookup
import de.markusressel.mkdocseditor.feature.qr.domain.ResolveQrCodeUseCase
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWiki
import de.markusressel.mkdocseditor.feature.uploads.domain.LocalPageState
import de.markusressel.mkdocseditor.feature.uploads.domain.PageMemory
import de.markusressel.mkdocseditor.feature.uploads.ui.compose.messageRes
import de.markusressel.mkdocseditor.feature.uploads.ui.compose.refusedPageText
import de.markusressel.mkdocseditor.feature.uploads.domain.WikiRef
import androidx.annotation.StringRes
import de.markusressel.mkdocsrestclient.sync.automerge.KeptText
import javax.inject.Inject

@HiltViewModel
internal class CodeEditorViewModel @Inject constructor(
    dataRepository: DataRepository,
    private val sessionEnvironment: AndroidDocumentSessionEnvironment,
    private val preferencesHolder: KutePreferencesHolder,
    private val stageFilesUseCase: StageFilesUseCase,
    private val pageInserter: PageInserter,
    private val ownStagedFiles: OwnStagedFiles,
    private val pageReferencesLoader: PageReferencesLoader,
    private val editorFiles: EditorFiles,
    private val externalLinkOpener: ExternalLinkOpener,
    private val wikiTreeHolder: WikiTreeHolder,
    private val editorResources: EditorResources,
    private val imageSizeStore: ImageSizeStore,
    private val resourcePickerTabStore: ResourcePickerTabStore,
    private val context: Context,
    private val getAuthorshipUseCase: GetAuthorshipUseCase,
    private val createJoinLinkUseCase: CreateJoinLinkUseCase,
    private val localCursorColor: LocalCursorColor,
    private val scrollSyncSetting: ScrollSyncSetting,
    private val qrCodesSupport: QrCodesSupport,
    private val pendingQrKey: PendingQrKey,
    private val resolveQrCode: ResolveQrCodeUseCase,
    private val seenChanges: SeenChangesUseCase,
    private val lineAuthor: LineAuthorUseCase,
    private val serverFeatures: ServerFeatures,
    savedStateHandle: SavedStateHandle,
    clientInstanceId: ClientInstanceId,
    private val editorModeMemory: EditorModeMemory,
    getBacklinksUseCase: GetBacklinksUseCase,
    loadWikiTreeUseCase: LoadWikiTreeUseCase,
    pinActions: PinActions,
    private val feedAudienceActions: FeedAudienceActions,
    private val serverEvents: ServerEvents,
    pendingFiles: PendingFiles,
    private val observeUploadsBadge: ObserveUploadsBadgeUseCase,
    private val printPage: PrintPageUseCase,
    private val pagePrinter: PagePrinter,
    private val wikiPages: WikiPages,
) : ViewModel(), WikiPages.Unsaved {

    /** whether the server has settings for single pages, known after the first answer */
    private val pageAudiencesSupported = MutableStateFlow(false)

    /** this app as a client instance, see [ClientInstanceId] */
    private val instanceId: String = clientInstanceId.value

    private val savedMode = SavedEditorMode(savedStateHandle)

    private val changeJumpArguments = ChangeJumpArguments(savedStateHandle)

    private var changeJumpJob: Job? = null

    /** the edit mode was on before Android killed the app, and opens again once the document can be edited */
    private val restoringEditMode = MutableStateFlow(savedMode.editing)

    private val _uiState = MutableStateFlow(
        initialUiState(
            editModeOpening = preferencesHolder.codeEditorAlwaysOpenEditModePreference.persistedValue.value || savedMode.editing,
        ).copy(splitMode = savedMode.splitMode)
    )
    internal val uiState = _uiState.asStateFlow()

    private var saveJob: Job? = null

    // the view of the document for the next time it opens, see restoreViewOnce
    private var viewRestoreStarted = false
    private var viewRestoreDone = false
    private var viewRestoreSkipped = false
    private var openedNew = false
    private var viewSaveJob: Job? = null
    private var viewLines: Pair<Double?, Double?> = null to null
    private var viewZoom: Float? = null

    private val openedByJoinLink = MutableStateFlow(false)

    private val visibleRange = MutableStateFlow<TextRange?>(null)

    /** the source lines the rendered page shows, null while it has no room */
    private val previewLines = MutableStateFlow<IntRange?>(null)

    private var followEnd: Job? = null

    /** staging the files of the image picker; cancelling it ends it, and nothing is inserted */
    private var uploadJob: Job? = null

    // a page to print that no screen took any more is closed, with what loads its images
    private val _navigationEvents = Channel<NavigationRequest>(Channel.BUFFERED) { (it as? NavigationRequest.Print)?.page?.close() }
    internal val navigationEvents = _navigationEvents.receiveAsFlow()

    private val deleteItem = DeleteItemUseCase({ session.wiki?.bound }, dataRepository)

    /** rename, move and delete of this page, the same dialogs as in the file browser */
    private val itemActions = ItemActions(
        state = DialogSlot({ _uiState.value.itemDialog }) { change ->
            _uiState.update { it.copy(itemDialog = change(it.itemDialog)) }
        },
        moveItem = MoveItemUseCase.of { session.wiki?.bound },
        getBacklinks = { getBacklinksUseCase(it) },
        loadTree = { loadWikiTreeUseCase() },
        showMessage = { showMessage(it.text(context)) },
        // the page stays connected through a move, the tree has its new name and the paths for the pickers and the preview
        reload = { launch { uiState.value.documentId?.let { refreshWikiTree(it) } } },
        deleteItem = { item, force, seen -> deleteItem(item, force, seen) },
        ownConnection = true,
        onDeleted = { _navigationEvents.send(NavigationRequest.Close) },
        pins = pinActions,
        audiences = feedAudienceActions,
        print = { onPrintClicked() },
    )

    /**
     * the wiki tree with the files on their way to the server, own and others' (section 11 of
     * docs/offline-resources.md in the backend): they can be linked and shown before they arrive
     */
    private val treeWithPending: StateFlow<WikiTree?> = combine(
        wikiTreeHolder.tree,
        // the bytes that arrived move only the progress bars, which read the files below; the tree stays
        pendingFiles.files.distinctUntilChangedBy { files -> files.map { it.copy(received = 0) } },
    ) { tree, pending ->
        tree?.withPending(pending)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, wikiTreeHolder.tree.value)

    /** the files on their way as they are now, for the progress of their placeholders */
    private val pendingNow = pendingFiles.files

    /** the wiki tree, for the link and image pickers */
    internal val pickerTree = treeWithPending

    /** the text of other documents, for their headings in the link picker */
    internal val documentTextLoader = editorResources.documentTextLoader

    /** small images of resources for the pickers */
    internal val thumbnailLoader = editorResources.thumbnailLoader

    /** the width of an image of the wiki, for its width limit */
    internal val imageWidthLoader = editorResources.imageWidthLoader

    private val _imageMaxWidth = MutableStateFlow(imageSizeStore.load())

    /** the width limit of inserted images, null for their original size; the picker starts with the last one */
    internal val imageMaxWidth = _imageMaxWidth.asStateFlow()

    /** content URIs for photos taken from the image picker */
    internal val photoUriFactory = editorFiles.photoUriFactory

    /** loads the images of the preview */
    val previewResourceLoader = editorResources.previewResourceLoader(treeWithPending, pendingNow) {
        pendingLabel(context.resources, it)
    }

    init {
        addCloseable(editorResources)
        // closes the pages to print in it, see [_navigationEvents]
        addCloseable { _navigationEvents.cancel() }
    }

    /** every new value asks the backend again who wrote what, once the text has settled */
    private val authorshipRequests = MutableStateFlow(0)

    private val mainHandler = Handler(Looper.getMainLooper())

    private val editorText = EditorTextController(
        editModeActive = { uiState.value.editModeActive },
        onPeersChanged = ::publishPeers,
        onSelectionChanged = {
            session.onLocalSelectionChanged(it.start, it.end)
            onOwnCursorPlaced()
            scheduleViewSave()
        },
        onEdited = { saveEditorState() },
        onLocalEdit = {
            session.onTyped()
            // the user has started on their own work
            if (uiState.value.following != null) stopFollowing()
        },
        onEditRefused = { launch { showMessage(context.getString(R.string.edit_not_added)) } },
        onDocumentChanged = {
            authorshipRequests.update { it + 1 }
            refreshQrKeys()
            restoreViewOnce()
        },
        formatTables = { preferencesHolder.editorFormatTablesPreference.persistedValue.value },
        post = { mainHandler.post(it) },
    )

    private val authorshipLoader = AuthorshipLoader(
        fetch = { documentId ->
            getAuthorshipUseCase(documentId).fold(
                success = { it },
                failure = {
                    // for example a backend that does not have this yet; the editor works without it
                    Timber.w(it)
                    null
                },
            )
        },
        show = editorText::showAuthors,
        now = SystemClock::elapsedRealtime,
    )

    /** who wrote what, see [EditorTextController.authorRuns] */
    internal val editorAuthorRuns: State<AuthorRuns> = editorText.authorRuns

    internal fun editorAuthorColors(): Map<String, String?> = editorText.authorColors

    /** what the editor shows */
    internal val editorState: KodeEditorState = editorText.editorState

    /** the other users, see [EditorTextController.peers] */
    internal val editorPeers: State<List<RemotePeer>> = editorText.peers

    /** the text of agents that is typed out, run by the editor while it is shown */
    internal val agentReveals: State<Map<String, KodeEditorReveal>> = editorText.agentReveals

    private val session: DocumentSession = DocumentSession(
        scope = viewModelScope,
        text = editorText,
        environment = sessionEnvironment,
        host = object : DocumentSession.Host {
            override suspend fun loadWikiTree(documentId: String) = this@CodeEditorViewModel.loadWikiTree(documentId)

            override suspend fun onBackendGone() {
                _navigationEvents.send(NavigationRequest.Close)
            }

            override fun onOfflineVersionShown() {
                disableEditMode()
                _uiState.update { old -> old.copy(isBottomAppBarVisible = false) }
            }

            override fun onReadOnly() = disableEditMode()

            override fun onRemoteChange() {
                saveEditorState()
            }

            override fun onDiscarded() {
                // it would store the text of the page once more
                saveJob?.cancel()
                launch { _navigationEvents.send(NavigationRequest.Close) }
            }

            override fun onRenewalFailed() = showMessage(context.getString(R.string.local_page_not_stored))

            override fun onCopyLost() = showMessage(context.getString(R.string.copy_damaged_lost))
        },
        instanceId = instanceId,
    )

    init {
        launch {
            observeUploadsBadge().collect { badge -> _uiState.update { it.copy(uploads = badge) } }
        }

        launch {
            session.showsLoading.collect { loading -> _uiState.update { old -> old.copy(loading = loading) } }
        }

        launch {
            session.state.collect { state ->
                _uiState.update { old ->
                    old.copy(
                        documentId = state.documentId,
                        title = state.title,
                        storedPageTitle = state.pageTitle,
                        storedPageMetaTitle = state.pageMetaTitle,
                        isDocumentDeletedOnServer = state.deletedOnServer,
                        isNoOfflineVersionVisible = state.noOfflineVersion,
                        isTooLargeForServer = state.tooLargeForServer,
                        hasKeptText = state.hasKeptText,
                        isKeptOfDamagedCopy = state.keptOfDamagedCopy,
                        keptTypedAt = state.keptTypedAt,
                        isCopyNotReadable = state.copyNotReadable,
                        isNotLoadable = state.notLoadable,
                        localState = state.localState,
                        refusal = state.refusal,
                        hasEarlierText = state.tellsOfEarlierText,
                    )
                }
            }
        }

        launch {
            session.documentId.filterNotNull().collect { documentId -> loadSplitRatio(documentId) }
        }

        launch { _uiState.update { it.copy(qrCodesAvailable = qrCodesSupport.isSupported()) } }
        launch { session.onPresenceIndexesChanged(serverFeatures.has(ServerFeature.PRESENCE_INDEXES)) }
        // the cursor of an agent moves with the text it types out
        launch {
            snapshotFlow { editorText.agentReveals.value.values.map { it.head to it.end } }
                .distinctUntilChanged()
                .collect { editorText.onRevealsMoved() }
        }
        launch {
            val history = serverFeatures.has(ServerFeature.HISTORY)
            val revert = serverFeatures.has(ServerFeature.REVERT)
            val blame = serverFeatures.has(ServerFeature.BLAME)
            val revertCheck = serverFeatures.has(ServerFeature.REVERT_CHECK)
            _uiState.update {
                it.copy(historyAvailable = history, revertAvailable = revert, blameAvailable = blame, revertCheckAvailable = revertCheck)
            }
        }

        launch {
            // readers can not change it; while the role is not known, the server decides
            val pages = feedAudienceActions.pagesSupported()
            pageAudiencesSupported.value = pages
            val available = pages && feedAudienceActions.permission.known() != false
            _uiState.update { it.copy(feedAudienceAvailable = available) }
            if (pages) followFeedAudienceChanges()
        }
        followPageFeedAudience()

        // a key of a sticker without a page, to put on this one
        launch {
            combine(pendingQrKey.request, session.documentId) { request, documentId ->
                request?.takeIf { it.documentId == documentId }
            }.filterNotNull().collect { if (!uiState.value.keptOfOtherWiki && pendingQrKey.take(it)) showQrCodes(suggested = it.key) }
        }

        launch {
            combine(
                preferencesHolder.editorLineWrappingPreference.persistedValue,
                preferencesHolder.editorLineNumbersPreference.persistedValue,
                preferencesHolder.editorTextSizePreference.persistedValue,
                preferencesHolder.editorAuthorHighlightPreference.persistedValue,
                scrollSyncSetting.enabled,
            ) { wrapping, numbers, size, authors, scrollSync ->
                EditorSettings(
                    lineWrapping = wrapping,
                    lineNumbers = numbers,
                    textSize = size.toInt(),
                    authorHighlight = AuthorHighlightMode.fromValue(authors),
                    scrollSync = scrollSync,
                )
            }.combine(preferencesHolder.editorAnimateRemoteEditsPreference.persistedValue) { settings, animate ->
                settings.copy(animateRemoteEdits = animate)
            }.collect { settings -> _uiState.update { it.copy(editorSettings = settings) } }
        }

        launch {
            combine(
                session.documentId,
                session.connectionStatus.map { it?.connected == true },
                preferencesHolder.editorAuthorHighlightPreference.persistedValue,
                authorshipRequests,
            ) { documentId, connected, mode, request ->
                val wanted = connected && AuthorHighlightMode.fromValue(mode) != AuthorHighlightMode.Off
                documentId.takeIf { wanted } to request
            }.collectLatest { (documentId, _) -> if (documentId != null) authorshipLoader.load(documentId) }
        }

        session.start()

        launch { publishViewport() }

        launch {
            localCursorColor.color.collect { color ->
                session.onLocalColorChanged(color)
                _uiState.update { it.copy(localColor = color) }
            }
        }

        EditModePause(session, _uiState, ::disableEditMode).start(viewModelScope)

        launch {
            combine(
                session.opensEditable,
                openedByJoinLink,
                restoringEditMode,
            ) { editable, _, restoring ->
                editModeOpensByItself(
                    editable = editable,
                    wanted = preferencesHolder.codeEditorAlwaysOpenEditModePreference.persistedValue.value ||
                        openedByJoinLink.value || restoring,
                )
            }.distinctUntilChanged().collect {
                // only opens the edit mode; losing the connection keeps it, because
                // edits are kept in the local copy and synced on reconnect
                if (it) {
                    enableEditMode()
                    // restored once: from now on the edit mode opens like for any page
                    restoringEditMode.value = false
                }
            }
        }

        launch {
            uiState.collect { savedMode.save(it) }
        }

        launch {
            session.isSignedOut.collect { signedOut ->
                val backendId = session.wiki?.backendId
                when {
                    backendId != null && signedOut -> showSnackbar(SnackbarData.SignedOut(backendId))
                    uiState.value.snackbar is SnackbarData.SignedOut -> dismissSnackbar()
                }
            }
        }

        launch {
            session.connectionIndicator.collect { indicator ->
                _uiState.update { old -> old.copy(connectionIndicator = indicator) }
            }
        }
    }

    /** loads the wiki tree, so the preview can resolve links relative to the folder of the document */
    private suspend fun loadWikiTree(documentId: String) {
        wikiTreeHolder.load(documentId)?.let { showWikiTree(it, documentId) }
    }

    /** loads the wiki tree from the server, after uploads and moves */
    private suspend fun refreshWikiTree(documentId: String) {
        wikiTreeHolder.refresh()?.let { showFreshTree(it, documentId) }
    }

    /**
     * Keeps the wiki tree up to date until cancelled, while the page is visible. A file moved elsewhere comes with a
     * link rewritten through the sync, and the preview only finds the file at its new path in a fresh tree.
     */
    internal suspend fun followTreeChanges() {
        wikiTreeHolder.follow(serverEvents.resyncOn(ServerEvent.TreeChanged::class)) { tree ->
            session.documentId.value?.let { showFreshTree(tree, it) }
        }
    }

    /** the page may have moved or got another name, here or elsewhere */
    private fun showFreshTree(tree: WikiTree, documentId: String) {
        if (session.onFreshTree(tree)) showWikiTree(tree, documentId)
    }

    private fun showWikiTree(tree: WikiTree, documentId: String) {
        val section = tree.parentOfDocument(documentId)
        _uiState.update { old ->
            old.copy(previewSectionPath = section?.let { tree.pathOf(it) } ?: "")
        }
    }

    /**
     * Who sees the activity of the page in the bar: only when the page is restricted or has a setting of its own, and
     * also while its sheet is open, so the sheet does not lose the mark it was opened from
     */
    private fun followPageFeedAudience() = launch {
        // the open sheet follows changes made elsewhere
        launch { feedAudienceActions.latest.filterNotNull().collect(itemActions::audiencesChanged) }
        combine(
            feedAudienceActions.latest,
            wikiTreeHolder.tree,
            session.documentId,
            // the state changes with every keystroke, the dialog does not
            _uiState.map { it.itemDialog }.distinctUntilChanged(),
            pageAudiencesSupported,
        ) { latest, tree, documentId, dialog, pages ->
            val document = documentId?.let { tree?.documentById(it) }
            val audience = if (latest == null || document == null) null else latest.audienceOfItem(tree!!.pathOf(WikiItem.Document(document)), page = true)
            val sheetOpen = dialog is FileBrowserDialogState.FeedAudienceSetting && dialog.item is WikiItem.Document && dialog.item.id == documentId
            pageBarAudience(audience, pagesSupported = pages, sheetOpen = sheetOpen) to latest?.accounts.orEmpty()
        }.distinctUntilChanged().collect { (shown, accounts) ->
            _uiState.update { it.copy(pageFeedAudience = shown, feedAccounts = accounts) }
        }
    }

    /** a change from another device shows in the bar and the open sheet */
    private fun followFeedAudienceChanges() = launch {
        // the settings name pages by path, so a move changes them too
        serverEvents.resyncOn(ServerEvent.TreeChanged::class, ServerEvent.FeedAudiencesChanged::class).conflate()
            .collect { feedAudienceActions.current() }
    }

    /** loads who sees the activity of the pages, when the page is opened and shown again */
    fun refreshFeedAudiences() = launch {
        if (feedAudienceActions.pagesSupported()) feedAudienceActions.current()
    }

    /** @return the id of the folder of the open document, null while the tree or the document is not known */
    private fun folderOfDocument(): String? {
        val documentId = session.documentId.value ?: return null
        return wikiTreeHolder.tree.value?.parentOfDocument(documentId)?.id
    }

    /**
     * Opens the target of a link clicked in the preview: documents in the editor, folders in
     * the file browser, files on their page, everything else in the browser
     */
    private suspend fun onPreviewLinkClicked(href: String) {
        when (val target = PreviewLinks.resolve(wikiTreeHolder.tree.value, session.documentId.value, href)) {
            is PreviewLinkTarget.External -> if (!externalLinkOpener.open(target.href)) {
                showMessage(context.getString(R.string.preview_link_not_found, href))
            }

            is PreviewLinkTarget.Document -> _navigationEvents.send(NavigationRequest.OpenDocument(target.documentId))
            is PreviewLinkTarget.Section -> _navigationEvents.send(NavigationRequest.ShowFolder(target.sectionId))

            is PreviewLinkTarget.Resource -> _navigationEvents.send(NavigationRequest.OpenResource(target.resourceId))
            PreviewLinkTarget.NotFound -> showMessage(context.getString(R.string.preview_link_not_found, href))
            null -> {}
        }
    }

    /** shows a short message for a few seconds */
    private fun showMessage(text: String) {
        val message = SnackbarData.Message(text)
        showSnackbar(message)
        launch {
            delay(4000)
            if (uiState.value.snackbar == message) showSnackbar(null)
        }
    }

    /** the text stays out of [uiState]: a new state for every keystroke recomposes the whole screen */
    private fun publishPeers() {
        _uiState.update { old -> old.copy(remotePeers = editorText.peers.value, ghosts = editorText.ghosts.value) }
    }

    private fun showSnackbar(snackbar: SnackbarData?) {
        _uiState.update { old ->
            old.copy(snackbar = snackbar)
        }
    }

    fun onUiEvent(event: UiEvent) {
        launch {
            when (event) {
                is UiEvent.DismissDialog -> dismissCurrentDialog()
                is UiEvent.ChangesSinceSeenClicked -> uiState.value.changesSinceSeen?.let { showDialog(DialogState.ChangesSinceSeen(it)) }
                is UiEvent.ChangesSinceSeenDismissed -> _uiState.update { it.copy(changesSinceSeen = null) }
                is UiEvent.AuthorLineClicked -> showLineAuthor(event.line)
                is UiEvent.LineAuthorHistoryClicked -> {
                    dismissCurrentDialog()
                    openHistory()
                }
                is UiEvent.ChangeHunkClicked -> {
                    dismissCurrentDialog()
                    jumpToChange(event.hunk.changeLocation())
                }
                is UiEvent.ItemActionClicked -> itemActions.onActionClicked(
                    event.item, event.action, openElsewhere = uiState.value.remotePeers.isNotEmpty(),
                )
                is UiEvent.ItemMovePreviewRequested -> itemActions.previewMove(event.parentId, event.name)
                is UiEvent.ItemMoveBackClicked -> itemActions.backToTarget()
                is UiEvent.ItemMoveApplyClicked -> itemActions.applyMove()
                is UiEvent.ItemBacklinkClicked -> {
                    itemActions.dismiss()
                    _navigationEvents.send(NavigationRequest.OpenDocument(event.documentId))
                }
                is UiEvent.ItemDeleteConfirmed -> try {
                    itemActions.applyDelete()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e)
                    showMessage(context.getString(e.userMessage()))
                }
                is UiEvent.ItemDialogDismissed -> itemActions.dismiss()
                is UiEvent.ItemAudienceChosen, UiEvent.ItemAudiencePeopleChosen -> try {
                    if (event is UiEvent.ItemAudienceChosen) itemActions.chooseAudience(event.choice) else itemActions.choosePeople()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e) { "Could not change the feed audience of the page" }
                    showMessage(context.getString(R.string.feed_audience_change_failed))
                }
                is UiEvent.ItemPinChanged -> try {
                    itemActions.setPinned(event.scope, event.pinned)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e)
                    showMessage(context.getString(R.string.pin_failed))
                }

                is UiEvent.TopAppBarActionClicked -> onTopAppBarActionClicked(event.action)
                UiEvent.UpClicked -> _navigationEvents.send(
                    folderOfDocument()?.let { NavigationRequest.ShowFolder(it) } ?: NavigationRequest.Close
                )
                UiEvent.EditClicked -> {
                    // the user works on their own now, like with a cursor of their own, see ownCursorPlaced
                    if (uiState.value.following != null) stopFollowing()
                    enableEditMode()
                }
                is UiEvent.ExpandableFabItemSelected -> when (event.item.id) {
                    CodeEditorFabId.DisableEditMode -> {
                        // the other cursor only shows in the editor
                        stopFollowing()
                        _uiState.update { it.copy(readOnlyEditorShown = false) }
                        disableEditMode()
                    }
                }

                is UiEvent.FormatClicked -> editorText.applyFormat(event.action)
                is UiEvent.InsertLinkClicked -> showPicker(DialogState.LinkPicker(editorText.selectedText, editorText.text), FormatAction.Link)
                is UiEvent.InsertImageClicked -> showPicker(
                    DialogState.ResourcePicker(editorText.selectedText, imagesOnly = true, startTab = resourcePickerTabStore.load()),
                    FormatAction.Image,
                )
                is UiEvent.InsertFileReferenceClicked -> showPicker(
                    DialogState.ResourcePicker(editorText.selectedText, imagesOnly = false, startTab = resourcePickerTabStore.load()),
                    null,
                )
                is UiEvent.InsertMarkdown -> {
                    dismissCurrentDialog()
                    editorText.insertAtSelection(event.markdown)
                }

                is UiEvent.UploadFiles -> uploadFiles(event.sectionId, event.uris, event.altText)
                is UiEvent.AppendImagesPicked -> appendImages(event.uris)
                is UiEvent.ResourcePickerTabChanged -> resourcePickerTabStore.save(event.tab)
                is UiEvent.ImageSizeChanged -> {
                    _imageMaxWidth.value = event.maxWidth
                    imageSizeStore.save(event.maxWidth)
                }
                is UiEvent.CancelUploadClicked -> uploadJob?.cancel()

                is UiEvent.PreviewLinkClicked -> onPreviewLinkClicked(event.href)
                is UiEvent.PreviewImageClicked ->
                    PreviewLinks.resolveImage(wikiTreeHolder.tree.value, session.documentId.value, event.src)
                        ?.let { _navigationEvents.send(NavigationRequest.OpenResource(it)) }
                is UiEvent.SplitRatioChanged -> _uiState.update { it.copy(splitRatio = event.ratio) }
                is UiEvent.SplitRatioChangeFinished -> saveSplitRatio()
                is UiEvent.RestoredViewShown -> _uiState.update { if (it.restoredView === event.view) it.copy(restoredView = null) else it }

                is UiEvent.ReferenceClicked -> {
                    dismissCurrentDialog()
                    selectReference(event.reference)
                }
                is UiEvent.ReferenceFixClicked -> fixReference(event.reference)
                is UiEvent.OpenDocumentClicked -> {
                    dismissCurrentDialog()
                    _navigationEvents.send(NavigationRequest.OpenDocument(event.documentId))
                }
                is UiEvent.InsertMarkdownAfterSelection -> {
                    dismissCurrentDialog()
                    editorText.insertAfterSelection(event.markdown)
                }
                is UiEvent.PanelUploadClicked -> showDialog(
                    DialogState.ResourcePicker(editorText.selectedText, imagesOnly = false, startTab = ResourcePickerTab.UPLOAD)
                )

                is UiEvent.SnackbarActionClicked -> onSnackbarAction(event.snackbar)
                is UiEvent.StopFollowingClicked -> stopFollowing()
                is UiEvent.RetryOpeningClicked, is UiEvent.RetryTooLargeClicked, is UiEvent.RetryNotLoadableClicked -> session.retry()
                is UiEvent.RetryLocalPageClicked -> try {
                    session.retryLocalPage()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e) { "Could not send the page again" }
                    showMessage(context.getString(R.string.local_page_not_stored))
                }
                is UiEvent.ShareLocalPageClicked -> sharePageText()
                is UiEvent.LocalPageNoticeSeen -> try {
                    session.onNoticeSeen()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e) { "Could not note that the notice was seen" }
                    showMessage(context.getString(R.string.local_page_not_stored))
                }
                is UiEvent.DiscardLocalPageConfirmed -> try {
                    session.discardLocalPage().messageRes()?.let { showMessage(context.getString(it)) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e) { "Could not discard the page" }
                    showMessage(context.getString(R.string.local_page_not_stored))
                }
                is UiEvent.ShowKeptTextClicked -> showKeptTexts()
                is UiEvent.CopyKeptTextClicked -> copyKeptText(event.text)
                is UiEvent.ShareKeptTextsClicked -> shareTexts(session.keptTexts(), R.string.kept_text_share_failed)
                // read now: the banner can be from before another one was found
                is UiEvent.DiscardKeptTextClicked -> session.keptTexts().takeIf { it.isNotEmpty() }?.let { showDialog(DialogState.DiscardKeptTexts(it)) }
                is UiEvent.DiscardKeptTextConfirmed -> {
                    dismissCurrentDialog()
                    session.discardKeptTexts(event.texts)
                }
                // the view sheet stays open, the editor behind it shows each change
                is UiEvent.CursorColorChosen -> localCursorColor.set(event.color)
                is UiEvent.AuthorHighlightChosen -> preferencesHolder.editorAuthorHighlightPreference.persistValue(event.mode.value)
                is UiEvent.ScrollSyncChanged -> scrollSyncSetting.set(event.enabled)
                is UiEvent.LineWrappingChanged -> preferencesHolder.editorLineWrappingPreference.persistValue(event.enabled)
                is UiEvent.LineNumbersChanged -> preferencesHolder.editorLineNumbersPreference.persistValue(event.enabled)
                is UiEvent.TextSizeChanged -> preferencesHolder.editorTextSizePreference.persistValue(event.size.coerceIn(EDITOR_TEXT_SIZE_RANGE).toLong())
                is UiEvent.VisibleRangeChanged -> onVisibleRangeChanged(event.range)
                is UiEvent.ChangeJumpShown -> _uiState.update { if (it.changeJump === event.jump) it.copy(changeJump = null) else it }
                is UiEvent.PreviewLinesChanged -> previewLines.value = event.lines
                is UiEvent.PageMetaChanged -> _uiState.update { it.copy(pageMeta = event.meta) }
                is UiEvent.QrKeyChanged -> updateQrDialog { it.copy(key = event.text, problem = qrKeyProblem(event.text, it.keys)) }
                is UiEvent.QrLabelChanged -> updateQrDialog { it.copy(label = event.text) }
                is UiEvent.QrAddClicked -> addQrKey()
                is UiEvent.QrRemoveClicked -> setQrKeys(QrKeys.keysOf(editorText.text).filterNot { it.key == event.key })
            }
        }
    }

    /**
     * Opens a picker. Without the wiki tree (not loaded yet, or no connection and no cache)
     * the plain Markdown of [fallback] is inserted instead.
     */
    private fun showPicker(dialog: DialogState, fallback: FormatAction?) {
        val documentId = session.documentId.value
        if (wikiTreeHolder.tree.value?.documentById(documentId ?: "") != null) {
            showDialog(dialog)
        } else if (fallback != null) {
            editorText.applyFormat(fallback)
        }
    }

    /** adds files to the folder of the page, then adds them at its end, without a dialog; offline too */
    private suspend fun appendImages(uris: List<Uri>) {
        val documentId = session.documentId.value
        val tree = wikiTreeHolder.tree.value ?: documentId?.let { wikiTreeHolder.loadStored() }
        val folder = documentId?.let { tree?.parentOfDocument(it) }
        if (folder == null) {
            showMessage(context.getString(R.string.append_images_offline))
            return
        }
        uploadFiles(folder.id, uris, altText = "", append = true)
    }

    /**
     * Stages files in a section, then inserts the Markdown for them. They go to the server in the background, also
     * when it can't be reached right now.
     *
     * @param append adds them at the end of the page instead of at the cursor, and leaves an open dialog alone
     */
    private suspend fun uploadFiles(sectionId: String, uris: List<Uri>, altText: String, append: Boolean = false) {
        val tree = wikiTreeHolder.tree.value ?: return
        val documentId = session.documentId.value ?: return
        val document = tree.documentById(documentId) ?: return
        val section = tree.section(sectionId) ?: return
        // one upload at a time: both ways share the progress
        if (uiState.value.uploading) return
        // the files belong to the page, which stays in its wiki when another one is selected
        val wiki = session.wiki?.bound ?: return
        _uiState.update { old -> old.copy(uploading = true) }
        val target = StageTarget(
            folderPath = tree.pathOf(section),
            namesInFolder = section.resources.map { it.name } + section.documents.map { it.name + ".md" } +
                section.subsections.map { it.name },
            page = LinkSource(documentId, tree.pathOf(WikiItem.Document(document)), session.lineage),
        )
        val place = editorText.place()
        // lazy: the job is known before it reports progress. It goes on when this editor is closed: the user added the files
        val job = pageInserter.scope.async(start = CoroutineStart.LAZY) {
            val result = stageFilesUseCase(wiki, target, uris, altText, imageMaxWidth.value) { progress ->
                _uiState.update { old -> old.copy(uploadProgress = progress) }
            }
            // the files are on their way to the server now, so nothing may keep their links out of the page
            withContext(NonCancellable) {
                _uiState.update { old -> old.copy(uploading = false, uploadProgress = null) }
                if (result.snippets.isNotEmpty()) insertLinks(wiki, documentId, result.snippets, place, append)
            }
            result
        }
        uploadJob = job
        val result = try {
            job.await()
        } catch (e: CancellationException) {
            // only the upload was cancelled, the editor goes on
            currentCoroutineContext().ensureActive()
            return
        } finally {
            // the next one can run already
            if (uploadJob === job) {
                uploadJob = null
                _uiState.update { old -> old.copy(uploading = false, uploadProgress = null) }
            }
        }
        result.failure?.let { showMessage(context.getString(R.string.upload_failed, context.getString(it))) }
    }

    /**
     * Puts links to new files into the page, also when this editor is closed or another one of the same page has the document
     *
     * @param before the cursor when the files were added
     */
    private suspend fun insertLinks(wiki: BoundWiki, documentId: String, snippets: List<String>, before: PageInsertion.Place, append: Boolean) {
        val currentId = withContext(Dispatchers.IO) { wiki.localPages.currentIdOf(documentId) }
        val shown = session.wiki?.bound?.ref == wiki.ref && session.documentId.value.let { it == documentId || it == currentId }
        val open = viewModelScope.isActive && shown
        if (open && !append) dismissCurrentDialog()
        if (open && session.canInsert) {
            val isTaken = editorText.isTaken {
                when {
                    append -> editorText.appendParagraphs(snippets)
                    snippets.size == 1 -> editorText.insertAtSelection(snippets.single())
                    else -> editorText.insertSnippets(snippets)
                }
            }
            // the files are on their way already, so their links don't wait for the next regular save
            if (isTaken) session.persist() else onLinksNotAdded(documentId, snippets, tell = true)
            // the preview shows them from the staged copies, and from the server once the tree has them
            return
        }
        val place = if (append) null else if (shown) editorText.place() else before
        if (!pageInserter(wiki, documentId, PageInsertion(snippets, place))) {
            onLinksNotAdded(documentId, snippets, tell = open)
        }
    }

    private fun onLinksNotAdded(documentId: String, snippets: List<String>, tell: Boolean) {
        Timber.e { "The page $documentId took no links to ${snippets.size} added files" }
        if (tell) showMessage(context.getString(R.string.upload_links_not_added))
    }

    private suspend fun onTopAppBarActionClicked(action: TopAppBarAction.CodeEditor) {
        when (action) {
            is TopAppBarAction.CodeEditor.EditorModeAction -> when (val mode = action.mode) {
                null -> enableEditMode()
                else -> _uiState.update { it.copy(splitMode = mode.next()) }
            }
            is TopAppBarAction.CodeEditor.ShareLinkAction -> onShareLinkClicked()
            is TopAppBarAction.CodeEditor.PrintAction -> onPrintClicked()
            is TopAppBarAction.CodeEditor.MoreAction,
            is TopAppBarAction.CodeEditor.MenuDivider -> Unit
            is TopAppBarAction.CodeEditor.RenameAction -> onItemAction(ItemAction.Rename)
            is TopAppBarAction.CodeEditor.MoveAction -> onItemAction(ItemAction.Move)
            is TopAppBarAction.CodeEditor.PinAction -> onItemAction(ItemAction.Pin)
            is TopAppBarAction.CodeEditor.DeleteAction -> onItemAction(ItemAction.Delete)
            is TopAppBarAction.CodeEditor.FeedAudienceAction,
            is TopAppBarAction.CodeEditor.FeedAudienceIndicatorAction -> onItemAction(ItemAction.FeedAudience)
            is TopAppBarAction.CodeEditor.FollowUserAction -> startFollowing(action.instanceId)
            is TopAppBarAction.CodeEditor.ViewSettingsAction -> showDialog(DialogState.ViewSettings)
            is TopAppBarAction.CodeEditor.OnlineUsersAction -> Unit
            is TopAppBarAction.CodeEditor.ConnectionAction -> onConnectionIconClicked(action.indicator)
            is TopAppBarAction.CodeEditor.PageReferencesAction -> showPageReferences()
            is TopAppBarAction.CodeEditor.QrCodesAction -> showQrCodes()
            is TopAppBarAction.CodeEditor.HistoryAction -> openHistory()
            is TopAppBarAction.CodeEditor.UploadsAction -> _navigationEvents.send(NavigationRequest.OpenUploads)
        }
    }

    private suspend fun openHistory() {
        val documentId = uiState.value.documentId ?: return
        val wiki = session.wiki?.bound ?: return
        _navigationEvents.send(
            NavigationRequest.OpenHistory(
                wiki = wiki.ref,
                documentId = documentId,
                canRestore = uiState.value.canEdit,
                canRevert = uiState.value.canEdit && uiState.value.revertAvailable,
                canRestoreSection = uiState.value.canEdit && uiState.value.blameAvailable,
                canCheckRevert = uiState.value.revertCheckAvailable,
            )
        )
    }

    /** @param line 0-based */
    private suspend fun showLineAuthor(line: Int) {
        val documentId = uiState.value.documentId ?: return
        when (val answer = lineAuthor(documentId, line)) {
            is LineAuthorUseCase.Answer.Found -> showDialog(DialogState.LineAuthor(answer.block))
            LineAuthorUseCase.Answer.Unknown -> showMessage(context.getString(R.string.line_author_none))
            is LineAuthorUseCase.Answer.Failed -> showMessage(context.getString(answer.message))
        }
    }

    private suspend fun onItemAction(action: ItemAction) {
        val documentId = uiState.value.documentId ?: return
        val document = (wikiTreeHolder.tree.value ?: wikiTreeHolder.load(documentId))?.documentById(documentId)
        if (document == null) {
            showMessage(context.getString(R.string.item_actions_page_unknown))
            return
        }
        // the server counts this editor as well, so only the others say whether the page is open elsewhere
        itemActions.onActionClicked(WikiItem.Document(document), action, openElsewhere = uiState.value.remotePeers.isNotEmpty())
    }

    /** says what the state means, and does not wait for the next try to connect */
    private fun onConnectionIconClicked(indicator: ConnectionIndicator) {
        val state = uiState.value
        if (state.isDocumentDeletedOnServer) {
            showMessage(context.getString(R.string.document_deleted_on_server))
            return
        }
        if (state.localState == LocalPageState.Refused) {
            showMessage(refusedPageText(context.resources, state.refusal?.reason))
            return
        }
        if (indicator == ConnectionIndicator.TooLarge) {
            // only the user tries again: another connection sends the same changes
            showMessage(context.getString(R.string.document_changes_too_large_retrying))
            session.retry()
            return
        }
        val backendId = session.wiki?.backendId
        if (session.isSignedOut.value && backendId != null) showSnackbar(SnackbarData.SignedOut(backendId))
        else showMessage(
            context.getString(
                when {
                    indicator == ConnectionIndicator.Connected -> R.string.connection_connected_info
                    indicator == ConnectionIndicator.UnsyncedChanges -> R.string.connection_unsynced_changes_info
                    else -> R.string.connection_not_connected_info
                }
            )
        )
        if (session.connectionStatus.value?.connected != true) session.reconnect()
    }

    /**
     * Shows the QR codes of the page. The key field starts with [suggested], else with a key made from the file name
     * while the page has none.
     */
    private fun showQrCodes(suggested: String? = null) {
        val keys = QrKeys.keysOf(editorText.text)
        val key = suggested ?: if (keys.isEmpty()) QrKeys.suggest(uiState.value.title) else ""
        showDialog(DialogState.QrCodes(keys = keys, key = key, problem = qrKeyProblem(key, keys)))
    }

    private fun updateQrDialog(change: (DialogState.QrCodes) -> DialogState.QrCodes) {
        _uiState.update { old ->
            val dialog = old.currentDialogState
            if (dialog is DialogState.QrCodes) old.copy(currentDialogState = change(dialog)) else old
        }
    }

    /** the keys follow the text, also while others edit it */
    private fun refreshQrKeys() {
        if (uiState.value.currentDialogState !is DialogState.QrCodes) return
        val keys = QrKeys.keysOf(editorText.text)
        updateQrDialog { if (it.keys == keys) it else it.copy(keys = keys) }
    }

    /** what is wrong with [key] without asking the server, null if nothing is */
    private fun qrKeyProblem(key: String, keys: List<QrKey>): QrKeyProblem? {
        if (key.isBlank()) return null
        val normalized = QrKeys.normalize(key) ?: return QrKeyProblem.Invalid
        return QrKeyProblem.OnPage.takeIf { keys.any { it.key == normalized } }
    }

    /** adds the key of the dialog, if no other page has it: a key on two pages opens neither */
    private suspend fun addQrKey() {
        val dialog = uiState.value.currentDialogState as? DialogState.QrCodes ?: return
        val key = QrKeys.normalize(dialog.key) ?: return
        if (dialog.problem != null || dialog.checking) return
        val documentId = uiState.value.documentId ?: return
        updateQrDialog { it.copy(checking = true) }
        val problem = when (val lookup = resolveQrCode(key, scan = false)) {
            is QrLookup.Found -> QrKeyProblem.Elsewhere(lookup.page.title).takeIf { lookup.page.documentId != documentId }
            is QrLookup.Conflict -> lookup.pages.firstOrNull { it.documentId != documentId }?.let { QrKeyProblem.Elsewhere(it.title) }
            is QrLookup.NoPage -> null
            else -> QrKeyProblem.Unchecked
        }
        val keys = QrKeys.keysOf(editorText.text)
        val shown = uiState.value.currentDialogState as? DialogState.QrCodes
        // the user typed on while the server was asked
        if (shown == null || QrKeys.normalize(shown.key) != key) {
            updateQrDialog { it.copy(checking = false) }
            return
        }
        if (problem != null || keys.any { it.key == key }) {
            updateQrDialog { it.copy(checking = false, problem = problem ?: QrKeyProblem.OnPage) }
            return
        }
        setQrKeys(keys + QrKey(key, shown.label.trim().takeIf { it.isNotEmpty() }))
        updateQrDialog { it.copy(key = "", label = "", checking = false, problem = null) }
    }

    /** writes [keys] into the front matter, as one edit like typing */
    private fun setQrKeys(keys: List<QrKey>) {
        editorText.changeTo(QrKeys.withKeys(editorText.text, keys))
        refreshQrKeys()
    }

    /** opens the references panel and loads its data */
    private suspend fun showPageReferences() {
        val documentId = session.documentId.value ?: return
        if (wikiTreeHolder.tree.value?.documentById(documentId) == null) {
            showMessage(context.getString(R.string.page_references_offline))
            return
        }
        showDialog(DialogState.PageReferencesPanel())
        loadPageReferences(documentId)
    }

    private suspend fun loadPageReferences(documentId: String) {
        pageReferencesLoader.load(documentId).collect { update -> updateReferencesPanel(update) }
    }

    private fun updateReferencesPanel(update: (PageReferences) -> PageReferences) {
        _uiState.update { old ->
            val dialog = old.currentDialogState
            if (dialog is DialogState.PageReferencesPanel) old.copy(currentDialogState = dialog.copy(data = update(dialog.data))) else old
        }
    }

    /** selects the destination of a reference in the editor */
    private fun selectReference(reference: ReferenceModel) {
        val range = TextPositions.rangeOf(editorText.text, reference.line, reference.column, reference.destination)
        editorText.select(range.first, range.last + 1)
    }

    /**
     * Replaces the destination of a broken reference to a moved item with the destination the
     * backend suggests, when the text there is still the old destination
     */
    private suspend fun fixReference(reference: ReferenceModel) {
        val suggested = reference.suggestedDestination ?: return
        if (!uiState.value.editModeActive) {
            showMessage(context.getString(R.string.page_references_edit_mode_needed))
            return
        }
        val range = TextPositions.rangeOf(editorText.text, reference.line, reference.column, reference.destination)
        if (range.isEmpty()) {
            showMessage(context.getString(R.string.page_references_changed))
            return
        }
        editorText.replace(range.first, range.last + 1, suggested)
        updateReferencesPanel { it.withFixedReference(reference, suggested) }
    }

    /** Takes over the ratio saved for the document */
    private suspend fun loadSplitRatio(documentId: String) {
        val saved = session.awaitWiki().pages.splitRatio(documentId) ?: return
        _uiState.update { it.copy(splitRatio = saved.coerceIn(MIN_SPLIT_RATIO, MAX_SPLIT_RATIO)) }
    }

    private suspend fun saveSplitRatio() {
        val documentId = session.documentId.value ?: return
        session.wiki?.pages?.saveSplitRatio(documentId, uiState.value.splitRatio)
    }

    private fun onSnackbarAction(snackbar: SnackbarData) {
        when (snackbar) {
            is SnackbarData.SignedOut -> launch {
                _navigationEvents.send(NavigationRequest.Login(snackbar.backendId))
            }

            is SnackbarData.Message -> dismissSnackbar()
        }
    }

    private fun dismissSnackbar() = showSnackbar(null)

    private suspend fun showKeptTexts() {
        val texts = session.keptTexts()
        if (texts.isEmpty()) return
        showDialog(DialogState.KeptTexts(texts))
    }

    private fun copyKeptText(text: KeptText) = try {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null, text.text))
        Toast.makeText(context, R.string.kept_text_copied, Toast.LENGTH_SHORT).show()
    } catch (e: RuntimeException) {
        // Android takes no more than about 1 MB
        Timber.e(e) { "Could not copy a kept text of ${text.text.length} characters" }
        dismissCurrentDialog()
        showMessage(context.getString(R.string.kept_text_copy_failed))
    }

    /** the text the editor shows, of a page that will not get to the server like this, and what was kept of it */
    private suspend fun sharePageText() {
        val documentId = session.documentId.value ?: return
        val shown = KeptText(documentId, editorText.text, System.currentTimeMillis(), session.wiki?.bound?.owner?.origin.orEmpty())
        shareTexts(listOf(shown) + session.keptTexts(), R.string.local_page_share_failed)
    }

    private suspend fun shareTexts(texts: List<KeptText>, @StringRes failure: Int) {
        val name = uiState.value.title.substringBeforeLast(".md")
        try {
            withContext(Dispatchers.IO) { editorFiles.shareTexts(name, texts) }
        } catch (e: Exception) {
            Timber.e(e) { "Could not share the kept texts" }
            // it would cover the message
            dismissCurrentDialog()
            showMessage(context.getString(failure))
        }
    }

    /**
     * Another wiki closes the page from now on, see [WikiPages]
     *
     * @param key the screen of this editor
     * @return the wiki of the document, once it is open
     */
    internal suspend fun onShown(key: ScreenKey): WikiRef? {
        val wiki = session.awaitWiki().bound?.ref ?: return null
        wikiPages.opened(key, wiki, this)
        // the screen comes back each time its tab is shown
        if (keptWatch == null) keptWatch = launch { wikiPages.keptOfOther(key, wiki).collect(::onKeptOfOtherWiki) }
        return wiki
    }

    private var keptWatch: Job? = null

    /** what is open already goes too, see [UiState.keptOfOtherWiki] */
    private fun onKeptOfOtherWiki(keptOfOther: Boolean) = _uiState.update { old ->
        if (!keptOfOther) old.copy(keptOfOtherWiki = false)
        else old.copy(keptOfOtherWiki = true, itemDialog = null, currentDialogState = old.currentDialogState.takeIf { it !is DialogState.QrCodes })
    }

    override val title: String get() = uiState.value.shownTitle

    override fun leave(): Boolean {
        if (!session.persist()) return false
        session.close()
        return true
    }

    /**
     * Sets the current document id for this CodeEditor instance
     */
    fun setCurrentDocumentId(documentId: String?) {
        session.setDocument(documentId)
        documentId?.let { openInRememberedMode(it) }
        if (documentId != null && seenChangesAsked != documentId) {
            seenChangesAsked = documentId
            launch {
                // not inside update: it runs its block again when the state changed meanwhile, and each run marks seen
                val wiki = session.awaitWiki().bound ?: return@launch
                val changes = seenChanges.open(SeenChangesUseCase.Reader(wiki), documentId)
                _uiState.update { it.copy(changesSinceSeen = changes) }
                seenChangesOpened = true
            }
        }
    }

    /** the wiki and document whose mode was looked up in [editorModeMemory], once per editor; from then on its mode is kept */
    private var modeRemembered: Pair<String, String>? = null

    /**
     * A page left in the edit mode a short while ago opens in it again, like one restored after Android killed the app.
     * The setting to always edit opened it already; a remembered rendered page does not override it.
     */
    private fun openInRememberedMode(documentId: String) {
        if (modeRemembered?.second == documentId) return
        // the document opens in the selected wiki
        val wiki = wikiPages.selected.value.scope
        modeRemembered = wiki to documentId
        val state = uiState.value
        if (!state.editModeActive && !state.editModeOpening && editorModeMemory.opensInEditMode(wiki, documentId, alwaysEdit = false)) {
            restoringEditMode.value = true
            _uiState.update { it.copy(editModeOpening = true, isBottomAppBarVisible = true, fabConfig = FabConfig(right = listOf(DisableEditModeFabConfig))) }
        }
        launch {
            // each change of the user, after the mode the page opened in
            uiState.map { it.editModeActive || it.editModeOpening }.distinctUntilChanged().drop(1).collect { editorModeMemory.remember(wiki, documentId, it) }
        }
    }

    /** the page is left: its mode counts from now, see [EditorModeMemory] */
    private fun rememberModeOnLeave() {
        val (wiki, documentId) = modeRemembered ?: return
        val state = uiState.value
        editorModeMemory.remember(wiki, documentId, state.editModeActive || state.editModeOpening)
    }

    /** the document whose changes since the last visit were asked for, once per editor */
    private var seenChangesAsked: String? = null

    /** whether the changes since the last visit are known; marking the page seen before that would swallow them */
    private var seenChangesOpened = false

    /**
     * The page as it is now counts as seen when the user closes it, see [SeenChangesUseCase.leave]. Not on ON_STOP: the
     * screen gets one while it opens.
     */
    private fun leavePage() {
        if (!seenChangesOpened) return
        val documentId = uiState.value.documentId ?: seenChangesAsked ?: return
        // after the editor is closed: it is a short request, and without it the own edits come back as news
        val wiki = session.wiki?.bound ?: return
        launch(NonCancellable) { seenChanges.leave(SeenChangesUseCase.Reader(wiki), documentId) }
    }

    /**
     * The document was opened through a join link: the invited person is here to edit, whatever the settings say, and
     * looks at what the sender is looking at. Only once, so a recreated screen does not move the cursor again.
     *
     * @param from the account of the sender, null if the link names none
     * @param instance the client instance of the sender to follow, null if the link names none
     */
    fun onOpenedByJoinLink(from: String?, instance: String? = null) {
        if (openedByJoinLink.value) return
        openedByJoinLink.value = true
        onJoinLinkOpened(from, instance)
    }

    /**
     * The page was opened at a change, from the feed or a notification: goes there once, see [ChangeJumpArguments]
     *
     * @param change from the arguments of the screen
     */
    fun onOpenedAtChange(change: ChangeLocation?) {
        // the change is what the user wants to see, not where they were
        if (change != null) viewRestoreSkipped = true
        changeJumpArguments.take(change)?.let { jumpToChange(it) }
    }

    /** the user has just created this document: the cursor goes into its body, see [newDocumentCursor] */
    fun onOpenedNew() {
        openedNew = true
    }

    /** a notification for the page of this editor, tapped while the editor is already there; see [onOpenedAtChange] */
    fun onChangeOpened(change: ChangeLocation) = jumpToChange(change)

    private fun jumpToChange(change: ChangeLocation) {
        changeJumpJob?.cancel()
        changeJumpJob = launch {
            val targets = snapshotFlow { ChangeTarget.of(editorText.text, change) }.filterNotNull()
            // the text may still be loading; without a place in it the page stays at the top
            var target = withTimeoutOrNull(CHANGE_WAIT_MS) { targets.first() } ?: return@launch
            if (!target.exact) {
                // a local copy from before the change: the sync may still bring the text the lines are exact for
                withTimeoutOrNull(CHANGE_EXACT_WAIT_MS) {
                    targets.transformWhile { emit(it); !it.exact }.collect { target = it }
                }
            }
            _uiState.update { it.copy(changeJump = ChangeJump(target)) }
        }
    }

    /** a join link for the document of this editor, opened while the editor is already there; see [onOpenedByJoinLink] */
    fun onJoinLinkOpened(from: String?, instance: String?) {
        // someone who can only read still gets the editor, because only there the cursor shows where the sender is
        _uiState.update { it.copy(readOnlyEditorShown = true) }
        if (!uiState.value.editModeActive) {
            _uiState.update {
                it.copy(editModeOpening = true, isBottomAppBarVisible = true, fabConfig = FabConfig(right = listOf(DisableEditModeFabConfig)))
            }
        }
        from?.let { launch { jumpToSender(it, instance) } }
    }

    private suspend fun jumpToSender(from: String, instance: String?) {
        // a link sent from this app: the sender is this user, right here
        if (instance != null && instance == session.instanceIdInUse) return
        session.connectionStatus.first { it?.connected == true }
        val selectionBefore = editorText.selection
        val known = withTimeoutOrNull(SENDER_WAIT_MS) {
            snapshotFlow { editorText.presenceKnown.value }.first { it }
        }
        val followed = if (known != null) joinFollowInstance(editorPeers.value, editorText.ghosts.value, from, instance) else null
        if (followed != null) {
            startFollowing(followed)
            return
        }
        // fully away: the link only goes to where they last were
        val position = withTimeoutOrNull(SENDER_WAIT_MS) {
            snapshotFlow { lastSenderPosition(editorText.lastPositions.value, from) }.filterNotNull().first()
        }
        // the user has started on their own: don't take the cursor away, and there is nothing to explain
        if (editorText.selection != selectionBefore) return
        if (position != null) {
            editorText.select(position, position)
            _uiState.update { it.copy(jumpRequest = JumpRequest(position)) }
        } else {
            showMessage(context.getString(R.string.join_sender_not_here))
        }
    }

    private fun followedName(instanceId: String): String =
        editorPeers.value.firstOrNull { it.instanceId == instanceId }?.label
            ?: editorText.ghosts.value.firstOrNull { it.instanceId == instanceId }?.asPeer()?.label
            ?: ""

    /** Following ends with the ghost. While disconnected nobody knows who is here, so that doesn't end it. */
    private fun startFollowing(instanceId: String) {
        followEnd?.cancel()
        // a reader of the rendered page gets the editor as well, only there the other cursor shows
        _uiState.update { it.copy(following = Following(instanceId, followedName(instanceId)), readOnlyEditorShown = true) }
        followEnd = launch {
            snapshotFlow {
                editorText.presenceKnown.value && !isPresent(editorPeers.value, editorText.ghosts.value, instanceId)
            }.first { it }
            val name = uiState.value.following?.name.orEmpty()
            stopFollowing()
            showMessage(context.getString(R.string.follow_ended, name))
        }
    }

    /** the user put the own cursor into the text while following */
    private fun onOwnCursorPlaced() {
        if (uiState.value.following == null) return
        followEnd?.cancel()
        followEnd = null
        _uiState.update { it.ownCursorPlaced() }
    }

    private fun stopFollowing() {
        followEnd?.cancel()
        followEnd = null
        _uiState.update { it.copy(following = null) }
    }

    /** what the editor shows now, for other users who follow this one. Null while it is out of sight or not laid out. */
    internal fun onVisibleRangeChanged(range: TextRange?) {
        visibleRange.value = range
    }

    private suspend fun publishViewport() {
        combine(visibleRange, previewLines, uiState.map { it.editorShown }.distinctUntilChanged()) { range, lines, shown ->
            localViewport(editorShown = shown, editorRange = range, previewLines = lines, text = editorText.text)
        }
            .distinctUntilChanged()
            // every change: the sync manager spreads them out, and sends the newest one along with each cursor
            .collect { viewport -> session.onLocalViewportChanged(viewport?.first, viewport?.second) }
    }

    /**
     * Called when the editor screen is no longer visible.
     * Writes the local copy to disk, so no edit is lost if the app gets killed.
     */
    internal fun onStop() {
        session.persist()
        session.storeTyped()
        // also when the app goes to the background, which may be the last the app hears of it
        rememberModeOnLeave()
    }

    /** Called when the editor screen is visible again after [onStop] */
    internal fun onRestart() {
        session.onForeground()
    }

    override fun onCleared() {
        mainHandler.removeCallbacksAndMessages(null)
        rememberModeOnLeave()
        saveViewOnLeave()
        leavePage()
        session.close()
        wikiPages.closed(this)
        super.onCleared()
    }

    /**
     * Keeps the old offline cache up to date, some time after the last change: it holds the whole
     * text, and remote changes can come many times a second. A save that is cut off by closing
     * the editor loses nothing, the local copy is the one that has every edit.
     */
    private fun saveEditorState() {
        val documentId = session.documentId.value ?: return
        // now, not after the delay: the text belongs to this page of this wiki
        val pages = session.wiki?.pages ?: return
        val text = editorText.text
        val selection = editorText.selection.start
        saveJob?.cancel()
        saveJob = launch {
            delay(SAVE_DELAY_MS)
            pages.saveEditorState(documentId = documentId, text = text, selection = selection)
        }
    }

    /**
     * Puts the editor and the page where the user was the last time, once the text is there. Not when the document
     * was opened at a change or by a join link, and not while following: those say where to look.
     */
    private fun restoreViewOnce() {
        if (viewRestoreStarted) return
        val documentId = session.documentId.value ?: return
        // the editor is empty while the document opens, and the view would be clamped to that
        if (editorText.text.isEmpty()) return
        viewRestoreStarted = true
        launch {
            val newCursor = if (openedNew) newDocumentCursor(editorText.text) else null
            if (newCursor != null && editorText.selection.collapsed && editorText.selection.start == 0) {
                editorText.select(newCursor, newCursor)
                viewRestoreDone = true
                return@launch
            }
            val saved = if (restoreViewEnabled()) session.wiki?.pages?.view(documentId) else null
            if (saved != null && !viewRestoreSkipped && !openedByJoinLink.value && uiState.value.following == null) {
                val placed = saved.placeIn(editorText.text)
                // the user may have placed the cursor already
                if (editorText.selection.collapsed && editorText.selection.start == 0) {
                    editorText.select(placed.selectionStart, placed.selectionEnd)
                }
                viewLines = placed.editorTop to placed.pageTop
                viewZoom = placed.editorZoom
                _uiState.update { it.copy(restoredView = RestoredView(placed.editorTop, placed.pageTop, placed.editorZoom)) }
            }
            viewRestoreDone = true
        }
    }

    /** see [EditorTextController.revealAllowed] */
    internal fun onRevealAllowed(allowed: Boolean) {
        editorText.revealAllowed = allowed
    }

    /** the layout of the editor while it is shown, null when it is gone, so it is not kept beyond the screen */
    internal fun onEditorLayout(layout: KodeEditorLayout?) {
        editorText.layout = layout
    }

    /** the source lines at the top of the editor and of the page, null for a side that was never shown */
    internal fun onViewMoved(editorTop: Double?, pageTop: Double?, editorZoom: Float?) {
        viewLines = editorTop to pageTop
        // a document read on the page only keeps the zoom of the last time
        if (editorZoom != null) viewZoom = editorZoom
        scheduleViewSave()
    }

    private fun restoreViewEnabled() = preferencesHolder.editorRestoreViewPreference.persistedValue.value

    private fun scheduleViewSave() {
        // before, it would overwrite the saved view with the top of the text
        if (!viewRestoreDone) return
        viewSaveJob?.cancel()
        viewSaveJob = launch {
            delay(VIEW_SAVE_DELAY_MS)
            currentView()?.let { (documentId, view) -> saveView(session.wiki?.pages, documentId, view) }
        }
    }

    /** the screen goes away: what it shows now, also within the delay of [scheduleViewSave] */
    private fun saveViewOnLeave() {
        if (!viewRestoreDone) return
        val (documentId, view) = currentView() ?: return
        val pages = session.wiki?.pages
        launch(NonCancellable) { saveView(pages, documentId, view) }
    }

    private fun currentView(): Pair<String, SavedDocumentView>? {
        val documentId = session.documentId.value ?: return null
        val (editorTop, pageTop) = viewLines
        val selection = editorText.selection
        return documentId to captureView(editorText.text, editorTop, pageTop, viewZoom, selection.start, selection.end)
    }

    private suspend fun saveView(pages: PageMemory?, documentId: String, view: SavedDocumentView) {
        if (restoreViewEnabled()) pages?.saveView(documentId, view)
    }

    /** whether a print of this page is loading, so that a second tap does not print it twice */
    private var printLoading = false

    /** the page as the editor shows it, also the last seconds of typing that the stored copies do not have yet */
    private suspend fun onPrintClicked() {
        val documentId = session.documentId.value ?: return
        if (printLoading || pagePrinter.isPrinting(documentId)) return
        printLoading = true
        try {
            printDocument(documentId)
        } finally {
            printLoading = false
        }
    }

    private suspend fun printDocument(documentId: String) {
        val state = uiState.value
        val showsText = !state.loading && !state.isNoOfflineVersionVisible
        when (
            val outcome = printPage(
                documentId = documentId,
                editorWiki = session.wiki?.bound,
                tree = wikiTreeHolder.tree.value,
                liveText = editorText.text.takeIf { showsText },
                liveTitle = state.shownTitle.takeIf { showsText },
            )
        ) {
            is PrintPageUseCase.Outcome.Ready -> _navigationEvents.send(NavigationRequest.Print(outcome.page))
            is PrintPageUseCase.Outcome.Failed -> showMessage(context.getString(outcome.message))
        }
    }

    private suspend fun onShareLinkClicked() {
        val documentId = session.documentId.value ?: return
        try {
            when (val link = createJoinLinkUseCase(documentId, session.instanceIdInUse)) {
                null -> showMessage(context.getString(R.string.share_document_link_unavailable))
                else -> _navigationEvents.send(NavigationRequest.ShareLink(link))
            }
        } catch (e: IOException) {
            Timber.w(e) { "Creating the join link failed" }
            showMessage(context.getString(R.string.share_document_link_failed))
        } catch (e: AuthApiException) {
            Timber.w(e) { "Creating the join link failed" }
            showMessage(context.getString(R.string.share_document_link_failed))
        }
    }

    /**
     * Called when the user activates the edit mode
     */
    private fun enableEditMode(): Boolean {
        _uiState.update { it.editing() }
        return true
    }

    private fun disableEditMode() {
        if (uiState.value.editModeActive) editorText.formatTableAtCursor()
        restoringEditMode.value = false
        _uiState.update { old ->
            old.copy(
                editModeActive = false,
                editModeOpening = false,
                fabConfig = old.fabConfig.copy(right = emptyList()),
                isBottomAppBarVisible = false,
                // the view settings are for the editor, which goes away
                currentDialogState = old.currentDialogState.takeIf { it !is DialogState.ViewSettings },
            )
        }
    }

    private fun showDialog(dialogState: DialogState?) {
        _uiState.update { old ->
            old.copy(currentDialogState = dialogState)
        }
    }

    private fun dismissCurrentDialog() = showDialog(null)

    companion object {
        private const val SAVE_DELAY_MS = 2_000L

        /** how long the view has to rest before it is saved */
        private const val VIEW_SAVE_DELAY_MS = 1_000L

        /** how long to wait for the sender of a join link to show up, they may have looked away for a moment */
        private const val SENDER_WAIT_MS = 5_000L

        /** how long a page opened at a change waits for a text to find it in, then it stays at the top */
        private const val CHANGE_WAIT_MS = 10_000L

        /** how long a page opened at a change waits for the text its lines are exact for, once it has a text */
        private const val CHANGE_EXACT_WAIT_MS = 2_000L

        /** see docs/sync-protocol.md of the backend, "Viewport" */

        /**
         * Whether the edit mode opens on its own. It does not wait for the connection: a local copy can be edited
         * without one, and its edits sync later. Without a local copy the text only comes with the connection.
         *
         * @param wanted the user always wants the edit mode, or a join link asks for it
         */
        internal fun editModeOpensByItself(editable: Boolean, wanted: Boolean): Boolean =
            editable && wanted

        internal val DisableEditModeFabConfig = FabConfig.Fab<CodeEditorFabId>(
            id = CodeEditorFabId.DisableEditMode,
            description = R.string.code_editor_disable_edit_mode,
            icon = MaterialDesignIconic.Icon.gmi_check,
        )

        /**
         * An edit mode that opens on its own has its whole layout from the first frame, so nothing moves or fades in
         * while the screen slides in and the document loads.
         */
        /** the edit mode is on */
        internal fun UiState.editing() = copy(
            editModeActive = true,
            editModeOpening = false,
            fabConfig = fabConfig.copy(right = listOf(DisableEditModeFabConfig)),
            isBottomAppBarVisible = true,
        )

        /**
         * The user put the own cursor into the text while following: they want to work there now, not watch. An editor
         * that only following opened can't take a cursor, so the edit mode comes on for someone who may edit.
         */
        internal fun UiState.ownCursorPlaced(): UiState {
            if (following == null) return this
            val stopped = copy(following = null)
            return if (!editModeActive && canEdit) stopped.editing() else stopped
        }

        internal fun initialUiState(editModeOpening: Boolean) = UiState(
            editModeOpening = editModeOpening,
            isBottomAppBarVisible = editModeOpening,
            fabConfig = if (editModeOpening) FabConfig(right = listOf(DisableEditModeFabConfig)) else FabConfig(),
        )
    }


    /** A class and not just an index: going to the same place twice has to go there twice */
    internal class JumpRequest(val position: Int)

    /** the source lines at the top of the editor and of the page, see [ScrollSync.restoreSaved] */
    internal class RestoredView(val editorTop: Double?, val pageTop: Double?, val editorZoom: Float?)

    /**
     * The change that the page was opened at: its line goes to the top, and the changed lines light up for a moment. A
     * class and not just the target, like [JumpRequest].
     */
    internal class ChangeJump(val target: ChangeTarget)

    data class Following(val instanceId: String, val name: String)

    data class UiState(
        val currentDialogState: DialogState? = null,

        /** rename, move or delete of this page, see [ItemActions] */
        val itemDialog: FileBrowserDialogState? = null,

        /** the color of the own cursor chosen for now, null for the color of the account */
        val localColor: String? = null,

        val fabConfig: FabConfig<CodeEditorFabId> = FabConfig(),

        val loading: Boolean = false,

        val documentId: String? = null,
        /** the name of the file */
        val title: String = "",
        /** the page name of the stored tree, see [DocumentSession.State.pageTitle] */
        val storedPageTitle: String? = null,
        /** see [DocumentSession.State.pageMetaTitle] */
        val storedPageMetaTitle: String? = null,

        /** the front matter of the page as the preview last read it, null before it did */
        val pageMeta: PageMeta? = null,

        /** the folder of the document below the wiki root (`a/b`), for paths in the preview */
        val previewSectionPath: String = "",

        /** true while files from the image picker are uploaded */
        val uploading: Boolean = false,

        /** how far the upload of the current file is, null before it starts */
        val uploadProgress: TransferProgress? = null,

        /**
         * Indicates whether the CodeEditor is in "edit" mode or not
         */
        val editModeActive: Boolean = false,
        /**
         * The edit mode opens on its own as soon as the document can be edited. Until then the editor shows the text
         * without taking input, so the page does not come up just to move away again.
         */
        val editModeOpening: Boolean = false,


        /**
         * Whether the document is connected, null until that is known
         */
        val connectionIndicator: ConnectionIndicator? = null,

        val editorSettings: EditorSettings = EditorSettings(),

        /** what the user chose for the edit mode, null to go with what fits the window */
        val splitMode: SplitMode? = null,

        /** the share of the code editor when it is split */
        val splitRatio: Float = DEFAULT_SPLIT_RATIO,

        val isBottomAppBarVisible: Boolean = false,

        /** whether reading can switch to the edit mode right now */
        val canEdit: Boolean = false,

        val snackbar: SnackbarData? = null,

        /** the editor stays when the edit mode ends by itself, see [onOpenedByJoinLink] */
        val readOnlyEditorShown: Boolean = false,

        /** where the editor should go, once */
        val jumpRequest: JumpRequest? = null,

        /** where the user was the last time the document was open, until the screen took it */
        val restoredView: RestoredView? = null,

        /** the change the editor, or the page while reading, should go to, until one of them is there */
        val changeJump: ChangeJump? = null,

        val ghosts: List<RemoteGhost> = emptyList(),

        /** whose view the editor follows */
        val following: Following? = null,

        /**
         * Other users in this document, with their resolved cursors and selections
         */
        val remotePeers: List<RemotePeer> = emptyList(),

        /**
         * The document was deleted on the server; the local copy is still shown
         */
        val isDocumentDeletedOnServer: Boolean = false,

        /**
         * There is no connection and no text to show
         */
        val isNoOfflineVersionVisible: Boolean = false,

        /** the server does not take the changes of the local copy, see [DocumentSession.State.tooLargeForServer] */
        val isTooLargeForServer: Boolean = false,
        /** see [DocumentSession.State.hasKeptText] */
        val hasKeptText: Boolean = false,
        /** see [DocumentSession.State.keptOfDamagedCopy] */
        val isKeptOfDamagedCopy: Boolean = false,
        /** see [DocumentSession.State.keptTypedAt] */
        val keptTypedAt: Long? = null,
        /** see [DocumentSession.State.copyNotReadable] */
        val isCopyNotReadable: Boolean = false,
        /** see [DocumentSession.State.notLoadable] */
        val isNotLoadable: Boolean = false,
        /** see [DocumentSession.State.localState] */
        val localState: LocalPageState? = null,
        /** see [DocumentSession.State.refusal] */
        val refusal: PageRefusal? = null,
        /** see [DocumentSession.State.tellsOfEarlierText] */
        val hasEarlierText: Boolean = false,

        /**
         * The page is of a wiki the user left, and only open because its text could not be written. What acts on the
         * selected wiki, or shows links of it, is not offered: another page there can have the same id.
         */
        val keptOfOtherWiki: Boolean = false,

        /** whether the server has QR codes, see [QrCodesSupport] */
        val qrCodesAvailable: Boolean = false,

        /** whether the server has the revision history, see [ServerFeatures] */
        val historyAvailable: Boolean = false,
        /** the own files that are not on the server yet, null while there are none */
        val uploads: UploadsBadge? = null,
        /** the page has a setting for "What's going on" that may be changed here */
        val feedAudienceAvailable: Boolean = false,
        /** who sees the activity of the page, in the bar; null when that is not worth a mark */
        val pageFeedAudience: FeedAudience? = null,
        /** the accounts the marks show, empty for a reader */
        val feedAccounts: List<FeedAuthorModel> = emptyList(),

        /** whether the server can undo a single change of the history */
        val revertAvailable: Boolean = false,

        /** whether the server tells who last changed each line, and can restore a single section */
        val blameAvailable: Boolean = false,

        /** whether the server tells before an undo whether it would work */
        val revertCheckAvailable: Boolean = false,

        /** what others changed since the user last looked at the page, null if nothing; see [SeenChangesUseCase] */
        val changesSinceSeen: DocumentChangesModel? = null,
    ) {
        /** the server has the page: only then it has a history, links to it and places to move it */
        val isOnServer: Boolean get() = localState == null && !isDocumentDeletedOnServer

        val editorShown: Boolean
            get() = editModeActive || editModeOpening || readOnlyEditorShown

        /**
         * while reading a page the user may edit, where the edit action was in the bar before; editing ends with the
         * button of the bottom bar. Also in the editor that following opened: someone who watches may want to join in.
         */
        val editFabVisible: Boolean
            get() = canEdit && !editModeActive && !editModeOpening && (!readOnlyEditorShown || following != null)

        /** the title of the page, as the lists show it, but following the front matter while it is edited */
        val shownTitle: String
            get() = editorTitle(pageMeta, title, storedPageTitle, storedPageMetaTitle)
    }

    sealed class UiEvent {
        data object DismissDialog : UiEvent()

        /** the banner about the changes since the last visit */
        data object ChangesSinceSeenClicked : UiEvent()
        data object ChangesSinceSeenDismissed : UiEvent()
        data class ChangeHunkClicked(val hunk: DiffHunkModel) : UiEvent()

        /** a line of the author strip, 0-based */
        data class AuthorLineClicked(val line: Int) : UiEvent()
        data object LineAuthorHistoryClicked : UiEvent()

        data class ItemActionClicked(val item: WikiItem, val action: ItemAction) : UiEvent()
        data class ItemMovePreviewRequested(val parentId: String?, val name: String?) : UiEvent()
        data object ItemMoveBackClicked : UiEvent()
        data object ItemMoveApplyClicked : UiEvent()
        data class ItemBacklinkClicked(val documentId: String) : UiEvent()
        data object ItemDeleteConfirmed : UiEvent()
        data object ItemDialogDismissed : UiEvent()
        data class ItemPinChanged(val scope: PinScope, val pinned: Boolean) : UiEvent()

        data class TopAppBarActionClicked(val action: TopAppBarAction.CodeEditor) : UiEvent()

        data class ExpandableFabItemSelected(val item: FabConfig.Fab<CodeEditorFabId>) : UiEvent()

        /** the edit button while reading, see `EditFab` */
        data object EditClicked : UiEvent()
        data class SnackbarActionClicked(val snackbar: SnackbarData) : UiEvent()
        data object StopFollowingClicked : UiEvent()
        data class ItemAudienceChosen(val choice: AudienceChoice) : UiEvent()
        data object ItemAudiencePeopleChosen : UiEvent()
        /** the arrow in the top bar: Up to the folder of the document, while Back goes to the previous screen */
        data object UpClicked : UiEvent()

        /** the page is not on this device yet, and the user asks the server again */
        data object RetryOpeningClicked : UiEvent()

        /** the server refused the changes as too large, and the user wants it to try again */
        data object RetryTooLargeClicked : UiEvent()
        data object RetryNotLoadableClicked : UiEvent()
        /** sends a refused page again, or creates a deleted one again */
        data object RetryLocalPageClicked : UiEvent()
        data object ShareLocalPageClicked : UiEvent()
        data object LocalPageNoticeSeen : UiEvent()
        data object DiscardLocalPageConfirmed : UiEvent()
        data object ShowKeptTextClicked : UiEvent()
        data class CopyKeptTextClicked(val text: KeptText) : UiEvent()
        data object ShareKeptTextsClicked : UiEvent()
        data object DiscardKeptTextClicked : UiEvent()
        /** @param texts those the question was about */
        data class DiscardKeptTextConfirmed(val texts: List<KeptText>) : UiEvent()

        /** @param color `#rrggbb`, null for the color of the account */
        data class CursorColorChosen(val color: String?) : UiEvent()
        data class AuthorHighlightChosen(val mode: AuthorHighlightMode) : UiEvent()
        data class ScrollSyncChanged(val enabled: Boolean) : UiEvent()
        data class LineWrappingChanged(val enabled: Boolean) : UiEvent()
        data class LineNumbersChanged(val enabled: Boolean) : UiEvent()
        /** @param size in sp, within the range of the setting */
        data class TextSizeChanged(val size: Int) : UiEvent()
        data class VisibleRangeChanged(val range: TextRange?) : UiEvent()

        /** the editor or the page went to [jump], see [UiState.changeJump] */
        data class ChangeJumpShown(val jump: ChangeJump) : UiEvent()

        /** @param lines the 0-based source lines the rendered page shows, null while it has no room */
        data class PreviewLinesChanged(val lines: IntRange?) : UiEvent()

        /** the preview read the front matter of the text */
        data class PageMetaChanged(val meta: PageMeta) : UiEvent()

        data class QrKeyChanged(val text: String) : UiEvent()
        data class QrLabelChanged(val text: String) : UiEvent()
        data object QrAddClicked : UiEvent()
        data class QrRemoveClicked(val key: String) : UiEvent()

        data class FormatClicked(val action: FormatAction) : UiEvent()
        data object InsertLinkClicked : UiEvent()
        data object InsertImageClicked : UiEvent()

        data object InsertFileReferenceClicked : UiEvent()

        /** Markdown from a picker, replaces the selection */
        data class InsertMarkdown(val markdown: String) : UiEvent()

        data class UploadFiles(val sectionId: String, val uris: List<Uri>, val altText: String) : UiEvent()

        /** files picked to upload into the folder of the page and to add at its end */
        data class AppendImagesPicked(val uris: List<Uri>) : UiEvent()

        data class ResourcePickerTabChanged(val tab: ResourcePickerTab) : UiEvent()

        /** @param maxWidth the width limit of inserted images, null for their original size */
        data class ImageSizeChanged(val maxWidth: Int?) : UiEvent()
        data object CancelUploadClicked : UiEvent()

        data class PreviewLinkClicked(val href: String) : UiEvent()
        data class PreviewImageClicked(val src: String) : UiEvent()
        data class SplitRatioChanged(val ratio: Float) : UiEvent()
        data object SplitRatioChangeFinished : UiEvent()

        data class RestoredViewShown(val view: RestoredView) : UiEvent()

        /** selects a reference of the page in the editor */
        data class ReferenceClicked(val reference: ReferenceModel) : UiEvent()

        /** replaces a reference to a moved item with the suggested destination */
        data class ReferenceFixClicked(val reference: ReferenceModel) : UiEvent()

        data class OpenDocumentClicked(val documentId: String) : UiEvent()

        /** the upload button of the references panel */
        data object PanelUploadClicked : UiEvent()

        /**
         * Markdown from the references panel, inserted after the selection: the selection may
         * be a reference the panel selected, which must stay
         */
        data class InsertMarkdownAfterSelection(val markdown: String) : UiEvent()

    }

    sealed interface NavigationRequest {
        data class Login(val backendId: Long) : NavigationRequest
        data class OpenDocument(val documentId: String) : NavigationRequest
        data class OpenResource(val resourceId: String) : NavigationRequest
        data class OpenHistory(
            val wiki: WikiRef,
            val documentId: String,
            val canRestore: Boolean,
            val canRevert: Boolean,
            val canRestoreSection: Boolean,
            val canCheckRevert: Boolean,
        ) : NavigationRequest
        /** the own files that are not on the server yet */
        data object OpenUploads : NavigationRequest
        /** leave the editor, e.g. when the document is gone */
        data object Close : NavigationRequest

        /** show a folder in the file browser instead of the editor */
        data class ShowFolder(val sectionId: String) : NavigationRequest
        data class ShareLink(val link: String) : NavigationRequest {
            override fun toString() = "ShareLink"
        }

        /** prints [page] with the system dialog, which needs the activity; the printer closes the page */
        data class Print(val page: PrintPage) : NavigationRequest
    }

    sealed class CodeEditorFabId {
        data object DisableEditMode : CodeEditorFabId()
    }

    sealed interface DialogState {
        /**
         * @param selection the selected text, which becomes the link text
         * @param documentText the text of the document when the picker opened, for its headings
         */
        data class LinkPicker(val selection: String, val documentText: String) : DialogState

        /**
         * @param selection the selected text, which becomes the alt text
         * @param startTab the tab shown first
         */
        data class ResourcePicker(
            val selection: String,
            val imagesOnly: Boolean,
            val startTab: ResourcePickerTab = ResourcePickerTab.WIKI,
        ) : DialogState

        /** the links and files of the page, and the pages that link to it */
        data class PageReferencesPanel(val data: PageReferences = PageReferences()) : DialogState

        /** the view settings of the editor, as a sheet below it */
        data object ViewSettings : DialogState

        /** what changed since the last visit, hunk by hunk */
        data class ChangesSinceSeen(val changes: DocumentChangesModel) : DialogState

        /** @param texts what the device kept for the page, the newest first */
        data class KeptTexts(val texts: List<KeptText>) : DialogState

        /** whether to delete these [texts] the device kept for the page */
        data class DiscardKeptTexts(val texts: List<KeptText>) : DialogState

        /** who last changed a block of lines, and when */
        data class LineAuthor(val block: BlameBlockModel) : DialogState

        /**
         * The QR codes of the page, and adding or removing them
         *
         * @param keys the keys in the text
         * @param key the key to add, as typed
         * @param checking the server is asked whether another page has [key]
         */
        data class QrCodes(
            val keys: List<QrKey>,
            val key: String = "",
            val label: String = "",
            val problem: QrKeyProblem? = null,
            val checking: Boolean = false,
        ) : DialogState
    }

    /** why a key can't be added */
    sealed interface QrKeyProblem {
        data object Invalid : QrKeyProblem
        data object OnPage : QrKeyProblem
        data class Elsewhere(val title: String) : QrKeyProblem

        /** the server could not say whether another page has it */
        data object Unchecked : QrKeyProblem
    }
}
