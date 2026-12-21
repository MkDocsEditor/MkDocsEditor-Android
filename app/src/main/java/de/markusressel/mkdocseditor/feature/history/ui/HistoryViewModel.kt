package de.markusressel.mkdocseditor.feature.history.ui

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.kittinunf.result.Result
import dagger.hilt.android.lifecycle.HiltViewModel
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.extensions.common.android.launch
import de.markusressel.mkdocseditor.feature.common.ui.userMessage
import de.markusressel.mkdocseditor.feature.editor.domain.ChangeLocation
import de.markusressel.mkdocseditor.feature.history.domain.changeLocation
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocsrestclient.MkDocsRestClient
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.history.DiffHunkModel
import de.markusressel.mkdocsrestclient.history.HistoryEntryModel
import de.markusressel.mkdocsrestclient.history.RevertErrorModel
import de.markusressel.mkdocsrestclient.history.SectionNotFoundModel
import de.markusressel.mkdocsrestclient.history.SectionRestoreErrorModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import timber.log.Timber
import javax.inject.Inject
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async

/**
 * The revision history of a document: who changed what and when, newest first. An entry opens to the diff of its
 * commit, a hunk of it opens the editor there, and editors can bring back the text of an entry.
 */
@HiltViewModel
internal class HistoryViewModel(
    /** the wiki selected when the screen opens */
    openedIn: suspend () -> Wiki,
) : ViewModel() {

    // without a server its requests fail as not configured
    @Inject
    constructor(wikis: BoundWikis) : this(openedIn = { wikis.current()?.let { Wiki(it.backendId, it.client) } ?: Wiki(null, MkDocsRestClient()) })

    internal class Wiki(val backendId: Long?, val client: IMkDocsRestClient)

    /** the revisions stay those of this wiki, also when another one with a page of the same id is selected meanwhile */
    private val wiki = viewModelScope.async(start = CoroutineStart.LAZY) { openedIn() }

    private suspend fun client(): IMkDocsRestClient = wiki.await().client

    private val _uiState = MutableStateFlow(UiState())
    internal val uiState = _uiState.asStateFlow()

    private val _events = Channel<HistoryEvent>(Channel.BUFFERED)
    internal val events = _events.receiveAsFlow()

    private var documentId: String? = null
    private var canCheckRevert = false

    /** the server of the document, null without one */
    internal suspend fun backendId(): Long? = wiki.await().backendId

    fun initialize(
        documentId: String,
        canRestore: Boolean,
        canRevert: Boolean = false,
        canRestoreSection: Boolean = false,
        canCheckRevert: Boolean = false,
    ) {
        if (this.documentId != null) return
        this.documentId = documentId
        wiki.start()
        this.canCheckRevert = canCheckRevert
        _uiState.update { it.copy(canRestore = canRestore, canRevert = canRevert, canRestoreSection = canRestoreSection) }
        launch { load() }
    }

    fun onUiEvent(event: UiEvent) {
        when (event) {
            is UiEvent.RetryClicked -> launch { load() }
            is UiEvent.EntryClicked -> onEntryClicked(event.revision)
            is UiEvent.HunkClicked -> launch { _events.send(HistoryEvent.OpenInEditor(event.hunk.changeLocation())) }
            is UiEvent.RestoreClicked -> _uiState.update { it.copy(confirm = Confirm.Restore(event.entry)) }
            is UiEvent.UndoClicked -> _uiState.update { it.copy(confirm = Confirm.Undo(event.entry)) }
            is UiEvent.RestoreSectionClicked -> event.hunk.heading?.let { heading ->
                val section = Section(heading, event.hunk.headingOccurrence.coerceAtLeast(1))
                _uiState.update { it.copy(confirm = Confirm.RestoreSection(event.entry, section)) }
            }
            is UiEvent.ConfirmDismissed -> _uiState.update { it.copy(confirm = null) }
            is UiEvent.Confirmed -> when (val confirm = uiState.value.confirm) {
                is Confirm.Restore -> launch { restore(confirm.entry) }
                is Confirm.Undo -> launch { undo(confirm.entry) }
                is Confirm.RestoreSection -> launch { restoreSection(confirm.entry, confirm.section) }
                null -> Unit
            }
            is UiEvent.BackClicked -> launch { _events.send(HistoryEvent.Close) }
        }
    }

    private suspend fun load() {
        val documentId = documentId ?: return
        _uiState.update { it.copy(loading = true, problem = null) }
        when (val result = client().getDocumentHistory(documentId)) {
            // diffs stay: a revision never changes, but a new entry moves the parent of none of the old ones
            // an undo or restore changed the text, so what could be undone is asked again
            is Result.Success -> {
                _uiState.update { it.copy(loading = false, entries = result.value, undoChecks = emptyMap()) }
                uiState.value.expanded?.let { checkUndo(it) }
            }
            is Result.Failure -> {
                Timber.w(result.error, "history of %s", documentId)
                _uiState.update { it.copy(loading = false, problem = result.error.userMessage()) }
            }
        }
    }

    private fun onEntryClicked(revision: String) {
        if (uiState.value.expanded == revision) {
            _uiState.update { it.copy(expanded = null) }
            return
        }
        _uiState.update { it.copy(expanded = revision) }
        if (uiState.value.diffs[revision] !is DiffState.Loaded) launch { loadDiff(revision) }
        launch { checkUndo(revision) }
    }

    /**
     * Asks whether the change of an entry can be undone, each time it opens: others may have edited the page since.
     * The oldest entry created the page and is not asked about.
     */
    private suspend fun checkUndo(revision: String) {
        val documentId = documentId ?: return
        if (!canCheckRevert || !uiState.value.canRevert || uiState.value.entries.lastOrNull()?.revision == revision) return
        setUndoCheck(revision, UndoCheck.Checking)
        val check = when (val result = client().checkDocumentRevert(documentId, revision)) {
            is Result.Success -> when {
                result.value.possible -> UndoCheck.Possible
                result.value.code == RevertErrorModel.CONFLICT -> UndoCheck.Conflict(result.value.details?.headings.orEmpty())
                result.value.code == RevertErrorModel.NOTHING_TO_REVERT -> UndoCheck.Gone
                // a reason this app doesn't know yet: the undo itself tells
                else -> UndoCheck.Possible
            }
            is Result.Failure -> {
                // the undo itself still says why it fails
                Timber.w(result.error, "revert check of %s at %s", documentId, revision)
                UndoCheck.Possible
            }
        }
        setUndoCheck(revision, check)
    }

    private fun setUndoCheck(revision: String, check: UndoCheck) =
        _uiState.update { it.copy(undoChecks = it.undoChecks + (revision to check)) }

    /** the diff of a commit is the one from the entry below it, the commit before on this file */
    private suspend fun loadDiff(revision: String) {
        val documentId = documentId ?: return
        val entries = uiState.value.entries
        val index = entries.indexOfFirst { it.revision == revision }
        if (index < 0) return
        val parent = entries.getOrNull(index + 1)
        if (parent == null) {
            setDiff(revision, DiffState.FirstVersion)
            return
        }
        setDiff(revision, DiffState.Loading)
        when (val result = client().getDocumentRevisionDiffHunks(documentId, from = parent.revision, to = revision)) {
            is Result.Success -> setDiff(revision, DiffState.Loaded(result.value.hunks))
            is Result.Failure -> {
                Timber.w(result.error, "diff of %s at %s", documentId, revision)
                setDiff(revision, DiffState.Failed(result.error.userMessage()))
            }
        }
    }

    private fun setDiff(revision: String, diff: DiffState) = _uiState.update { it.copy(diffs = it.diffs + (revision to diff)) }

    private suspend fun restore(entry: HistoryEntryModel) {
        val documentId = documentId ?: return
        _uiState.update { it.copy(confirm = null, working = true) }
        val result = client().restoreDocumentRevision(documentId, entry.revision)
        _uiState.update { it.copy(working = false) }
        when (result) {
            is Result.Success -> {
                _events.send(HistoryEvent.Message(R.string.history_restored))
                load()
            }
            is Result.Failure -> {
                Timber.w(result.error, "restore of %s to %s", documentId, entry.revision)
                _events.send(HistoryEvent.Message(result.error.userMessage()))
            }
        }
    }

    /** Sets one section of the page to its text in [entry]; the rest of the page stays */
    private suspend fun restoreSection(entry: HistoryEntryModel, section: Section) {
        val documentId = documentId ?: return
        _uiState.update { it.copy(confirm = null, working = true) }
        val result = client().restoreDocumentSection(documentId, entry.revision, section.heading, section.occurrence)
        _uiState.update { it.copy(working = false) }
        when (result) {
            is Result.Success -> {
                _events.send(HistoryEvent.Message(R.string.history_section_restored))
                load()
            }
            is Result.Failure -> {
                val error = SectionRestoreErrorModel.parse(result.error.response.data)
                val message = if (error?.code == SectionRestoreErrorModel.SECTION_NOT_FOUND) {
                    HistoryEvent.SectionMissing(section.heading, inRevision = error.details?.missingIn == SectionNotFoundModel.REVISION)
                } else {
                    Timber.w(result.error, "restore of a section of %s to %s", documentId, entry.revision)
                    HistoryEvent.Message(result.error.userMessage())
                }
                _events.send(message)
            }
        }
    }

    /** Undoes the changes of one entry; later changes stay. A conflict or a change that is gone changes nothing. */
    private suspend fun undo(entry: HistoryEntryModel) {
        val documentId = documentId ?: return
        _uiState.update { it.copy(confirm = null, working = true) }
        val result = client().revertDocumentRevision(documentId, entry.revision)
        _uiState.update { it.copy(working = false) }
        when (result) {
            is Result.Success -> {
                _events.send(HistoryEvent.Message(R.string.history_undone))
                load()
            }
            is Result.Failure -> {
                val error = RevertErrorModel.parse(result.error.response.data)
                val message = when (error?.code) {
                    RevertErrorModel.CONFLICT -> HistoryEvent.UndoConflict(error.details?.headings.orEmpty())
                    RevertErrorModel.NOTHING_TO_REVERT -> HistoryEvent.Message(R.string.history_undo_nothing)
                    else -> {
                        Timber.w(result.error, "revert of %s at %s", documentId, entry.revision)
                        HistoryEvent.Message(result.error.userMessage())
                    }
                }
                _events.send(message)
            }
        }
    }

    /** an action that waits for the user to confirm it */
    internal sealed interface Confirm {
        val entry: HistoryEntryModel

        /** the text of the page becomes the one of [entry] */
        data class Restore(override val entry: HistoryEntryModel) : Confirm

        /** the changes of [entry] are taken back */
        data class Undo(override val entry: HistoryEntryModel) : Confirm

        /** one section of the page becomes the one of [entry] */
        data class RestoreSection(override val entry: HistoryEntryModel, val section: Section) : Confirm
    }

    /** a section of the page: its heading, the [occurrence]th one with this text */
    internal data class Section(val heading: String, val occurrence: Int)

    /** whether the change of an entry can be undone now */
    internal sealed interface UndoCheck {
        data object Checking : UndoCheck
        data object Possible : UndoCheck

        /** undone already, or edited away by hand */
        data object Gone : UndoCheck

        /** later changes in these sections are in the way, null for the part above the first heading */
        data class Conflict(val headings: List<String?>) : UndoCheck
    }

    internal sealed interface DiffState {
        data object Loading : DiffState
        data class Loaded(val hunks: List<DiffHunkModel>) : DiffState
        data class Failed(@param:StringRes val message: Int) : DiffState

        /** the commit that added the file has nothing to compare with */
        data object FirstVersion : DiffState
    }

    /**
     * @param expanded the revision whose diff is shown
     * @param diffs by revision
     * @param confirm the action the user is asked to confirm
     * @param working a restore or undo is on its way
     */
    internal data class UiState(
        val loading: Boolean = true,
        val entries: List<HistoryEntryModel> = emptyList(),
        @param:StringRes val problem: Int? = null,
        val expanded: String? = null,
        val diffs: Map<String, DiffState> = emptyMap(),
        val canRestore: Boolean = false,
        val canRevert: Boolean = false,
        val canRestoreSection: Boolean = false,
        /** by revision; without an entry the undo is offered and tells itself whether it worked */
        val undoChecks: Map<String, UndoCheck> = emptyMap(),
        val confirm: Confirm? = null,
        val working: Boolean = false,
    )

    internal sealed interface UiEvent {
        data object RetryClicked : UiEvent
        data class EntryClicked(val revision: String) : UiEvent
        data class HunkClicked(val hunk: DiffHunkModel) : UiEvent
        data class RestoreClicked(val entry: HistoryEntryModel) : UiEvent
        data class UndoClicked(val entry: HistoryEntryModel) : UiEvent
        data class RestoreSectionClicked(val entry: HistoryEntryModel, val hunk: DiffHunkModel) : UiEvent
        data object ConfirmDismissed : UiEvent
        data object Confirmed : UiEvent
        data object BackClicked : UiEvent
    }

    internal sealed interface HistoryEvent {
        data class OpenInEditor(val change: ChangeLocation) : HistoryEvent
        data class Message(@param:StringRes val text: Int) : HistoryEvent

        /** later changes in these sections are in the way, null for the part above the first heading */
        data class UndoConflict(val headings: List<String?>) : HistoryEvent
        /** the section is not in the text of the entry, or with [inRevision] false, not in the page anymore */
        data class SectionMissing(val heading: String, val inRevision: Boolean) : HistoryEvent
        data object Close : HistoryEvent
    }
}
