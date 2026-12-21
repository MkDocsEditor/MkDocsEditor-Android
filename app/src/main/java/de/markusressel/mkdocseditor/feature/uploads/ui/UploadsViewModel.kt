package de.markusressel.mkdocseditor.feature.uploads.ui

import android.content.Context
import android.net.Uri
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.ajalt.timberkt.Timber
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.domain.OwnStagedFiles
import de.markusressel.mkdocseditor.service.StagedFilesScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import javax.inject.Inject

/** writes a staged file to a place the user picked, outside the app */
internal fun interface FileExporter {
    /** @throws IOException when the target can't be written */
    suspend fun copy(source: File, target: Uri)
}

internal class ContentResolverFileExporter @Inject constructor(
    @ApplicationContext private val context: Context,
) : FileExporter {
    override suspend fun copy(source: File, target: Uri) {
        withContext(Dispatchers.IO) {
            val out = context.contentResolver.openOutputStream(target) ?: throw IOException("No output stream for $target")
            out.use { stream -> source.inputStream().use { it.copyTo(stream) } }
        }
    }
}

/**
 * The own files that are not on the server yet, with what the user can do about each of them
 * (section 19 of docs/offline-resources.md in the backend)
 */
@HiltViewModel
internal class UploadsViewModel(
    own: Flow<List<StagedUpload>>,
    private val actions: Actions,
    private val bytesOf: (StagedUpload) -> File,
    private val exporter: FileExporter,
) : ViewModel() {

    /** what the screen can do with a file; a seam for the tests */
    internal interface Actions {
        suspend fun retry(reservationId: String)
        suspend fun tryNow(reservationId: String)
        suspend fun discard(reservationId: String)
    }

    @Inject
    constructor(
        files: OwnStagedFiles,
        store: StagedUploadStore,
        scheduler: StagedFilesScheduler,
        exporter: ContentResolverFileExporter,
    ) : this(
        own = files.files,
        actions = object : Actions {
            override suspend fun retry(reservationId: String) = files.retry(reservationId)
            override suspend fun tryNow(reservationId: String) {
                files.tryNow(reservationId)
                scheduler.sendNow()
            }
            override suspend fun discard(reservationId: String) = files.discard(reservationId)
        },
        bytesOf = store::bytesOf,
        exporter = exporter,
    )

    /** the files that need the user first, then the others, each the oldest first; null until known */
    val uploads: StateFlow<List<StagedUpload>?> = own
        .map { list -> list.sortedWith(compareBy<StagedUpload> { !it.needsUser }.thenBy { it.createdAt }) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val _messages = Channel<Int>(Channel.BUFFERED)

    /** short confirmations and errors, as string resources */
    val messages: Flow<Int> = _messages.receiveAsFlow()

    fun retry(reservationId: String) = act("try again") { actions.retry(reservationId) }

    fun tryNow(reservationId: String) = act("send now") { actions.tryNow(reservationId) }

    fun discard(reservationId: String) = act("discard") { actions.discard(reservationId) }

    /** keeps a copy outside the app, e.g. before discarding a file no page uses any more */
    fun saveElsewhere(reservationId: String, target: Uri) {
        val upload = uploads.value?.firstOrNull { it.reservationId == reservationId } ?: return
        viewModelScope.launch {
            val message = try {
                exporter.copy(bytesOf(upload), target)
                R.string.uploads_saved
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e) { "Could not save ${upload.name} elsewhere" }
                R.string.uploads_save_failed
            }
            send(message)
        }
    }

    private fun send(@StringRes message: Int) {
        _messages.trySend(message)
    }

    private fun act(what: String, action: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e) { "Could not $what a staged file" }
            }
        }
    }
}
