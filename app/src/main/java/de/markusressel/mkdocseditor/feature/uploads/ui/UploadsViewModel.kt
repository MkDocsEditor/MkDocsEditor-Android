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
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDelete
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.domain.QueuedDeleteActions
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.domain.OtherAccountFiles
import de.markusressel.mkdocseditor.feature.uploads.domain.OtherAccountsFiles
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
    others: Flow<List<OtherAccountFiles>>,
    queuedDeletes: Flow<List<QueuedDelete>>,
    private val actions: Actions,
    private val bytesOf: (StagedUpload) -> File,
    private val exporter: FileExporter,
) : ViewModel() {

    /** what the screen can do with a file; a seam for the tests */
    internal interface Actions {
        suspend fun retry(reservationId: String)
        suspend fun tryNow(reservationId: String)
        suspend fun discard(reservationId: String)
        suspend fun discardOtherAccount(files: OtherAccountFiles)
        suspend fun deleteAnyway(id: Long)
        suspend fun keep(id: Long)
    }

    @Inject
    constructor(
        files: OwnStagedFiles,
        otherAccounts: OtherAccountsFiles,
        store: StagedUploadStore,
        scheduler: StagedFilesScheduler,
        exporter: ContentResolverFileExporter,
        deleteActions: QueuedDeleteActions,
    ) : this(
        own = files.files,
        others = otherAccounts.waiting,
        queuedDeletes = deleteActions.deletes,
        actions = object : Actions {
            override suspend fun retry(reservationId: String) = files.retry(reservationId)
            override suspend fun tryNow(reservationId: String) {
                files.tryNow(reservationId)
                scheduler.sendNow()
            }
            override suspend fun discard(reservationId: String) = files.discard(reservationId)
            override suspend fun discardOtherAccount(files: OtherAccountFiles) = otherAccounts.discard(files)
            override suspend fun deleteAnyway(id: Long) = deleteActions.deleteAnyway(id)
            override suspend fun keep(id: Long) = deleteActions.keep(id)
        },
        bytesOf = store::bytesOf,
        exporter = exporter,
    )

    /** the files that need the user first, then the others, each the oldest first; null until known */
    val uploads: StateFlow<List<StagedUpload>?> = own
        .map { list -> list.sortedWith(compareBy<StagedUpload> { !it.needsUser }.thenBy { it.createdAt }) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** files other accounts staged here: only a count, see [OtherAccountsFiles] */
    val otherAccounts: StateFlow<List<OtherAccountFiles>> = others
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** the files deleted without a connection: those that need the user first, then the others, each the oldest first */
    val deletes: StateFlow<List<QueuedDelete>> = queuedDeletes
        .map { list -> list.sortedWith(compareBy<QueuedDelete> { !it.needsUser }.thenBy { it.createdAt }) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _messages = Channel<Int>(Channel.BUFFERED)

    /** short confirmations and errors, as string resources */
    val messages: Flow<Int> = _messages.receiveAsFlow()

    fun retry(reservationId: String) = act("try a staged file again") { actions.retry(reservationId) }

    fun tryNow(reservationId: String) = act("send a staged file now") { actions.tryNow(reservationId) }

    fun discard(reservationId: String) = act("discard a staged file") { actions.discard(reservationId) }

    /** after the warning that the files are lost for that account */
    fun discardOtherAccount(files: OtherAccountFiles) = act("discard the files of another account") { actions.discardOtherAccount(files) }

    /** deletes a file on the server that changed or got more links after the user deleted it */
    fun deleteAnyway(id: Long) = act("delete a file anyway") { actions.deleteAnyway(id) }

    /** gives up a queued delete: the file stays on the server */
    fun keep(id: Long) = act("keep a file") { actions.keep(id) }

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
                Timber.e(e) { "Could not $what" }
            }
        }
    }
}
