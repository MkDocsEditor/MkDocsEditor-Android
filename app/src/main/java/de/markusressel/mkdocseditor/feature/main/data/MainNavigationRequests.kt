package de.markusressel.mkdocseditor.feature.main.data

import de.markusressel.mkdocseditor.feature.editor.domain.ChangeLocation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.core.screen.ScreenKey
import cafe.adriel.voyager.navigator.Navigator
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import de.markusressel.mkdocseditor.feature.auth.common.data.AuthBackends
import de.markusressel.mkdocseditor.feature.editor.ui.compose.CodeEditorScreen
import de.markusressel.mkdocseditor.feature.history.ui.compose.HistoryScreen
import de.markusressel.mkdocseditor.feature.resource.ui.compose.ResourceScreen
import de.markusressel.mkdocseditor.feature.join.data.EditorJoin
import de.markusressel.mkdocseditor.feature.join.data.EditorJoins
import de.markusressel.mkdocseditor.feature.join.data.PendingJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Requests from flows outside the tabs (onboarding, connect and invite links, login) to show
 * a tab of the main screen
 */
@Singleton
class MainNavigationRequests @Inject constructor() {

    private val _showFileBrowser = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val showFileBrowser: SharedFlow<Unit> = _showFileBrowser.asSharedFlow()

    private val _authFlowsFinished = MutableStateFlow(0)

    /**
     * Counts the finished sign-ins. A state, not an event: the server tab may be out of
     * composition when it happens, and still has to leave its auth screens afterwards.
     */
    val authFlowsFinished: StateFlow<Int> = _authFlowsFinished.asStateFlow()

    /** after signing in to a server: its documents are what the user wants to see */
    fun showFileBrowser() {
        _authFlowsFinished.update { it + 1 }
        _showFileBrowser.tryEmit(Unit)
    }

    private val _showServers = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** the server list, which has no place in the navigation bar once a server is set up */
    val showServers: SharedFlow<Unit> = _showServers.asSharedFlow()

    fun showServers() {
        _showServers.tryEmit(Unit)
    }

    private val _sectionToShow = MutableStateFlow<String?>(null)

    /** a folder for the file browser to open. A state, because the file browser may not exist yet. */
    val sectionToShow: StateFlow<String?> = _sectionToShow.asStateFlow()

    private val _fileBrowserToRoot = MutableStateFlow<FolderRequest?>(null)

    /**
     * The screens on top of the file browser have to go, so the folder of [showSection] is not hidden behind an editor.
     * A state for the same reason as [sectionToShow], taken by the file browser's navigator, see [ShowRequestedFolder].
     */
    val fileBrowserToRoot: StateFlow<FolderRequest?> = _fileBrowserToRoot.asStateFlow()

    /** shows a folder in the file browser, also from another tab, with nothing on top of it */
    fun showSection(sectionId: String) {
        _fileBrowserToRoot.value = FolderRequest()
        _sectionToShow.value = sectionId
        _showFileBrowser.tryEmit(Unit)
    }

    fun fileBrowserAtRoot(request: FolderRequest) {
        _fileBrowserToRoot.compareAndSet(request, null)
    }

    /** not a data class: each request is a new one */
    class FolderRequest

    fun sectionShown(sectionId: String) {
        _sectionToShow.compareAndSet(sectionId, null)
    }

    private val _documentToOpen = MutableStateFlow<DocumentRequest?>(null)

    /**
     * A document for the file browser to open, from a notification. A state, because the app may just be starting,
     * and neither the main screen nor the file browser exist yet.
     */
    val documentToOpen: StateFlow<DocumentRequest?> = _documentToOpen.asStateFlow()

    /** opens [documentId] in the editor, on top of the file browser */
    /** @param change where the changes the notification was about are, see [CodeEditorScreen.change] */
    fun openDocument(documentId: String, change: ChangeLocation? = null) {
        _documentToOpen.value = DocumentRequest(documentId, change)
    }

    fun documentOpened(request: DocumentRequest) {
        _documentToOpen.compareAndSet(request, null)
    }

    /** not a data class: the same document asked for twice is two requests */
    class DocumentRequest(val documentId: String, val change: ChangeLocation? = null)

    private val _resourceToOpen = MutableStateFlow<ResourceRequest?>(null)

    /** a file to show on top of the file browser, from a link. A state for the same reason as [documentToOpen]. */
    val resourceToOpen: StateFlow<ResourceRequest?> = _resourceToOpen.asStateFlow()

    fun openResource(resourceId: String) {
        _resourceToOpen.value = ResourceRequest(resourceId)
    }

    fun resourceOpened(request: ResourceRequest) {
        _resourceToOpen.compareAndSet(request, null)
    }

    /** not a data class: the same file asked for twice is two requests */
    class ResourceRequest(val resourceId: String)

    private val _editorChange = MutableStateFlow<EditorChange?>(null)

    /**
     * A change for an editor that is open already, to go to. A state and not an event: the editor may not be in
     * composition yet.
     */
    val editorChange: StateFlow<EditorChange?> = _editorChange.asStateFlow()

    fun handChange(change: EditorChange) {
        _editorChange.value = change
    }

    /** the editor has taken [change] */
    fun changeTaken(change: EditorChange) {
        _editorChange.compareAndSet(change, null)
    }

    /** not a data class: the same change asked for twice is two requests */
    class EditorChange(val screenKey: ScreenKey, val change: ChangeLocation)

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    internal interface Accessor {
        fun mainNavigationRequests(): MainNavigationRequests
        fun pendingJoin(): PendingJoin
        fun editorJoins(): EditorJoins
        fun authBackends(): AuthBackends
        fun wikiPages(): WikiPages
    }
}

/** opens the document of a join link in the editors on top of this file browser */
@Composable
internal fun OpenJoinedDocument(navigator: Navigator) {
    val accessor = rememberMainNavigationAccessor()
    val pendingJoin = remember(accessor) { accessor.pendingJoin() }
    val target by pendingJoin.open.collectAsState()
    LaunchedEffect(target) {
        target?.let {
            pendingJoin.opened()
            val open = navigator.items.editorOf(it.documentId, accessor.authBackends().selected()?.id)
            if (open != null) {
                navigator.popUntil { screen -> screen === open }
                accessor.editorJoins().hand(EditorJoin(open.key, it.from, it.instance))
            } else {
                navigator.push(CodeEditorScreen(documentId = it.documentId, joinLink = true, joinFrom = it.from, joinInstance = it.instance))
            }
        }
    }
}

/** opens the document of a notification in the editors on top of this file browser */
@Composable
internal fun OpenRequestedDocument(navigator: Navigator) {
    val accessor = rememberMainNavigationAccessor()
    val requests = accessor.mainNavigationRequests()
    val request by requests.documentToOpen.collectAsState()
    LaunchedEffect(request) {
        request?.let {
            requests.documentOpened(it)
            val open = navigator.items.editorOf(it.documentId, accessor.authBackends().selected()?.id)
            if (open != null) {
                navigator.popUntil { screen -> screen === open }
                it.change?.let { change -> requests.handChange(MainNavigationRequests.EditorChange(open.key, change)) }
            } else {
                navigator.push(CodeEditorScreen(documentId = it.documentId, change = it.change))
            }
        }
    }
}

/** opens the file of a link on top of this file browser */
@Composable
internal fun OpenRequestedResource(navigator: Navigator) {
    val accessor = rememberMainNavigationAccessor()
    val requests = accessor.mainNavigationRequests()
    val request by requests.resourceToOpen.collectAsState()
    LaunchedEffect(request) {
        request?.let {
            requests.resourceOpened(it)
            val open = navigator.items.resourcePageOf(it.resourceId, accessor.authBackends().selected()?.id)
            if (open != null) navigator.popUntil { screen -> screen === open } else navigator.push(ResourceScreen(it.resourceId))
        }
    }
}

/** takes the screens off the file browser when a folder is to be shown, see [MainNavigationRequests.showSection] */
@Composable
internal fun ShowRequestedFolder(navigator: Navigator, requests: MainNavigationRequests = rememberMainNavigationRequests()) {
    val request by requests.fileBrowserToRoot.collectAsState()
    LaunchedEffect(request) {
        request?.let {
            requests.fileBrowserAtRoot(it)
            navigator.popAll()
        }
    }
}

/**
 * Up from a page of the wiki goes to its folder in the file browser, as Android's Up goes to the logical parent, while
 * Back goes to the previous screen. The tab the page was open in drops its pages, the dashboard with what was open
 * before them, so it does not keep a second copy of them.
 *
 * @param folderId the folder of the page, null while it is not known: then Up is Back
 */
internal fun Navigator.upToFolder(requests: MainNavigationRequests, folderId: String?) {
    if (folderId == null) {
        pop()
        return
    }
    popUntil { !it.isWikiPage() }
    requests.showSection(folderId)
}

/** the screens that show one document or file, which Up hands over to the file browser */
internal fun Screen.isWikiPage(): Boolean = this is CodeEditorScreen || this is ResourceScreen || this is HistoryScreen

/**
 * @param backendId the server of the page: another one can have a page with the same id open. A screen that does not know
 * its server yet was not shown yet, and opens in the selected one.
 * @return the editor of [documentId] nearest to the top, null if there is none
 */
internal fun List<Screen>.editorOf(documentId: String, backendId: Long?): CodeEditorScreen? =
    filterIsInstance<CodeEditorScreen>().lastOrNull { it.documentId == documentId && (it.wiki?.backendId ?: backendId) == backendId }

/** see [editorOf], for the page of a file */
internal fun List<Screen>.resourcePageOf(resourceId: String, backendId: Long?): ResourceScreen? =
    filterIsInstance<ResourceScreen>().lastOrNull { it.resourceId == resourceId && (it.wiki?.backendId ?: backendId) == backendId }

@Composable
private fun rememberMainNavigationAccessor(): MainNavigationRequests.Accessor {
    val context = LocalContext.current.applicationContext
    return remember(context) { EntryPointAccessors.fromApplication(context, MainNavigationRequests.Accessor::class.java) }
}

@Composable
internal fun rememberWikiPages(): WikiPages = rememberMainNavigationAccessor().wikiPages()

@Composable
fun rememberMainNavigationRequests(): MainNavigationRequests = rememberMainNavigationAccessor().mainNavigationRequests()
