package de.markusressel.mkdocseditor.service

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.github.ajalt.timberkt.Timber
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import de.markusressel.mkdocseditor.feature.preferences.data.KutePreferencesHolder
import de.markusressel.mkdocseditor.storage.PrefetchOutcome
import de.markusressel.mkdocseditor.storage.PrefetchResources
import de.markusressel.mkdocseditor.storage.ResourceStore
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import kotlinx.coroutines.CancellationException

internal const val PREFETCH_WORK_NAME = "prefetch-resources"

/** after this many runs a failed prefetch waits for the next start of the app */
internal const val MAX_PREFETCH_ATTEMPTS = 3

/** What a run of the [PrefetchResourcesWorker] tells WorkManager. It only tries again when that can help. */
internal fun PrefetchOutcome.toWorkResult(attempt: Int): androidx.work.ListenableWorker.Result = when (this) {
    PrefetchOutcome.SomeFailed ->
        if (attempt + 1 < MAX_PREFETCH_ATTEMPTS) androidx.work.ListenableWorker.Result.retry()
        else androidx.work.ListenableWorker.Result.success()
    else -> androidx.work.ListenableWorker.Result.success()
}

/**
 * Keeps the files pages link to on the device, for reading offline (docs/offline-resources.md section 18 in the
 * backend). Separate from the [OfflineSyncWorker], which keeps the page texts on any connection: files are large, so
 * this one waits for Wi-Fi unless the user allows mobile data.
 */
@HiltWorker
internal class PrefetchResourcesWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val restClient: IMkDocsRestClient,
    private val resourceStore: ResourceStore,
    private val preferencesHolder: KutePreferencesHolder,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): androidx.work.ListenableWorker.Result = try {
        work().also { Timber.d { "Prefetching files ended: $it" } }.toWorkResult(runAttemptCount)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e) { "Prefetching files failed" }
        PrefetchOutcome.SomeFailed.toWorkResult(runAttemptCount)
    }

    private suspend fun work(): PrefetchOutcome {
        val budget = resourceStore.budget()
        if (!budget.prefetch) return PrefetchOutcome.Skipped
        val files = resourceStore.current()
        val resources = restClient.getLinkedResources().fold(
            success = { it.resources },
            failure = { error ->
                when (error.response.statusCode) {
                    // not signed in, or a server without the list
                    401, 403, 404 -> return PrefetchOutcome.Skipped
                    else -> throw error
                }
            },
        )
        return PrefetchResources(
            files = files,
            budget = budget,
            allKinds = preferencesHolder.offlineFilesAllKinds.persistedValue.value,
            downloadOriginal = { restClient.downloadResource(it.id).get() },
            downloadStill = { resource, size ->
                restClient.getResourceThumbnail(resource.id, size).get().bytes
            },
            stillSelected = { resourceStore.current() === files },
        ).run(resources)
    }

    companion object {
        /**
         * Prefetches once a fitting network is there, unless it is already waiting or running
         *
         * @param replace starts over with new settings
         */
        fun schedule(context: Context, mobileData: Boolean, replace: Boolean = false) {
            val request = OneTimeWorkRequestBuilder<PrefetchResourcesWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(if (mobileData) NetworkType.CONNECTED else NetworkType.UNMETERED)
                        .setRequiresStorageNotLow(true)
                        .build()
                )
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(PREFETCH_WORK_NAME, if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(PREFETCH_WORK_NAME)
        }
    }
}
