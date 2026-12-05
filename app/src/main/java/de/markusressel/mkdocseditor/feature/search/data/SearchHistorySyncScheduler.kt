package de.markusressel.mkdocseditor.feature.search.data

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import dagger.hilt.android.qualifiers.ApplicationContext
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.service.SearchHistorySyncWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Runs the [SearchHistorySyncWorker] once there is a network: after each search, at the start of the app and after each
 * sign in. WorkManager keeps a sync that failed across restarts of the app.
 */
@Singleton
internal class SearchHistorySyncScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val authRepository: AuthRepository,
) {
    fun start(scope: CoroutineScope) {
        request()
        scope.launch { authRepository.sessionChanges.collect { request() } }
    }

    /** a newer request replaces one that waits for its next try, so a search is sent at once */
    fun request() {
        val work = OneTimeWorkRequestBuilder<SearchHistorySyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, RETRY_DELAY_MINUTES, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, work)
    }

    private companion object {
        const val WORK_NAME = "sync-search-history"
        const val RETRY_DELAY_MINUTES = 1L
    }
}
