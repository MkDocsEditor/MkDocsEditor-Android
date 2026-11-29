package de.markusressel.mkdocseditor.feature.activity.ui

import android.content.Context
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.extensions.common.android.launch
import de.markusressel.mkdocseditor.feature.activity.domain.LoadActivityUseCase
import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedRow
import de.markusressel.mkdocseditor.feature.dashboard.domain.groupFeed
import de.markusressel.mkdocseditor.feature.dashboard.ui.changeLocation
import de.markusressel.mkdocseditor.feature.editor.domain.ChangeLocation
import de.markusressel.mkdocseditor.feature.editor.domain.WikiTreeHolder
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import de.markusressel.mkdocseditor.feature.main.data.MainNavigationRequests
import de.markusressel.mkdocsrestclient.dashboard.FeedEntryModel
import de.markusressel.mkdocsrestclient.dashboard.FeedKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import timber.log.Timber
import javax.inject.Inject

/**
 * Everything that happened in the wiki, page by page: all kinds, folders too, and pages that are gone. The dashboard
 * only shows what leads back into pages.
 */
@HiltViewModel
internal class ActivityViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val loadActivityUseCase: LoadActivityUseCase,
    private val mainNavigationRequests: MainNavigationRequests,
    private val wikiTreeHolder: WikiTreeHolder,
) : ViewModel() {

    private val _uiState = MutableStateFlow(UiState())
    val uiState = _uiState.asStateFlow()

    private val _events = Channel<ActivityEvent>(Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    private var loadJob: Job? = null

    init {
        refresh()
        launch {
            // folders are found by their path, see [target]
            if (wikiTreeHolder.tree.value == null) wikiTreeHolder.loadStored()
            wikiTreeHolder.tree.collect { tree -> _uiState.update { it.copy(tree = tree) } }
        }
    }

    fun onUiEvent(event: UiEvent) {
        when (event) {
            UiEvent.Refresh -> refresh()
            UiEvent.LoadOlder -> loadOlder()
            is UiEvent.EntryClicked -> launch { open(event.entry) }
            is UiEvent.GroupToggled -> toggle(event.row)
        }
    }

    private fun refresh() {
        loadJob?.cancel()
        loadJob = launch {
            _uiState.update { it.copy(loading = true) }
            try {
                val page = loadActivityUseCase(before = null)
                _uiState.update { it.copy(entries = page.entries, next = page.next, failed = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Could not load the activity")
                _uiState.update { it.copy(failed = true) }
            } finally {
                _uiState.update { it.copy(loading = false) }
            }
        }
    }

    private fun loadOlder() {
        val next = uiState.value.next ?: return
        if (loadJob?.isActive == true) return
        loadJob = launch {
            _uiState.update { it.copy(loadingOlder = true) }
            try {
                val page = loadActivityUseCase(before = next)
                _uiState.update { old -> old.copy(entries = (old.entries + page.entries).distinctBy { it.id }, next = page.next) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Could not load older activity")
                _events.send(ActivityEvent.Toast(context.getString(R.string.dashboard_feed_older_failed)))
            } finally {
                _uiState.update { it.copy(loadingOlder = false) }
            }
        }
    }

    private fun toggle(row: FeedRow) = _uiState.update { old ->
        val ids = row.entries.map { it.id }
        old.copy(expanded = if (old.isExpanded(row)) old.expanded - ids.toSet() else old.expanded + ids)
    }

    private suspend fun open(entry: FeedEntryModel) {
        when (val target = entry.target(uiState.value.tree)) {
            is FeedTarget.Section -> {
                mainNavigationRequests.showSection(target.sectionId)
                // the file browser is a tab below this screen
                _events.send(ActivityEvent.Close)
            }

            is FeedTarget.Document -> _events.send(ActivityEvent.OpenDocument(target.documentId, entry.changeLocation()))
            // the rows of items that are gone can not be tapped
            null -> {}
        }
    }

    /**
     * @param entries newest first
     * @param next the cursor of the older entries, null at the end
     * @param failed the newest page could not be loaded
     * @param expanded the entries of the groups the user opened, see the dashboard
     * @param tree to find folders, null while it is not known
     */
    data class UiState(
        val entries: List<FeedEntryModel> = emptyList(),
        val next: String? = null,
        val loading: Boolean = true,
        val loadingOlder: Boolean = false,
        val failed: Boolean = false,
        val expanded: Set<String> = emptySet(),
        val tree: WikiTree? = null,
    ) {
        fun opens(entry: FeedEntryModel): Boolean = entry.target(tree) != null

        /** the edits of a document folded, like on the dashboard, see [groupFeed] */
        val rows: List<FeedRow> by lazy { groupFeed(entries) }

        fun isExpanded(row: FeedRow) = row.isGroup && row.entries.any { it.id in expanded }
    }

    sealed interface UiEvent {
        data object Refresh : UiEvent
        data object LoadOlder : UiEvent
        data class EntryClicked(val entry: FeedEntryModel) : UiEvent
        data class GroupToggled(val row: FeedRow) : UiEvent
    }

    sealed interface ActivityEvent {
        data class OpenDocument(val documentId: String, val change: ChangeLocation?) : ActivityEvent
        data class Toast(val text: String) : ActivityEvent
        data object Close : ActivityEvent
    }
}

/** where an entry of the feed leads */
internal sealed interface FeedTarget {
    data class Document(val documentId: String) : FeedTarget
    data class Section(val sectionId: String) : FeedTarget
}

private const val ITEM_TYPE_SECTION = "section"

/**
 * @return null for an item that is gone. The feed names no id for folders, so they are found by their path, as the web
 * client does.
 */
internal fun FeedEntryModel.target(tree: WikiTree?): FeedTarget? = when {
    itemType != ITEM_TYPE_SECTION -> documentId?.let { FeedTarget.Document(it) }
    kind == FeedKind.DELETED -> null
    else -> (documentId ?: (tree?.itemAt(path) as? WikiItem.Section)?.id)?.let { FeedTarget.Section(it) }
}
