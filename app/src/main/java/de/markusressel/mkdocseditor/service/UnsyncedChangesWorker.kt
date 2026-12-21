package de.markusressel.mkdocseditor.service

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.github.ajalt.timberkt.Timber
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException

/**
 * See [UploadUnsyncedChanges]. Also runs after the app is gone, so changes made offline do not
 * wait for the page to be opened again.
 */
@HiltWorker
internal class UnsyncedChangesWorker(
    appContext: Context,
    workerParams: WorkerParameters,
    private val upload: suspend () -> UploadUnsyncedChanges.Result,
    private val work: UnsyncedChangesWork,
) : CoroutineWorker(appContext, workerParams) {

    @AssistedInject
    constructor(
        @Assisted appContext: Context,
        @Assisted workerParams: WorkerParameters,
        uploadUnsyncedChanges: UploadUnsyncedChanges,
        work: UnsyncedChangesWork,
    ) : this(appContext, workerParams, { uploadUnsyncedChanges() }, work)

    override suspend fun doWork(): Result = try {
        when (upload()) {
            UploadUnsyncedChanges.Result.Finished -> Result.success()
            UploadUnsyncedChanges.Result.TryAgainLater -> retryOrFollowUp()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // never a failure: it would fail the run planned after this one too
        Timber.e(e) { "Uploading the changes made offline failed" }
        retryOrFollowUp()
    }

    /** another wiki or network during the run: the run after it starts at once, instead of behind this one's next try */
    private suspend fun retryOrFollowUp(): Result = if (work.endRun(id)) Result.success() else Result.retry()
}

/** Waits until a run has ended, then starts the next [UnsyncedChangesWorker] */
@HiltWorker
internal class UnsyncedChangesRetryWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val work: UnsyncedChangesWork,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = try {
        work.request()
        Result.success()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e) { "Could not start the next upload of changes made offline" }
        Result.retry()
    }
}
