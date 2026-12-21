package de.markusressel.mkdocseditor.service

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker.Result
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.github.ajalt.timberkt.Timber
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import de.markusressel.mkdocseditor.data.persistence.DocumentContentPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.DocumentPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.base.WikiDatabase
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocseditor.feature.filebrowser.data.DataRepository
import de.markusressel.mkdocseditor.feature.preferences.data.KutePreferencesHolder
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import kotlinx.coroutines.CancellationException

internal const val OFFLINE_SYNC_WORK_NAME = "update-offline-cache"

/** after this many runs a failed sync waits for the next start of the app */
internal const val MAX_OFFLINE_SYNC_ATTEMPTS = 3

/**
 * Starts the [OfflineSyncWorker], unless it is already waiting or running: a second one would fetch the same documents.
 * WorkManager runs it once there is a network, and keeps it across restarts of the app.
 */
internal fun WorkManager.enqueueOfflineSync() {
    val request = OneTimeWorkRequestBuilder<OfflineSyncWorker>()
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .build()
    enqueueUniqueWork(OFFLINE_SYNC_WORK_NAME, ExistingWorkPolicy.KEEP, request)
}

/** What a run of the [OfflineSyncWorker] tells WorkManager. It only tries again when that can help. */
internal fun CacheOutcome.toWorkResult(attempt: Int): Result = when (this) {
    CacheOutcome.Complete, CacheOutcome.NotSignedIn -> Result.success()
    CacheOutcome.SomeFailed -> if (attempt + 1 < MAX_OFFLINE_SYNC_ATTEMPTS) Result.retry() else Result.success()
}

@HiltWorker
internal class OfflineSyncWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val dataRepository: DataRepository,
    private val restClient: IMkDocsRestClient,
    private val documentContentPersistenceManager: DocumentContentPersistenceManager,
    private val wikis: BoundWikis,
    private val preferencesHolder: KutePreferencesHolder,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        dataRepository.setBackgroundSyncInProgress(true)
        return try {
            work().toWorkResult(runAttemptCount)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e) { "Offline cache sync failed" }
            CacheOutcome.SomeFailed.toWorkResult(runAttemptCount)
        } finally {
            dataRepository.setBackgroundSyncInProgress(false)
        }
    }

    private suspend fun work(): CacheOutcome {
        // the texts of one server and account, also when another one is selected during the run: page ids are path hashes
        // that both can have, so the text of one could show as the offline copy of the other
        val wiki = wikis.current()
        val contents = wiki?.let {
            val database = WikiDatabase(it.database)
            DocumentContentPersistenceManager(database, DocumentPersistenceManager(database))
        } ?: documentContentPersistenceManager
        val documents = dataRepository.getAllDocuments()
        // the list may be of the other one already
        if (wiki?.uploads?.isSelected?.invoke() == false) return CacheOutcome.SomeFailed
        val documentIds = documents.map { it.id }
        // fetched after the tree was read: the text is at least as new as this
        val modtimes = documents.associate { it.id to it.modtime.time }
        Timber.d { "Running background worker for updating offline cache of ${documentIds.size} documents..." }
        // use random order to evenly distribute probability of caching a document
        val outcome = cacheDocuments(
            documentIds = documentIds.shuffled(),
            getContent = (wiki?.client ?: restClient)::getDocumentContent,
            store = { documentId, text ->
                contents.insertOrUpdate(documentId = documentId, text = text, modtime = modtimes[documentId])
            },
        )
        if (outcome == CacheOutcome.Complete) {
            Timber.d { "Offline cache sync job complete." }
            preferencesHolder.lastOfflineCacheUpdate.updateToNow()
        }
        return outcome
    }
}
