package de.markusressel.mkdocseditor.feature.dashboard.ui

import de.markusressel.mkdocseditor.feature.uploads.domain.UploadsBadge
import de.markusressel.mkdocseditor.feature.uploads.domain.ObserveUploadsBadgeUseCase
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import de.markusressel.mkdocseditor.feature.editor.domain.changeLocation
import de.markusressel.mkdocseditor.feature.editor.domain.ChangeLocation
import android.content.Context
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.extensions.common.android.launch
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.BackendConfig
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.SyncStatusStore
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.GetCurrentBackendConfigFlowUseCase
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.ServerEvents
import de.markusressel.mkdocseditor.feature.common.ui.compose.topbar.TopAppBarAction
import de.markusressel.mkdocseditor.feature.auth.common.domain.ObserveProfileBadgeUseCase
import de.markusressel.mkdocseditor.feature.avatar.data.ProfileBadge
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.WikiScope
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.WikiSelection
import de.markusressel.mkdocseditor.feature.dashboard.data.DashboardStore
import de.markusressel.mkdocseditor.feature.dashboard.data.FeedFilterStore
import de.markusressel.mkdocseditor.feature.dashboard.domain.FamilyPinPermission
import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedFilters
import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedRow
import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedWho
import de.markusressel.mkdocseditor.feature.dashboard.domain.LoadDashboardUseCase
import de.markusressel.mkdocseditor.feature.dashboard.domain.LoadHomePageUseCase
import de.markusressel.mkdocseditor.feature.dashboard.domain.PinOutcome
import de.markusressel.mkdocseditor.feature.dashboard.domain.SetPinUseCase
import de.markusressel.mkdocseditor.feature.dashboard.domain.groupFeed
import de.markusressel.mkdocseditor.feature.dashboard.domain.homePage
import de.markusressel.mkdocseditor.feature.editor.domain.EditorResources
import de.markusressel.mkdocseditor.feature.editor.domain.ExternalLinkOpener
import de.markusressel.mkdocseditor.feature.editor.domain.PreviewLinkTarget
import de.markusressel.mkdocseditor.feature.editor.domain.PreviewLinks
import de.markusressel.mkdocseditor.feature.editor.domain.WikiTreeHolder
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import de.markusressel.mkdocseditor.feature.main.data.MainNavigationRequests
import de.markusressel.mkdocseditor.feature.notifications.data.NotificationPermission
import de.markusressel.mkdocseditor.feature.preferences.data.KutePreferencesHolder
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWiki
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocsrestclient.dashboard.DashboardSnapshotModel
import de.markusressel.mkdocsrestclient.dashboard.FeedEntryModel
import de.markusressel.mkdocsrestclient.dashboard.FeedKind
import de.markusressel.mkdocsrestclient.dashboard.PinModel
import de.markusressel.mkdocsrestclient.dashboard.PinScope
import de.markusressel.mkdocsrestclient.dashboard.PinsModel
import de.markusressel.mkdocsrestclient.sync.events.ServerEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.Date
import javax.inject.Inject
import kotlinx.coroutines.flow.combine

/**
 * The start page: the home page of the wiki, the pinned pages and what changed lately. It shows what is stored at once
 * and updates it in the background.
 */
@HiltViewModel
internal class DashboardViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val getCurrentBackendConfigFlowUseCase: GetCurrentBackendConfigFlowUseCase,
    private val serverEvents: ServerEvents,
    private val authRepository: AuthRepository,
    private val dashboardStore: DashboardStore,
    private val feedFilterStore: FeedFilterStore,
    private val syncStatusStore: SyncStatusStore,
    private val loadDashboardUseCase: LoadDashboardUseCase,
    private val loadHomePageUseCase: LoadHomePageUseCase,
    private val setPinUseCase: SetPinUseCase,
    private val familyPinPermission: FamilyPinPermission,
    private val wikiTreeHolder: WikiTreeHolder,
    private val boundWikis: BoundWikis,
    private val wikiScope: WikiScope,
    private val externalLinkOpener: ExternalLinkOpener,
    private val mainNavigationRequests: MainNavigationRequests,
    private val notificationPermission: NotificationPermission,
    private val preferencesHolder: KutePreferencesHolder,
    private val observeProfileBadgeUseCase: ObserveProfileBadgeUseCase,
    editorResources: EditorResources,
    private val observeUploadsBadge: ObserveUploadsBadgeUseCase,
) : ViewModel() {

    private val _uiState = MutableStateFlow(UiState(feedFilters = feedFilterStore.load()))
    val uiState = _uiState.asStateFlow()

    private val _events = Channel<DashboardEvent>(Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    val previewResourceLoader = editorResources.previewResourceLoader(wikiTreeHolder.tree)

    init {
        addCloseable(editorResources)
    }

    private var olderFeed: Job? = null

    init {
        launch {
            observeProfileBadgeUseCase().collect { badge -> _uiState.update { it.copy(profileBadge = badge) } }
        }
        launch {
            observeUploadsBadge().collect { badge -> _uiState.update { it.copy(uploads = badge) } }
        }
        launch {
            if (notificationPermission.takeDashboardRequest(preferencesHolder.wikiChangeNotificationsPreference.persistedValue.value)) {
                _events.send(DashboardEvent.AskForNotifications)
            }
        }
        launch {
            // another account on the same server is another wiki too: it may not see all of what the one before saw. The
            // server is there for the first one that is set up, and for one that is removed.
            val servers = getCurrentBackendConfigFlowUseCase().map { it?.id }
            combine(servers, wikiScope.selection, ::Pair).distinctUntilChanged().collectLatest {
                olderFeed?.cancel()
                wikiTreeHolder.clear()
                _uiState.value = UiState(
                    feedFilters = uiState.value.feedFilters,
                    // have their own flows, which follow the backend too
                    profileBadge = uiState.value.profileBadge,
                    uploads = uiState.value.uploads,
                )
                // not the server of the flow, which can come after the selection
                val config = boundWikis.current()?.backend ?: return@collectLatest
                _uiState.update { it.copy(lastSync = syncStatusStore.lastSync(config.id)) }
                showStored(config)
                refreshAll()
            }
        }
        launch {
            // also a sync of the editor or the file browser, while this screen is in the back stack
            getCurrentBackendConfigFlowUseCase().distinctUntilChanged { old, new -> old?.id == new?.id }.collectLatest { config ->
                config ?: return@collectLatest
                // the stored time is in the state already, see above
                syncStatusStore.lastSyncFlow(config.id).drop(1).collect { lastSync ->
                    _uiState.update { it.copy(lastSync = lastSync, lastSyncFailed = false) }
                }
            }
        }
    }

    fun onUiEvent(event: UiEvent) {
        launch {
            when (event) {
                UiEvent.Refresh -> refreshAll(userAsked = true)
                UiEvent.LoadOlderFeed -> loadOlderFeed()
                is UiEvent.DocumentClicked -> _events.send(DashboardEvent.OpenDocument(event.documentId))
                is UiEvent.FeedEntryClicked -> openFeedEntry(event.entry)
                is UiEvent.FeedGroupToggled -> toggle(event.row)
                is UiEvent.FeedWhoChosen -> changeFilters { it.copy(who = event.who) }
                UiEvent.FeedExternalToggled -> changeFilters { it.copy(external = !it.external) }
                is UiEvent.FeedKindToggled -> changeFilters { it.toggleKind(event.kind) }
                UiEvent.ShowAllActivityClicked -> _events.send(DashboardEvent.OpenActivity)
                is UiEvent.UnpinClicked -> unpin(event.scope, event.pin)
                is UiEvent.HomePageLinkClicked -> onLinkClicked(event.href)
                is UiEvent.HomePageImageClicked -> {
                    val homePage = uiState.value.homePage as? HomePageState.Shown
                    PreviewLinks.resolveImage(wikiTreeHolder.tree.value, homePage?.documentId, event.src)
                        ?.let { _events.send(DashboardEvent.OpenResource(it)) }
                }
                is UiEvent.TopAppBarActionClicked -> when (event.action) {
                    TopAppBarAction.FileBrowser.Search -> _events.send(DashboardEvent.OpenSearch)
                    // the account screen sends the user to the login when there is no session
                    is TopAppBarAction.FileBrowser.Profile -> currentConfig()?.let { _events.send(DashboardEvent.OpenAccount(it.id)) }
                    is TopAppBarAction.FileBrowser.Uploads -> _events.send(DashboardEvent.OpenUploads)
                }
            }
        }
    }

    /**
     * Follows the changes on the server until cancelled. Each new connection loads everything again, because changes
     * get lost while there is none.
     */
    internal suspend fun followServerEvents() {
        // a new connection loads everything, the dashboard included, so it does not listen to it twice. Changes that
        // come while a refresh runs make one refresh of each kind afterwards.
        val refreshes: Flow<suspend () -> Unit> = merge(
            serverEvents.of<ServerEvent.Connected>().conflate().map { suspend { refreshAll() } },
            serverEvents.of<ServerEvent.TreeChanged>().conflate().map { suspend { refreshHomePage() } },
            serverEvents.anyOf(ServerEvent.PinsChanged::class, ServerEvent.FeedChanged::class, ServerEvent.FeedAudiencesChanged::class)
                .conflate().map { suspend { refreshDashboard() } },
        ).buffer(Channel.RENDEZVOUS)
        refreshes.collect { refresh -> refresh() }
    }

    /** an answer for the wiki the user left meanwhile changes nothing: the dashboard started over for the selected one */
    private fun updateFor(wiki: WikiSelection, change: (UiState) -> UiState) {
        if (wikiScope.selection.value == wiki) _uiState.update(change)
    }

    private suspend fun showStored(config: BackendConfig) {
        val snapshot = withContext(Dispatchers.IO) { dashboardStore.load(config.id, username(config)) }
        snapshot?.let { show(it.pins, it.feed.entries, it.feed.next) }
        showFamilyPinPermission(familyPinPermission.known())
        wikiTreeHolder.loadStored()?.let { showStoredHomePage(it) }
    }

    private suspend fun showStoredHomePage(tree: WikiTree) {
        val selected = wikiScope.selection.value
        val page = tree.homePage()
        if (page == null) {
            updateFor(selected) { it.copy(homePage = HomePageState.Missing) }
            return
        }
        val text = loadHomePageUseCase.stored(page)
        updateFor(selected) { old ->
            // a newer text from the server stays
            if (old.homePage is HomePageState.Shown && old.homePage.documentId == page.id && old.homePage.fresh) old
            else old.copy(homePage = text?.let { HomePageState.Shown(page.id, it, fresh = false) } ?: HomePageState.Unavailable(page.id))
        }
    }

    private suspend fun refreshAll(userAsked: Boolean = false) {
        _uiState.update { it.copy(loading = userAsked) }
        coroutineScope {
            // once per connection, not with every change of the pins
            launch { refreshFamilyPinPermission() }
            refreshDashboard()
            refreshHomePage()
        }
        _uiState.update { it.copy(loading = false) }
    }

    private suspend fun changeFilters(change: (FeedFilters) -> FeedFilters) {
        val filters = change(uiState.value.feedFilters)
        if (filters == uiState.value.feedFilters) return
        feedFilterStore.save(filters)
        olderFeed?.cancel()
        _uiState.update { it.copy(feedFilters = filters) }
        refreshDashboard()
    }

    private suspend fun refreshDashboard() {
        val selected = wikiScope.selection.value
        // the answer is stored for the server and account that were asked, see [BoundWiki]
        val wiki = boundWikis.current() ?: return
        val config = wiki.backend
        val account = username(config)
        val filters = uiState.value.feedFilters
        val content = try {
            loadDashboardUseCase(wiki, filters)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Could not load the dashboard")
            updateFor(selected) { it.copy(lastSyncFailed = true) }
            return
        }
        if (wikiScope.selection.value != selected || !wiki.isSelected() || username(config) != account) return
        // the user changed the filters meanwhile, and the refresh for them shows its answer
        if (uiState.value.feedFilters != filters) return
        olderFeed?.cancel()
        _uiState.update { it.copy(pinsSupported = content.pins != null, feedSupported = content.feed != null, feedFiltered = content.feedFiltered) }
        show(content.pins ?: PinsModel(), content.feed?.entries.orEmpty(), content.feed?.next)
        onBackendAnswered(config)
        val snapshot = DashboardSnapshotModel(
            pins = content.pins ?: PinsModel(),
            feed = content.feed ?: de.markusressel.mkdocsrestclient.dashboard.FeedPageModel(),
        )
        withContext(Dispatchers.IO) { dashboardStore.save(config.id, account, snapshot) }
        content.pins?.let { pins ->
            val tree = wikiTreeHolder.tree.value
            loadDashboardUseCase.keepOffline(wiki, pins) { id ->
                tree?.documentById(id)?.isOfflineAvailable == true || wiki.documents.contains(id)
            }
        }
    }

    private suspend fun refreshHomePage() {
        val selected = wikiScope.selection.value
        val tree = wikiTreeHolder.refresh() ?: return
        val page = tree.homePage()
        if (page == null) {
            updateFor(selected) { it.copy(homePage = HomePageState.Missing) }
            return
        }
        val text = loadHomePageUseCase.fresh(page)
        if (text == null) {
            // the one selected now loads its own
            if (wikiScope.selection.value == selected) showStoredHomePage(tree)
            return
        }
        updateFor(selected) { it.copy(homePage = HomePageState.Shown(page.id, text, fresh = true)) }
    }

    private fun show(pins: PinsModel, feed: List<FeedEntryModel>, next: String?) = _uiState.update {
        it.copy(familyPins = pins.family, personalPins = pins.personal, feed = feed, feedNext = next)
    }

    private fun onBackendAnswered(config: BackendConfig) {
        val now = Date()
        syncStatusStore.setLastSync(config.id, now)
        _uiState.update { it.copy(lastSync = now, lastSyncFailed = false) }
    }

    private fun loadOlderFeed() {
        val next = uiState.value.feedNext ?: return
        if (olderFeed?.isActive == true) return
        val filters = uiState.value.feedFilters
        olderFeed = launch {
            val wiki = boundWikis.current() ?: return@launch
            _uiState.update { it.copy(loadingOlder = true) }
            try {
                val page = loadDashboardUseCase.olderFeed(wiki, next, filters, uiState.value.feedFiltered)
                _uiState.update { old ->
                    // a refresh in between started the feed over
                    if (old.feedNext != next || old.feedFilters != filters) old
                    else old.copy(feed = (old.feed + page.entries).distinctBy { it.id }, feedNext = page.next)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Could not load older changes")
                _events.send(DashboardEvent.Toast(context.getString(R.string.dashboard_feed_older_failed)))
            } finally {
                _uiState.update { it.copy(loadingOlder = false) }
            }
        }
    }

    private fun toggle(row: FeedRow) = _uiState.update { old ->
        val ids = row.entries.map { it.id }
        old.copy(expandedFeedEntries = if (old.isExpanded(row)) old.expandedFeedEntries - ids.toSet() else old.expandedFeedEntries + ids)
    }

    private suspend fun openFeedEntry(entry: FeedEntryModel) {
        val documentId = entry.documentId
        when {
            documentId == null -> _events.send(DashboardEvent.Toast(context.getString(R.string.dashboard_page_gone)))
            entry.itemType == FEED_ITEM_SECTION -> mainNavigationRequests.showSection(documentId)
            else -> _events.send(DashboardEvent.OpenDocument(documentId, entry.changeLocation()))
        }
    }

    private suspend fun unpin(scope: PinScope, pin: PinModel) {
        val selected = wikiScope.selection.value
        val outcome = try {
            setPinUseCase(scope, pin.documentId, pinned = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Could not remove a pin")
            _events.send(DashboardEvent.Toast(context.getString(R.string.pin_failed)))
            return
        }
        when (outcome) {
            is PinOutcome.Changed -> updateFor(selected) { it.copy(familyPins = outcome.pins.family, personalPins = outcome.pins.personal) }
            PinOutcome.Forbidden -> {
                _events.send(DashboardEvent.Toast(context.getString(R.string.pin_for_everyone_forbidden)))
                // the role changed since it was stored, or was not known
                refreshFamilyPinPermission()
            }
        }
    }

    private suspend fun refreshFamilyPinPermission() {
        val selected = wikiScope.selection.value
        val allowed = familyPinPermission.refresh()
        if (wikiScope.selection.value == selected) showFamilyPinPermission(allowed)
    }

    /** an unknown role keeps the buttons, and the server decides */
    private fun showFamilyPinPermission(allowed: Boolean?) = _uiState.update { it.copy(mayPinForEveryone = allowed != false) }

    /** links of the home page open like those in the preview of the editor */
    private suspend fun onLinkClicked(href: String) {
        val homePage = uiState.value.homePage as? HomePageState.Shown
        when (val target = PreviewLinks.resolve(wikiTreeHolder.tree.value, homePage?.documentId, href)) {
            is PreviewLinkTarget.External -> if (!externalLinkOpener.open(target.href)) {
                _events.send(DashboardEvent.Toast(context.getString(R.string.preview_link_not_found, href)))
            }

            is PreviewLinkTarget.Document -> _events.send(DashboardEvent.OpenDocument(target.documentId))
            is PreviewLinkTarget.Section -> mainNavigationRequests.showSection(target.sectionId)
            is PreviewLinkTarget.Resource -> _events.send(DashboardEvent.OpenResource(target.resourceId))
            PreviewLinkTarget.NotFound -> _events.send(DashboardEvent.Toast(context.getString(R.string.preview_link_not_found, href)))
            null -> {}
        }
    }

    private suspend fun currentConfig(): BackendConfig? = getCurrentBackendConfigFlowUseCase().first()

    private fun username(config: BackendConfig): String? = authRepository.session(config.id)?.username

    /** what the dashboard shows of the home page of the wiki */
    sealed interface HomePageState {
        /** the wiki has no `index.md` in its top folder */
        data object Missing : HomePageState

        /** there is one, but its text is not on this device */
        data class Unavailable(val documentId: String) : HomePageState

        /** @param fresh the text came from the server just now */
        data class Shown(val documentId: String, val text: String, val fresh: Boolean) : HomePageState
    }

    /**
     * @param homePage null while the tree is not known yet
     * @param pinsSupported false for a server without pins
     * @param feedSupported false for a server without a feed
     * @param feedNext the cursor of the older changes, null when there are none
     * @param feedFilters what the user chose to see of the feed, saved on the device
     * @param feedFiltered the server takes [feedFilters]; without, the dashboard has no filters to choose
     * @param loading the user asked for a refresh and it still runs
     * @param lastSync when the server last answered
     * @param lastSyncFailed the server did not answer the last time
     * @param mayPinForEveryone false for a reader, who can not remove the pins for everyone
     * @param expandedFeedEntries the entries of the groups the user opened. A group stays open when a refresh or an
     * older page adds to it, because the entries it had are still in it.
     */
    data class UiState(
        /** the own account for the profile button */
        val profileBadge: ProfileBadge? = null,
        /** the own files that are not on the server yet, null while there are none */
        val uploads: UploadsBadge? = null,
        val homePage: HomePageState? = null,
        val familyPins: List<PinModel> = emptyList(),
        val personalPins: List<PinModel> = emptyList(),
        val pinsSupported: Boolean = true,
        val feed: List<FeedEntryModel> = emptyList(),
        val feedNext: String? = null,
        val feedSupported: Boolean = true,
        val feedFilters: FeedFilters = FeedFilters(),
        val feedFiltered: Boolean = false,
        val loadingOlder: Boolean = false,
        val loading: Boolean = false,
        val lastSync: Date? = null,
        val lastSyncFailed: Boolean = false,
        val mayPinForEveryone: Boolean = true,
        val expandedFeedEntries: Set<String> = emptySet(),
    ) {
        /** [feed] with the edits of a document folded, see [groupFeed] */
        val feedRows: List<FeedRow> by lazy { groupFeed(feed) }

        fun isExpanded(row: FeedRow) = row.isGroup && row.entries.any { it.id in expandedFeedEntries }
    }

    sealed interface UiEvent {
        data object Refresh : UiEvent
        data object LoadOlderFeed : UiEvent
        data class DocumentClicked(val documentId: String) : UiEvent
        data class FeedEntryClicked(val entry: FeedEntryModel) : UiEvent

        /** shows or hides the single edits of a group */
        data class FeedGroupToggled(val row: FeedRow) : UiEvent
        data class FeedWhoChosen(val who: FeedWho) : UiEvent
        data object FeedExternalToggled : UiEvent
        data class FeedKindToggled(val kind: String) : UiEvent
        data object ShowAllActivityClicked : UiEvent
        data class UnpinClicked(val scope: PinScope, val pin: PinModel) : UiEvent
        data class HomePageLinkClicked(val href: String) : UiEvent
        data class HomePageImageClicked(val src: String) : UiEvent
        data class TopAppBarActionClicked(val action: TopAppBarAction.FileBrowser) : UiEvent
    }

    private companion object {
        const val FEED_ITEM_SECTION = "section"
    }
}

/** an edit opens at the section it changed, other entries at the top */
internal fun FeedEntryModel.changeLocation(): ChangeLocation? =
    if (kind == FeedKind.EDITED) summary?.changeLocation() else null

internal sealed interface DashboardEvent {
    /** @param change where an edit was, for the page to open there */
    data class OpenDocument(val documentId: String, val change: ChangeLocation? = null) : DashboardEvent
    data class OpenAccount(val backendId: Long) : DashboardEvent
    data class OpenResource(val resourceId: String) : DashboardEvent
    data object OpenSearch : DashboardEvent
    data object OpenUploads : DashboardEvent
    data object OpenActivity : DashboardEvent
    data class Toast(val text: String) : DashboardEvent

    /** the first time the dashboard shows, see [NotificationPermission.takeDashboardRequest] */
    data object AskForNotifications : DashboardEvent
}
