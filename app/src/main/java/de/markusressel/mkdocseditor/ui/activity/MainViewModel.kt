package de.markusressel.mkdocseditor.ui.activity

import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import de.markusressel.mkdocseditor.extensions.common.android.launch
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.BackendConfig
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.GetCurrentBackendConfigFlowUseCase
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.GetInitialTabUseCase
import de.markusressel.mkdocseditor.feature.join.data.PendingJoin
import de.markusressel.mkdocseditor.feature.main.data.MainNavigationRequests
import de.markusressel.mkdocseditor.feature.main.ui.NavItem
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import javax.inject.Inject

sealed class SnackbarData {

    /** the server rejected the session; local edits are kept */
    data class SignedOut(val backendId: Long) : SnackbarData()

    /** a short note without an action */
    data class Message(val text: String) : SnackbarData()

    /** the server text replaced the local edits, which could not be rebased; [text] is the replaced local text */
    data class LocalEditsKeptAside(val text: String) : SnackbarData() {
        // a whole page does not belong in a log
        override fun toString() = "LocalEditsKeptAside(${text.length} characters)"
    }
}

/**
 * The tabs in the navigation bar. The server list is only there before the first server is set up: later it is rarely
 * needed, and opens from the profile, see [MainNavigationRequests.showServers].
 */
internal fun navItemsFor(hasBackend: Boolean): List<NavItem> = if (hasBackend) {
    listOf(NavItem.Dashboard, NavItem.FileBrowser, NavItem.Settings, NavItem.About)
} else {
    listOf(NavItem.BackendSelection, NavItem.Settings, NavItem.About)
}

internal data class UiState(

    val bottomBarNavItems: List<NavItem> = navItemsFor(hasBackend = true),

    val snackbar: SnackbarData? = null,

    val initialTab: NavItem,
)

internal sealed class UiEvent {}

@HiltViewModel
internal class MainViewModel @Inject constructor(
    private val getInitialTabUseCase: GetInitialTabUseCase,
    private val getCurrentBackendConfigFlowUseCase: GetCurrentBackendConfigFlowUseCase,
    private val mainNavigationRequests: MainNavigationRequests,
    private val pendingJoin: PendingJoin,
) : ViewModel() {

    private val _uiState = runBlocking {
        MutableStateFlow(
            UiState(
                bottomBarNavItems = navItemsFor(hasBackend = true),
                initialTab = getInitialTabUseCase(),
            )
        )
    }

    internal val uiState = _uiState.asStateFlow()

    private val _fileBrowserRequests = Channel<Unit>(Channel.BUFFERED)

    /**
     * Switches to the file browser, see [MainNavigationRequests]. An event, not a state: the view model outlives a
     * rotation, and a state would switch to the file browser again in the new activity.
     */
    internal val fileBrowserRequests: Flow<Unit> = _fileBrowserRequests.receiveAsFlow()

    /** switches to the server list, see [MainNavigationRequests.showServers] */
    internal val serverListRequests: Flow<Unit> = mainNavigationRequests.showServers

    init {
        launch {
            getCurrentBackendConfigFlowUseCase().collect {
                updateNavItems(it)
            }
        }
        launch {
            mainNavigationRequests.showFileBrowser.collect {
                // the nav items must include the file browser before it is selected
                val config = getCurrentBackendConfigFlowUseCase().first()
                config?.let { updateNavItems(it) }
                _fileBrowserRequests.send(Unit)
                // signed in now: this is the moment a join link was waiting for
                config?.let { pendingJoin.release(it.id) }
            }
        }
        launch {
            // a document from a notification or a link, a file or folder from a link: states, so a request made before
            // this view model existed (a link that started the app) still switches to the file browser
            merge(
                mainNavigationRequests.documentToOpen.filterNotNull(),
                mainNavigationRequests.resourceToOpen.filterNotNull(),
                mainNavigationRequests.sectionToShow.filterNotNull(),
            ).collect {
                getCurrentBackendConfigFlowUseCase().first()?.let { config -> updateNavItems(config) }
                _fileBrowserRequests.send(Unit)
            }
        }
    }

    private suspend fun updateNavItems(backendConfig: BackendConfig?) {
        val newNavItems = navItemsFor(hasBackend = backendConfig != null)
        _uiState.update { old ->
            old.copy(
                bottomBarNavItems = newNavItems,
                initialTab = getInitialTabUseCase(),
            )
        }
    }

}