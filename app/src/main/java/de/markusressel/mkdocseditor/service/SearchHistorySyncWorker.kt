package de.markusressel.mkdocseditor.service

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import de.markusressel.mkdocseditor.feature.search.data.SearchHistoryRepository

/** See [SearchHistoryRepository.sync]. Also runs after the app is gone, so searches made offline reach the server. */
@HiltWorker
internal class SearchHistorySyncWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val repository: SearchHistoryRepository,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = if (repository.sync()) Result.success() else Result.retry()
}
