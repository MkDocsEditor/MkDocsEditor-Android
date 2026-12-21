package de.markusressel.mkdocseditor.service

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.github.ajalt.timberkt.Timber
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocseditor.feature.uploads.domain.SendStagedFiles
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadTarget
import kotlinx.coroutines.CancellationException

/**
 * Brings the staged files of the selected server and account to the server, see [SendStagedFiles]. Runs without a
 * foreground service: a run stops after a few minutes and the next one resumes where the server is.
 */
@HiltWorker
internal class StagedFilesWorker(
    appContext: Context,
    workerParams: WorkerParameters,
    /** the staged files of the selected server and account, null without files that may go now */
    private val target: suspend () -> UploadTarget?,
    private val send: suspend (UploadTarget) -> SendStagedFiles.Result,
    private val work: UploadWork,
) : CoroutineWorker(appContext, workerParams) {

    @AssistedInject
    constructor(
        @Assisted appContext: Context,
        @Assisted workerParams: WorkerParameters,
        wikis: BoundWikis,
        sendStagedFiles: SendStagedFiles,
        work: UploadWork,
    ) : this(appContext, workerParams, { wikis.current()?.takeIf { it.maySend }?.uploads }, { sendStagedFiles(it) }, work)

    override suspend fun doWork(): Result = try {
        run()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // never a failure: it would fail the run planned after this one too, and its trigger would be lost
        Timber.e(e) { "Sending the staged files failed" }
        retryOrFollowUp()
    }

    private suspend fun run(): Result {
        // signed out, the files wait for their account's next sign-in, which starts this again
        val result = send(target() ?: return Result.success())
        Timber.d { "Sending the staged files: $result" }
        return when (result) {
            SendStagedFiles.Result.Finished, SendStagedFiles.Result.SignedOut -> Result.success()
            SendStagedFiles.Result.TryAgainLater -> retryOrFollowUp()
            // a retry would wait longer after every long upload: a new request starts at once instead
            SendStagedFiles.Result.GoOn -> {
                if (!work.endRun(id)) work.requestAfter(NEXT_RUN_DELAY_MS)
                Result.success()
            }
        }
    }

    /**
     * A new network or new files during the run: the run after it starts at once, instead of waiting behind this one's
     * next try. It has its own waiting time if it fails too.
     */
    private suspend fun retryOrFollowUp(): Result = if (work.endRun(id)) Result.success() else Result.retry()
}

/** Waits until a run has ended, then starts the next [StagedFilesWorker] */
@HiltWorker
internal class StagedFilesRetryWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val work: UploadWork,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = try {
        work.request()
        Result.success()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e) { "Could not start the next upload" }
        Result.retry()
    }
}
