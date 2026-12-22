package de.markusressel.mkdocseditor.feature.filebrowser.ui

import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFile
import de.markusressel.mkdocseditor.feature.print.domain.PrintPage
import de.markusressel.mkdocseditor.feature.print.domain.PrintPageUseCase
import de.markusressel.mkdocseditor.feature.print.ui.PagePrinter
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFiles
import de.markusressel.mkdocseditor.feature.uploads.domain.ObserveUploadsBadgeUseCase
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import de.markusressel.mkdocseditor.feature.main.data.MainNavigationRequests
import de.markusressel.mkdocsrestclient.dashboard.PinScope
import de.markusressel.mkdocseditor.feature.dashboard.domain.PinActions
import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedAudienceActions
import de.markusressel.mkdocsrestclient.sync.events.ServerEvent
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.SyncStatusStore
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.ObserveStoredFolderUseCase
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.ServerEvents
import org.mobilenativefoundation.store.store5.StoreReadResponseOrigin
import java.util.Date
import androidx.annotation.StringRes
import de.markusressel.mkdocseditor.feature.common.ui.userMessage
import de.markusressel.mkdocseditor.R
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.serialization.saved
import androidx.lifecycle.viewModelScope
import com.github.ajalt.timberkt.Timber
import com.github.kittinunf.fuel.core.FuelError
import dagger.hilt.android.lifecycle.HiltViewModel
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.event.BusEvent
import de.markusressel.mkdocseditor.event.EventBusManager
import de.markusressel.mkdocseditor.extensions.common.android.launch
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.GetCurrentBackendConfigFlowUseCase
import de.markusressel.mkdocseditor.feature.common.ui.compose.topbar.TopAppBarAction
import de.markusressel.mkdocseditor.feature.auth.common.domain.ObserveProfileBadgeUseCase
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.WikiScope
import de.markusressel.mkdocseditor.feature.filebrowser.data.DataRepository
import de.markusressel.mkdocseditor.feature.filebrowser.data.DocumentData
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.feature.filebrowser.data.SectionData
import de.markusressel.mkdocseditor.feature.filebrowser.data.SectionItem
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.data.toFolderContent
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.ComputePathToSectionUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.CreateLocalItemUseCase
import de.markusressel.mkdocseditor.feature.uploads.data.PageKind
import de.markusressel.mkdocseditor.feature.editor.domain.EditorFiles
import de.markusressel.mkdocseditor.feature.uploads.domain.OwnLocalPages
import de.markusressel.mkdocseditor.feature.uploads.domain.isMissingFolder
import de.markusressel.mkdocseditor.feature.uploads.domain.localState
import de.markusressel.mkdocseditor.feature.uploads.ui.compose.messageRes
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.DeleteItemUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.GetBacklinksUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.GetSectionItemsUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.LoadWikiTreeUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.MoveItemUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import de.markusressel.mkdocseditor.feature.uploads.domain.StageFilesUseCase
import de.markusressel.mkdocseditor.feature.uploads.domain.StageTarget
import de.markusressel.mkdocseditor.ui.fragment.base.FabConfig
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import kotlinx.coroutines.CancellationException
import de.markusressel.mkdocseditor.feature.common.ui.ShownTransfer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import de.markusressel.mkdocseditor.feature.common.data.TransferProgress
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import org.mobilenativefoundation.store.store5.StoreReadResponse
import org.mobilenativefoundation.store.store5.impl.extensions.fresh
import javax.inject.Inject
import kotlinx.coroutines.flow.drop

@HiltViewModel
internal class FileBrowserViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val getSectionItemsUseCase: GetSectionItemsUseCase,
    computePathToSectionUseCase: ComputePathToSectionUseCase,
    private val createLocalItem: CreateLocalItemUseCase,
    private val ownLocalPages: OwnLocalPages,
    private val editorFiles: EditorFiles,
    moveItemUseCase: MoveItemUseCase,
    private val syncStatusStore: SyncStatusStore,
    private val boundWikis: BoundWikis,
    getBacklinksUseCase: GetBacklinksUseCase,
    loadWikiTreeUseCase: LoadWikiTreeUseCase,
    private val dataRepository: DataRepository,
    private val serverEvents: ServerEvents,
    private val observeStoredFolderUseCase: ObserveStoredFolderUseCase,
    deleteItemUseCase: DeleteItemUseCase,
    pinActions: PinActions,
    private val feedAudienceActions: FeedAudienceActions,
    private val stageFilesUseCase: StageFilesUseCase,
    private val eventBusManager: EventBusManager,
    private val authRepository: AuthRepository,
    private val getCurrentBackendConfigFlowUseCase: GetCurrentBackendConfigFlowUseCase,
    private val localDocumentStore: LocalDocumentStore,
    private val mainNavigationRequests: MainNavigationRequests,
    private val observeProfileBadgeUseCase: ObserveProfileBadgeUseCase,
    private val pendingFiles: PendingFiles,
    private val observeUploadsBadge: ObserveUploadsBadgeUseCase,
    private val printPage: PrintPageUseCase,
    private val pagePrinter: PagePrinter,
    private val wikiScope: WikiScope,
) : ViewModel() {

    /** the open folder; the path to it can be computed again from the database */
    private var savedSectionId by savedStateHandle.saved { ROOT_SECTION_ID }

    private val _uiState = MutableStateFlow(UiState())
    internal val uiState = _uiState.asStateFlow()

    // a page to print that no screen took any more is closed, with what loads its images
    private val _events = Channel<FileBrowserEvent>(Channel.BUFFERED) { (it as? FileBrowserEvent.Print)?.page?.close() }
    internal val events = _events.receiveAsFlow()

    private val navigator = SectionNavigator(
        initialSectionId = savedSectionId,
        pathTo = { computePathToSectionUseCase(it) },
        sectionChanges = dataRepository::observeSectionChanges,
        currentIdOf = ownLocalPages::currentIdOf,
    )

    private val itemActions = ItemActions(
        state = DialogSlot({ _uiState.value.currentDialogState }) { change ->
            _uiState.update { it.copy(currentDialogState = change(it.currentDialogState)) }
        },
        moveItem = moveItemUseCase,
        getBacklinks = { getBacklinksUseCase(it) },
        loadTree = { loadWikiTreeUseCase() },
        showMessage = { _events.send(FileBrowserEvent.Toast(it)) },
        reload = ::reload,
        deleteItem = { item, force, seen -> deleteItemUseCase(item, force, seen) },
        pins = pinActions,
        audiences = feedAudienceActions,
        print = { printDocument(it) },
        printFolder = {
            showDialog(null)
            _events.send(FileBrowserEvent.PrintFolder(it.id, it.name))
        },
    )

    /** every new value loads the open folder again */
    private val reloadRequests = MutableStateFlow(0)

    /** the value of [reloadRequests] that the user asked for by refreshing */
    private var refreshRequestedByUser = -1

    /** waits for the file picker; the file goes to the folder that was open when the upload started */
    private var pendingUpload: Job? = null

    /** the upload or download that shows its progress */
    private val shownTransfer = ShownTransfer(viewModelScope) { change ->
        _uiState.update { old -> old.copy(transfer = change(old.transfer)) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun followParentFolder() = launch {
        // the back gesture shows the parent while it is dragged, so its content has to be there already
        _uiState.map { it.currentSectionPath.getOrNull(it.currentSectionPath.lastIndex - 1)?.id }
            .distinctUntilChanged()
            .flatMapLatest { parentId -> if (parentId == null) flowOf(null) else observeStoredFolderUseCase(parentId) }
            .collect { parent -> _uiState.update { old -> old.copy(parentFolderContent = parent) } }
    }

    init {
        // closes the pages to print in it, see [_events]
        addCloseable { _events.cancel() }
        followParentFolder()

        launch {
            observeProfileBadgeUseCase().collect { badge -> _uiState.update { it.copy(profileBadge = badge) } }
        }

        launch {
            pendingFiles.files.collect { files -> _uiState.update { it.copy(pendingFiles = files) } }
        }

        launch {
            observeUploadsBadge().collect { badge -> _uiState.update { it.copy(uploads = badge) } }
        }

        launch {
            feedAudienceActions.latest.collect { latest ->
                _uiState.update { old -> old.copy(feedAudiences = latest) }
                // the open sheet follows changes made elsewhere
                latest?.let(itemActions::audiencesChanged)
            }
        }

        launch {
            // a link on the dashboard to a folder
            mainNavigationRequests.sectionToShow.filterNotNull().collect { sectionId ->
                mainNavigationRequests.sectionShown(sectionId)
                reportingErrors { navigator.open(sectionId) }
            }
        }
        launch {
            localDocumentStore.unsyncedIds.collect { ids ->
                _uiState.update { old -> old.copy(unsyncedDocumentIds = ids) }
            }
        }
        launch {
            ownLocalPages.pages.collect { pages ->
                val local = pages.mapNotNull { page -> page.localState()?.let { page.id to LocalItem(it, page.path) } }.toMap()
                _uiState.update { old -> old.copy(localItems = local) }
            }
        }
        launch {
            localDocumentStore.keptTextIds.collect { ids ->
                _uiState.update { old -> old.copy(keptTextDocumentIds = ids) }
            }
        }

        launch {
            combine(
                getCurrentBackendConfigFlowUseCase(),
                authRepository.loginRequired,
            ) { config, loginRequired ->
                config?.id?.takeIf { it in loginRequired }
            }.distinctUntilChanged().collect { backendId ->
                _uiState.update { old -> old.copy(loginRequiredBackendId = backendId) }
            }
        }

        launch {
            // reload after signing in again
            authRepository.sessionChanges.collect { backendId ->
                val current = getCurrentBackendConfigFlowUseCase().first()
                if (current?.id == backendId && authRepository.isSignedIn(backendId)) {
                    reload()
                }
            }
        }

        launch {
            // also a sync of the editor, while this screen is in the back stack
            getCurrentBackendConfigFlowUseCase().collectLatest { config ->
                if (config == null) {
                    _uiState.update { old -> old.copy(lastSync = null, lastSyncFailed = false) }
                    return@collectLatest
                }
                syncStatusStore.lastSyncFlow(config.id).collect { lastSync ->
                    _uiState.update { old -> old.copy(lastSync = lastSync, lastSyncFailed = false) }
                }
            }
        }

        launch {
            // the first one is no switch, which keeps the folder that a restored screen opens with
            wikiScope.selection.drop(1).collect {
                // the open folder and a dialog about something in it belong to the previous server or account
                showDialog(null)
                navigator.open(ROOT_SECTION_ID)
                reload()
            }
        }

        launch {
            navigator.currentSectionId.collect { savedSectionId = it }
        }

        launch {
            navigator.path.collect { path ->
                _uiState.update { old -> old.copy(currentSectionPath = path) }
            }
        }

        launch {
            combine(navigator.currentSectionId, reloadRequests) { sectionId, reload -> sectionId to reload }
                .collectLatest { (sectionId, reload) ->
                    getSectionItemsUseCase(sectionId).collect { response ->
                        onSectionResponse(sectionId, userAsked = reload == refreshRequestedByUser, response)
                    }
                }
        }
    }

    private suspend fun onSectionResponse(sectionId: String, userAsked: Boolean, response: StoreReadResponse<SectionData>) {
        if (response.isAnswerFromBackend()) onBackendAnswered()
        _uiState.update { old ->
            old.copy(
                isLoading = response is StoreReadResponse.Loading,
                folderError = old.folderError.takeUnless {
                    response is StoreReadResponse.Loading || response is StoreReadResponse.Data
                },
            )
        }
        when (response) {
            is StoreReadResponse.NoNewData,
            is StoreReadResponse.Data -> _uiState.update { old ->
                old.copy(folderContent = response.dataOrNull()?.toFolderContent())
            }

            is StoreReadResponse.Error.Exception -> {
                Timber.e(response.error)
                onLoadFailed(sectionId, userAsked, response.error.userMessage())
            }

            is StoreReadResponse.Error.Message -> {
                Timber.e(IllegalStateException(response.message))
                onLoadFailed(sectionId, userAsked, R.string.unknown_error)
            }

            else -> {
                // handled above
            }
        }
    }

    internal fun onUiEvent(event: UiEvent) {
        launch {
            when (event) {
                is UiEvent.DismissError -> setError(null)
                is UiEvent.CancelTransfer -> shownTransfer.cancel()
                is UiEvent.Refresh -> {
                    refreshRequestedByUser = reloadRequests.value + 1
                    reload()
                }
                is UiEvent.SignInClicked -> uiState.value.loginRequiredBackendId?.let {
                    _events.send(FileBrowserEvent.OpenLogin(it))
                }

                is UiEvent.DocumentClicked -> onDocumentClicked(event.item)
                is UiEvent.ResourceClicked -> onResourceClicked(event.item)
                is UiEvent.SectionClicked -> navigator.open(event.item.id)
                is UiEvent.DocumentLongClicked -> showItemActions(WikiItem.Document(event.item))
                is UiEvent.ResourceLongClicked -> showItemActions(WikiItem.Resource(event.item))
                is UiEvent.PendingClicked -> if (event.file.own) _events.send(FileBrowserEvent.OpenUploads)
                is UiEvent.SectionLongClicked -> showItemActions(WikiItem.Section(event.item))
                is UiEvent.PathItemClicked -> navigator.open(event.section.id)
                is UiEvent.NavigateUp -> navigator.goUp()

                is UiEvent.ExpandableFabItemSelected -> when (event.item.id) {
                    FileBrowserFabId.CreateDocument -> showDialog(
                        DialogState.CreateItem(NewItemKind.Document, navigator.currentSectionId.value)
                    )

                    FileBrowserFabId.CreateSection -> showDialog(
                        DialogState.CreateItem(NewItemKind.Section, navigator.currentSectionId.value)
                    )

                    FileBrowserFabId.UploadResource -> uploadResource()
                    FileBrowserFabId.FAB -> {
                        // handled internally
                    }
                }

                is UiEvent.CreateItemConfirmed -> {
                    showDialog(null)
                    createItem(event.dialog, event.name.trim())
                }

                is UiEvent.ItemActionClicked -> itemActions.onActionClicked(event.item, event.action)
                is UiEvent.MovePreviewRequested -> itemActions.previewMove(event.parentId, event.name)
                is UiEvent.MoveBackClicked -> itemActions.backToTarget()
                is UiEvent.MoveApplyClicked -> itemActions.applyMove()
                is UiEvent.BacklinkClicked -> {
                    showDialog(null)
                    _events.send(FileBrowserEvent.OpenDocumentEditor(event.documentId))
                }

                is UiEvent.DeleteConfirmed -> reportingErrors { itemActions.applyDelete() }

                is UiEvent.PinChanged -> reportingErrors { itemActions.setPinned(event.scope, event.pinned) }

                is UiEvent.OpenFolderAudienceClicked -> uiState.value.currentSectionPath.lastOrNull()?.let { open ->
                    // the dialog only needs the id and the name of the folder
                    val section = SectionData(0, open.id, open.name, emptyList(), emptyList(), emptyList())
                    itemActions.onActionClicked(WikiItem.Section(section), ItemAction.FeedAudience)
                }

                is UiEvent.AudienceChosen, UiEvent.AudiencePeopleChosen -> try {
                    if (event is UiEvent.AudienceChosen) itemActions.chooseAudience(event.choice) else itemActions.choosePeople()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e) { "Could not change the feed audience" }
                    _events.send(FileBrowserEvent.Toast(BrowserMessage.AudienceChangeFailed))
                }

                is UiEvent.DismissDialog -> itemActions.dismiss()

                is UiEvent.RetryLocalItemClicked -> {
                    showDialog(null)
                    reportingLocalErrors { ownLocalPages.retry(event.id) }
                }

                is UiEvent.ShareLocalItemClicked -> {
                    showDialog(null)
                    shareText(event.item)
                }

                is UiEvent.DiscardLocalItemConfirmed -> {
                    showDialog(null)
                    reportingLocalErrors {
                        ownLocalPages.discard(event.id).messageRes()?.let { _events.send(FileBrowserEvent.Toast(BrowserMessage.Text(it))) }
                    }
                }

                is UiEvent.TopAppBarActionClicked -> onTopAppBarActionClicked(event.action)
            }
        }
    }

    private fun StoreReadResponse<SectionData>.isAnswerFromBackend() =
        this is StoreReadResponse.NoNewData || (this is StoreReadResponse.Data && origin is StoreReadResponseOrigin.Fetcher)

    /** when it did is stored with the tree, see [DataRepository] */
    private fun onBackendAnswered() = _uiState.update { old -> old.copy(lastSync = Date(), lastSyncFailed = false) }

    private fun onLoadFailed(sectionId: String, userAsked: Boolean, @StringRes message: Int) {
        _uiState.update { old -> old.copy(lastSyncFailed = true) }
        val contentShown = uiState.value.folderContent?.sectionId == sectionId
        when (placeOfLoadFailure(contentShown, userAsked)) {
            LoadFailurePlace.InPlaceOfContent -> _uiState.update { old ->
                // the content of the last folder must not pass as this one
                old.copy(folderContent = null, folderError = message)
            }

            LoadFailurePlace.Snackbar -> setError(message, canRetry = true)
            LoadFailurePlace.Nowhere -> Unit
        }
    }

    private fun setError(@StringRes message: Int?, canRetry: Boolean = false) {
        _uiState.update { old ->
            old.copy(isLoading = false, error = message?.let { ScreenError(it, canRetry) })
        }
    }

    /** Runs what the user asked for and shows a failure on the screen */
    private suspend fun reportingErrors(block: suspend () -> Unit) {
        try {
            block()
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            Timber.e(ex)
            setError(ex.userMessage())
        }
    }

    private suspend fun onTopAppBarActionClicked(action: TopAppBarAction.FileBrowser) {
        when (action) {
            is TopAppBarAction.FileBrowser.Search -> _events.send(FileBrowserEvent.OpenSearch)
            is TopAppBarAction.FileBrowser.Uploads -> _events.send(FileBrowserEvent.OpenUploads)

            is TopAppBarAction.FileBrowser.Profile -> {
                // the account screen sends the user to the login when there is no session
                getCurrentBackendConfigFlowUseCase().first()?.let {
                    _events.send(FileBrowserEvent.OpenAccount(it.id))
                }
            }
        }
    }

    /** what goes wrong with a page or folder only this device has is its storage */
    private suspend fun reportingLocalErrors(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e)
            setError(R.string.local_page_not_stored)
        }
    }

    private suspend fun shareText(item: WikiItem) = try {
        val texts = ownLocalPages.textsOf(item.id)
        withContext(Dispatchers.IO) { editorFiles.shareTexts(item.name, texts) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e) { "Could not share the text of ${item.name}" }
        setError(R.string.local_page_share_failed)
    }

    private suspend fun showItemActions(item: WikiItem) {
        if (item is WikiItem.Section && isMissingFolder(item.id)) {
            _events.send(FileBrowserEvent.Toast(BrowserMessage.Text(R.string.local_page_missing_folder)))
            return
        }
        if (item.id in uiState.value.localItems) {
            showDialog(DialogState.LocalItemActions(item))
            return
        }
        showDialog(DialogState.ItemActions(item))
        // readers can not change it; while the role is not known, the server decides
        val audienceOfItem = when (item) {
            is WikiItem.Section -> feedAudienceActions.supported()
            is WikiItem.Document -> feedAudienceActions.pagesSupported()
            is WikiItem.Resource -> false
        }
        if (audienceOfItem && feedAudienceActions.permission.known() != false) {
            _uiState.update { old ->
                val dialog = old.currentDialogState
                if (dialog is DialogState.ItemActions && dialog.item == item) old.copy(currentDialogState = dialog.copy(feedAudience = true)) else old
            }
        }
    }

    /** the pages whose print is loading, so that a second tap does not print them twice */
    private val loadingPrints = mutableSetOf<String>()

    /** prints a page as the device has it; the dialog needs the activity, so the screen opens it */
    private suspend fun printDocument(item: WikiItem.Document) {
        showDialog(null)
        if (item.id in loadingPrints || pagePrinter.isPrinting(item.id)) return
        loadingPrints += item.id
        // loading a page that is not on the device can take a moment
        val notice = viewModelScope.launch {
            delay(PRINT_LOADING_NOTICE_MS)
            _events.send(FileBrowserEvent.Toast(BrowserMessage.Text(R.string.print_page_preparing)))
        }
        val outcome = try {
            printPage(item.id)
        } finally {
            notice.cancel()
            loadingPrints -= item.id
        }
        when (outcome) {
            is PrintPageUseCase.Outcome.Ready -> _events.send(FileBrowserEvent.Print(outcome.page))
            is PrintPageUseCase.Outcome.Failed -> _events.send(FileBrowserEvent.Toast(BrowserMessage.Text(outcome.message)))
        }
    }

    private fun showDialog(dialogState: DialogState?) {
        _uiState.update { old -> old.copy(currentDialogState = dialogState) }
    }

    /** creates it on this device, with and without a connection; the stored tree shows it at once */
    private suspend fun createItem(dialog: DialogState.CreateItem, name: String) = reportingLocalErrors {
        when (dialog.kind) {
            NewItemKind.Section -> createLocalItem(PageKind.Folder, name, dialog.sectionId)
            // and open the editor right away
            NewItemKind.Document ->
                _events.send(FileBrowserEvent.OpenDocumentEditor(createLocalItem(PageKind.Page, name, dialog.sectionId), created = true))
        }
    }

    /**
     * Keeps the stored tree up to date until cancelled, for changes made elsewhere. It only writes to the store, so the
     * open folder follows through its stream without a loading indicator, and a failure stays quiet. The audiences of the
     * folders in the feed follow too, for the marks of narrowed folders.
     */
    internal suspend fun followTreeChanges() = coroutineScope {
        launch {
            serverEvents.resyncOn(ServerEvent.TreeChanged::class).conflate().collect {
                try {
                    dataRepository.sectionStore.fresh(ROOT_SECTION_ID)
                    onBackendAnswered()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e) { "Could not follow a change of the tree" }
                }
            }
        }
        // the settings name folders by path, so a move changes them too
        serverEvents.resyncOn(ServerEvent.TreeChanged::class, ServerEvent.FeedAudiencesChanged::class).conflate()
            .collect { feedAudienceActions.current() }
    }

    private fun reload() {
        setError(null)
        reloadRequests.update { it + 1 }
    }

    private suspend fun uploadResource() {
        pendingUpload?.cancel()
        val sectionId = navigator.currentSectionId.value
        pendingUpload = launch {
            // the folder is in this wiki, also when another one is selected while the picker is open
            val wiki = boundWikis.current() ?: return@launch
            val uri = eventBusManager.observe<BusEvent.FeatureEvent.FilePickerEvent.FilePickerResult>().first().uri
                ?: return@launch
            transfer { onProgress ->
                reportingErrors {
                    // the stored tree is enough, the file goes to the server in the background
                    val tree = WikiTree(requireNotNull(withContext(Dispatchers.IO) { dataRepository.storedTree(wiki) }) { "No stored tree" })
                    val section = requireNotNull(tree.section(sectionId)) { "Unknown folder $sectionId" }
                    val target = StageTarget(
                        folderPath = tree.pathOf(section),
                        namesInFolder = section.resources.map { it.name } + section.documents.map { it.name + ".md" } +
                            section.subsections.map { it.name },
                    )
                    val result = stageFilesUseCase(wiki, target, listOf(uri), onProgress = onProgress)
                    val failure = result.failure
                    if (failure != null) setError(failure)
                    else _events.send(FileBrowserEvent.Toast(BrowserMessage.FileStaged))
                }
            }
        }
        _events.send(FileBrowserEvent.OpenResourceSelection)
    }

    private suspend fun onDocumentClicked(entity: DocumentData) {
        // while the server can't be reached, a page without a copy on this device has nothing to show
        if (uiState.value.lastSyncFailed && !entity.isOfflineAvailable &&
            withContext(Dispatchers.IO) { !localDocumentStore.contains(entity.id) }
        ) {
            _events.send(FileBrowserEvent.Toast(BrowserMessage.NotAvailableOffline))
            return
        }
        _events.send(FileBrowserEvent.OpenDocumentEditor(entity.id))
    }

    private suspend fun onResourceClicked(entity: ResourceData) {
        _events.send(FileBrowserEvent.OpenResource(entity.id))
    }

    /**
     * Runs an upload or download that shows its progress, and that the user can cancel
     *
     * @return the result, null when it was cancelled
     */
    private suspend fun <T> transfer(block: suspend (onProgress: (TransferProgress) -> Unit) -> T): T? =
        shownTransfer.track(block)

    companion object {
        /** ID of the tree root section */
        const val ROOT_SECTION_ID: String = "root"
    }
}

internal sealed class UiEvent {
    data object DismissError : UiEvent()
    data object Refresh : UiEvent()

    /** stops the upload or download that shows its progress */
    data object CancelTransfer : UiEvent()

    data class DocumentClicked(val item: DocumentData) : UiEvent()
    data class DocumentLongClicked(val item: DocumentData) : UiEvent()
    data class ResourceClicked(val item: ResourceData) : UiEvent()
    data class ResourceLongClicked(val item: ResourceData) : UiEvent()

    /** a file on its way to the server; only an own one can be acted on, on the uploads screen */
    data class PendingClicked(val file: PendingFile) : UiEvent()
    data class SectionClicked(val item: SectionData) : UiEvent()
    data class SectionLongClicked(val item: SectionData) : UiEvent()

    data class PathItemClicked(val section: SectionItem) : UiEvent()
    data object NavigateUp : UiEvent()

    data class ExpandableFabItemSelected(val item: FabConfig.Fab<FileBrowserFabId>) : UiEvent()

    data class CreateItemConfirmed(val dialog: DialogState.CreateItem, val name: String) : UiEvent()

    data class ItemActionClicked(val item: WikiItem, val action: ItemAction) : UiEvent()

    /** asks for a dry run: [parentId] null renames in place, [name] null keeps the name */
    data class MovePreviewRequested(val parentId: String?, val name: String?) : UiEvent()
    data object MoveBackClicked : UiEvent()
    data object MoveApplyClicked : UiEvent()

    data class BacklinkClicked(val documentId: String) : UiEvent()

    data object DeleteConfirmed : UiEvent()

    data class PinChanged(val scope: PinScope, val pinned: Boolean) : UiEvent()

    /** the mark of a narrowed open folder */
    data object OpenFolderAudienceClicked : UiEvent()
    data class AudienceChosen(val choice: AudienceChoice) : UiEvent()

    /** "People" in the audience sheet, which knows who to start with */
    data object AudiencePeopleChosen : UiEvent()

    data class TopAppBarActionClicked(val action: TopAppBarAction.FileBrowser) : UiEvent()

    data object DismissDialog : UiEvent()

    /** sends a page or folder again that the server refused, or creates a page again that was deleted there */
    data class RetryLocalItemClicked(val id: String) : UiEvent()
    data class ShareLocalItemClicked(val item: WikiItem) : UiEvent()
    data class DiscardLocalItemConfirmed(val id: String) : UiEvent()

    data object SignInClicked : UiEvent()
}

/** loading a page for a print says so after this long */
private const val PRINT_LOADING_NOTICE_MS = 1_000L

internal enum class ItemAction { Rename, Move, UsedBy, Pin, FeedAudience, Delete, Print, PrintFolder }

internal sealed class FileBrowserEvent {
    data object OpenSearch : FileBrowserEvent()
    data object OpenUploads : FileBrowserEvent()
    data class OpenDocumentEditor(val documentId: String, val created: Boolean = false) : FileBrowserEvent()
    data class OpenResource(val resourceId: String) : FileBrowserEvent()
    data class Toast(val message: BrowserMessage) : FileBrowserEvent()

    /** prints [page] with the system dialog, which needs the activity; the printer closes the page */
    data class Print(val page: PrintPage) : FileBrowserEvent()

    /** prints a folder with the system dialog, which needs the activity */
    data class PrintFolder(val sectionId: String, val title: String) : FileBrowserEvent()

    data class OpenAccount(val backendId: Long) : FileBrowserEvent()
    data object OpenResourceSelection : FileBrowserEvent()
    data class OpenLogin(val backendId: Long) : FileBrowserEvent()
}
