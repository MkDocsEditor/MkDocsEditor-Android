package de.markusressel.mkdocseditor.feature.editor.ui

import de.markusressel.mkdocseditor.feature.editor.ui.CodeEditorViewModel.Companion.editing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Ends the edit mode when the page can't be edited any more. While only the document is missing, because another editor has
 * it, the edit mode pauses: the editor and its toolbar stay but take no input, and it goes on with the document. See
 * [DocumentSession.waitsForDocument].
 *
 * @param disableEditMode ends the edit mode for good
 */
internal class EditModePause(
    private val session: DocumentSession,
    private val uiState: MutableStateFlow<CodeEditorViewModel.UiState>,
    private val disableEditMode: () -> Unit,
) {
    private var paused = false

    fun start(scope: CoroutineScope) {
        scope.launch {
            session.editable.collect { editable ->
                val state = uiState.value
                if (editable) {
                    // the user can have ended the edit mode meanwhile
                    if (paused && state.editModeOpening) uiState.update { it.editing() }
                    paused = false
                } else if (state.editModeActive) {
                    if (session.waitsForDocument.value) {
                        paused = true
                        uiState.update { it.copy(editModeActive = false, editModeOpening = true) }
                    } else {
                        disableEditMode()
                    }
                }
                uiState.update { it.copy(canEdit = editable) }
            }
        }

        scope.launch {
            // the page only comes up when the edit mode will not open after all
            session.openingFailures.collect {
                if (uiState.value.editModeOpening && !session.editable.value) disableEditMode()
            }
        }
    }
}
