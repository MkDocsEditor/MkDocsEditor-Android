package de.markusressel.mkdocseditor.service

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import com.github.ajalt.timberkt.Timber
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import de.markusressel.mkdocseditor.feature.uploads.domain.SendStagedFiles
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadOwners

/**
 * Brings the staged files of the selected server and account to the server, see [SendStagedFiles]. Runs without a
 * foreground service: a run stops after a few minutes and the next one resumes where the server is.
 */
@HiltWorker
internal class StagedFilesWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val owners: UploadOwners,
    private val sendStagedFiles: SendStagedFiles,
    private val scheduler: StagedFilesScheduler,
    private val work: UploadWork,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val current = owners.current() ?: return Result.success()
        // the files wait for their account's next sign-in, which starts this again
        if (!current.maySend) return Result.success()
        val result = sendStagedFiles(current.owner)
        Timber.d { "Sending the staged files: $result" }
        return when (result) {
            SendStagedFiles.Result.Finished, SendStagedFiles.Result.SignedOut -> Result.success()
            SendStagedFiles.Result.TryAgainLater -> retryOrFollowUp(work)
            // a retry would wait longer after every long upload: a new request starts at once instead
            SendStagedFiles.Result.GoOn -> {
                scheduler.continueLater()
                Result.success()
            }
        }
    }
}

/**
 * A new network or new files during the run: the run after it starts at once, instead of waiting behind this one's next
 * try. It has its own waiting time if it fails too.
 */
internal suspend fun retryOrFollowUp(work: UploadWork): ListenableWorker.Result =
    if (work.hasFollowUp()) ListenableWorker.Result.success() else ListenableWorker.Result.retry()

/** Waits until a run that ran out of time has ended, then starts the next [StagedFilesWorker] */
@HiltWorker
internal class StagedFilesRetryWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val work: UploadWork,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        work.request()
        return Result.success()
    }
}
