package de.markusressel.mkdocseditor.feature.resource.ui

import de.markusressel.mkdocsrestclient.sync.events.ServerEvent
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.kittinunf.fuel.core.FuelError
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.extensions.common.android.launch
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.ServerEvents
import de.markusressel.mkdocseditor.feature.common.data.TransferProgress
import de.markusressel.mkdocseditor.feature.common.ui.ShownTransfer
import de.markusressel.mkdocseditor.feature.common.ui.userMessage
import de.markusressel.mkdocseditor.feature.editor.domain.WikiTreeHolder
import de.markusressel.mkdocseditor.feature.filebrowser.data.DataRepository
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.DeleteItemUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.DownloadResourceUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.GetBacklinksUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.LoadWikiTreeUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.MoveItemUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase.ShareFileUseCase
import de.markusressel.mkdocseditor.feature.filebrowser.ui.DialogSlot
import de.markusressel.mkdocseditor.feature.filebrowser.ui.DialogState
import de.markusressel.mkdocseditor.feature.filebrowser.ui.ItemAction
import de.markusressel.mkdocseditor.feature.filebrowser.ui.ItemActions
import de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.dialog.text
import de.markusressel.mkdocseditor.feature.model.domain.MAX_MODEL_BYTES
import de.markusressel.mkdocseditor.feature.model.domain.MAX_MODEL_TRIANGLES
import de.markusressel.mkdocseditor.feature.model.domain.StlMesh
import de.markusressel.mkdocseditor.feature.model.ui.compose.ModelView
import de.markusressel.mkdocseditor.feature.model.domain.StlParser
import de.markusressel.mkdocseditor.feature.model.domain.LoadServerModelUseCase
import de.markusressel.mkdocseditor.feature.model.domain.ServerModel
import de.markusressel.mkdocseditor.feature.model.domain.isOpenScad
import de.markusressel.mkdocseditor.feature.resource.domain.FindMovedResourceUseCase
import de.markusressel.mkdocseditor.feature.resource.domain.MAX_SVG_BYTES
import de.markusressel.mkdocseditor.feature.resource.domain.MAX_TEXT_PREVIEW_BYTES
import de.markusressel.mkdocseditor.feature.resource.domain.PreviewKind
import de.markusressel.mkdocseditor.feature.resource.domain.ResourceLookup
import de.markusressel.mkdocseditor.feature.resource.domain.TextPreview
import de.markusressel.mkdocseditor.feature.resource.domain.lookUpResource
import de.markusressel.mkdocseditor.feature.resource.domain.previewKindOf
import de.markusressel.mkdocseditor.feature.resource.domain.textPreviewOf
import de.markusressel.mkdocseditor.feature.resource.domain.version
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocsrestclient.reference.BacklinkModel
import de.markusressel.mkdocsrestclient.reference.isUnsupportedEndpoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.nio.file.Files
import java.nio.file.Path
import javax.inject.Inject
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async

/**
 * The page of a file of the wiki: its preview, facts, the pages that use it, and what can be done with it. The page
 * follows the file through the tree: a new version loads again, a move goes to its new id.
 */
@HiltViewModel
internal class ResourceViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val wikiTreeHolder: WikiTreeHolder,
    private val serverEvents: ServerEvents,
    private val findMovedResourceUseCase: FindMovedResourceUseCase,
    private val downloadResourceUseCase: DownloadResourceUseCase,
    private val shareFileUseCase: ShareFileUseCase,
    private val getBacklinksUseCase: GetBacklinksUseCase,
    private val loadServerModelUseCase: LoadServerModelUseCase,
    loadWikiTreeUseCase: LoadWikiTreeUseCase,
    dataRepository: DataRepository,
    wikis: BoundWikis,
) : ViewModel() {

    // the stored tree comes first, and must not count as the newest
    private val _uiState = MutableStateFlow(UiState(refreshing = true))
    val uiState = _uiState.asStateFlow()

    private val _events = Channel<ResourceEvent>(Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    /** the id of the file; it changes when the file moves */
    private val resourceId = MutableStateFlow<String?>(null)

    /** the tree came from the server, not only from the store */
    private val treeIsFresh = MutableStateFlow(false)

    /** the downloaded file, for the other apps */
    private var file: Pair<String, Path>? = null

    /** opening the file in another app, before the preview downloaded it */
    private val shownTransfer = ShownTransfer(viewModelScope) { change ->
        _uiState.update { old -> old.copy(transfer = change(old.transfer)) }
    }

    private val previews = ResourcePreviews(
        state = _uiState,
        downloadFile = { resource, orStored, onProgress ->
            downloadResourceUseCase(resource.id, resource.name, resource.modtime, onProgress, orStored)
        },
        loadServerModel = { loadServerModelUseCase(it) },
        onDownloaded = { resource, path -> file = resource.id to path },
    )

    /** the wiki of the file: it is moved and deleted there, also when another one with a file of the same id is selected */
    private val openedIn = viewModelScope.async(start = CoroutineStart.LAZY) { wikis.current() }

    private val deleteItem = DeleteItemUseCase({ openedIn.await() }, dataRepository)

    private val itemActions = ItemActions(
        state = DialogSlot({ _uiState.value.dialog }) { change ->
            _uiState.update { it.copy(dialog = change(it.dialog)) }
        },
        moveItem = MoveItemUseCase.of { openedIn.await() },
        getBacklinks = { getBacklinksUseCase(it) },
        loadTree = { loadWikiTreeUseCase() },
        showMessage = { _events.send(ResourceEvent.Toast(it.text(context))) },
        // a move gives the file a new id, the newer tree leads to it
        reload = { launch { refreshTree() } },
        deleteItem = { item, force, seen -> deleteItem(item, force, seen) },
        onDeleted = { _events.send(ResourceEvent.Close) },
    )

    fun initialize(resourceId: String) {
        if (this.resourceId.value != null) return
        this.resourceId.value = resourceId
        openedIn.start()
        launch {
            wikiTreeHolder.loadStored()
            refreshTree()
        }
        launch { followTree() }
        launch { loadPreviews() }
        launch { loadBacklinks() }
    }

    /** the server of the file, null without one */
    suspend fun backendId(): Long? = openedIn.await()?.backendId

    /** keeps the tree up to date until cancelled, while the page is visible */
    suspend fun followTreeChanges() {
        serverEvents.resyncOn(ServerEvent.TreeChanged::class).conflate().collect { refreshTree() }
    }

    private suspend fun refreshTree() {
        _uiState.update { it.copy(refreshing = true) }
        val fresh = wikiTreeHolder.refresh()
        if (fresh != null) treeIsFresh.value = true
        _uiState.update { it.copy(refreshing = false) }
    }

    private suspend fun followTree() {
        combine(resourceId.filterNotNull(), wikiTreeHolder.tree, treeIsFresh, _uiState.map { it.refreshing }) { id, tree, fresh, refreshing ->
            // offline, the stored tree is the newest there is
            id to lookUpResource(tree, id, fresh = fresh || (tree != null && !refreshing))
        }.distinctUntilChanged().collect { (id, lookup) ->
            if (lookup is ResourceLookup.Missing) {
                val newId = findMovedResourceUseCase(id)
                if (newId != null && newId != id) {
                    resourceId.value = newId
                    return@collect
                }
            }
            _uiState.update { it.copy(lookup = lookup) }
        }
    }

    private suspend fun loadPreviews() {
        previews.follow(_uiState.map { (it.lookup as? ResourceLookup.Found)?.resource }.filterNotNull())
    }


    private suspend fun loadBacklinks() {
        _uiState.map { (it.lookup as? ResourceLookup.Found)?.resource }
            .filterNotNull()
            .distinctUntilChanged { old, new -> old.id == new.id }
            .collect { resource ->
                _uiState.update { it.copy(usedBy = UsedBy.Loading) }
                val usedBy = getBacklinksUseCase(WikiItem.Resource(resource)).fold(
                    onSuccess = { UsedBy.Loaded(it) },
                    onFailure = { e ->
                        Timber.w(e, "Could not load what uses the file")
                        if ((e as? FuelError)?.isUnsupportedEndpoint() == true) UsedBy.Unsupported else UsedBy.Failed(e.userMessage())
                    },
                )
                _uiState.update { it.copy(usedBy = usedBy) }
            }
    }

    fun onUiEvent(event: UiEvent) {
        launch {
            when (event) {
                UiEvent.OpenWithClicked -> withFile { path ->
                    try {
                        shareFileUseCase.openWith(path)
                    } catch (e: ActivityNotFoundException) {
                        _events.send(ResourceEvent.Toast(context.getString(R.string.resource_no_app)))
                    }
                }

                UiEvent.ShareClicked -> withFile { shareFileUseCase.send(it) }
                UiEvent.CopyPathClicked -> (uiState.value.lookup as? ResourceLookup.Found)?.let { copy(it.path) }
                UiEvent.ResetViewClicked -> _uiState.update { it.copy(resetKey = it.resetKey + 1) }
                UiEvent.CancelTransfer -> shownTransfer.cancel()
                is UiEvent.ActionClicked -> found()?.let { itemActions.onActionClicked(WikiItem.Resource(it), event.action) }
                is UiEvent.MovePreviewRequested -> itemActions.previewMove(event.parentId, event.name)
                UiEvent.MoveBackClicked -> itemActions.backToTarget()
                UiEvent.MoveApplyClicked -> itemActions.applyMove()
                UiEvent.DeleteConfirmed -> reportingErrors { itemActions.applyDelete() }
                UiEvent.DismissDialog -> itemActions.dismiss()
                is UiEvent.DocumentClicked -> {
                    itemActions.dismiss()
                    _events.send(ResourceEvent.OpenDocument(event.documentId))
                }
            }
        }
    }

    /** @return the id of the folder of the file, null while it is not known; Up goes there */
    fun folderOfResource(): String? {
        val id = resourceId.value ?: return null
        return wikiTreeHolder.tree.value?.parentOfResource(id)?.id
    }

    private fun found(): ResourceData? = (uiState.value.lookup as? ResourceLookup.Found)?.resource

    /** runs [block] with the downloaded file, and downloads it first when the preview did not */
    private suspend fun withFile(block: suspend (Path) -> Unit) {
        val resource = found() ?: return
        // the kept file may have been dropped to stay within the space for files meanwhile
        val path = file?.takeIf { it.first == resource.id && withContext(Dispatchers.IO) { Files.isRegularFile(it.second) } }?.second ?: run {
            shownTransfer.track { onProgress -> downloadResourceUseCase(resource.id, resource.name, resource.modtime, onProgress) }
        }
        if (path == null) return
        reportingErrors { block(path) }
    }

    private suspend fun reportingErrors(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e)
            _events.send(ResourceEvent.Toast(context.getString(e.userMessage())))
        }
    }

    private fun copy(text: String) {
        // Android shows that something was copied
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(text, text))
    }

    /**
     * @param lookup where the file is; the page shows "not found" when it is [ResourceLookup.Missing]
     * @param refreshing a newer tree is on the way
     * @param previewProgress the download of the preview, while it runs
     * @param transfer a download for another app, which the user can cancel
     * @param resetKey shows the whole 3D model again when it changes
     * @param failedUpdate why a new version of the shown 3D model could not be shown; the old one stays
     * @param modelView where the user looks at the 3D model from, kept for its new versions
     */
    data class UiState(
        val lookup: ResourceLookup = ResourceLookup.Pending,
        val refreshing: Boolean = false,
        val preview: Preview = Preview.None,
        val previewProgress: TransferProgress? = null,
        val usedBy: UsedBy = UsedBy.Loading,
        val dialog: DialogState? = null,
        val transfer: TransferProgress? = null,
        val resetKey: Int = 0,
        val failedUpdate: Preview? = null,
        val modelView: ModelView = ModelView(),
    )

    sealed interface Preview {
        /** nothing to show, or not loaded yet */
        data object None : Preview
        data object Loading : Preview
        data object Failed : Preview

        /** too large to show here, another app can still open it */
        data object TooLarge : Preview
        data class Image(val file: Path) : Preview
        data class Svg(val markup: String) : Preview
        data class Pdf(val file: Path) : Preview
        data class Text(val text: TextPreview) : Preview
        data class Model(val mesh: StlMesh) : Preview

        /** the server could not render the model, [message] says why */
        data class RenderFailed(val message: String) : Preview
    }

    sealed interface UsedBy {
        data object Loading : UsedBy
        data class Loaded(val backlinks: List<BacklinkModel>) : UsedBy

        /** the server is too old to know */
        data object Unsupported : UsedBy
        data class Failed(@param:StringRes val message: Int) : UsedBy
    }

    sealed interface UiEvent {
        data object OpenWithClicked : UiEvent
        data object ShareClicked : UiEvent
        data object CopyPathClicked : UiEvent
        data object ResetViewClicked : UiEvent
        data object CancelTransfer : UiEvent
        data class ActionClicked(val action: ItemAction) : UiEvent
        data class MovePreviewRequested(val parentId: String?, val name: String?) : UiEvent
        data object MoveBackClicked : UiEvent
        data object MoveApplyClicked : UiEvent
        data object DeleteConfirmed : UiEvent
        data object DismissDialog : UiEvent
        data class DocumentClicked(val documentId: String) : UiEvent
    }

    sealed interface ResourceEvent {
        data class OpenDocument(val documentId: String) : ResourceEvent
        data class Toast(val text: String) : ResourceEvent
        data object Close : ResourceEvent
    }
}
