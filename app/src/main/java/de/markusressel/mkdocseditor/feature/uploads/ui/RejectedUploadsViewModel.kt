package de.markusressel.mkdocseditor.feature.uploads.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.ajalt.timberkt.Timber
import dagger.hilt.android.lifecycle.HiltViewModel
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.domain.OwnStagedFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The files of the user the server rejected for good, until the uploads screen exists: one at a time, with a way to
 * try again or to give it up
 */
@HiltViewModel
internal class RejectedUploadsViewModel @Inject constructor(
    private val files: OwnStagedFiles,
) : ViewModel() {

    /** the files that need the user, oldest first */
    val rejected: StateFlow<List<StagedUpload>> = files.files
        .map { list -> list.filter { it.needsUser } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun retry(reservationId: String) = act("try again") { files.retry(reservationId) }

    fun discard(reservationId: String) = act("discard") { files.discard(reservationId) }

    private fun act(what: String, action: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e) { "Could not $what a rejected file" }
            }
        }
    }
}
