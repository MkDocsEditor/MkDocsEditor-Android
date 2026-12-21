package de.markusressel.mkdocseditor.service

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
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
import dagger.hilt.android.qualifiers.ApplicationContext
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDeleteStore
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.QueuedDeletesOutcome
import de.markusressel.mkdocseditor.feature.uploads.domain.SendQueuedDeletes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/** Sends the deletes queued without a connection, see [SendQueuedDeletes] */
@HiltWorker
internal class QueuedDeletesWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val send: SendQueuedDeletes,
    private val work: DeleteWork,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = try {
        when (val outcome = send.run()) {
            is QueuedDeletesOutcome.Done -> {
                // a delete that waits after an error: a run when it is due, after this one
                outcome.nextDueAt?.let { work.enqueue(ExistingWorkPolicy.APPEND_OR_REPLACE, delayUntil(it)) }
                Result.success()
            }
            QueuedDeletesOutcome.Unreachable -> Result.retry()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e) { "Sending the queued deletes failed" }
        Result.retry()
    }
}

/** The unique work of the [QueuedDeletesWorker] */
internal fun interface DeleteWork {
    /** @param delayMs how long the run waits before it starts */
    fun enqueue(policy: ExistingWorkPolicy, delayMs: Long)
}

/** how long until [time], not less than nothing */
internal fun delayUntil(time: Long, now: Long = System.currentTimeMillis()): Long = (time - now).coerceAtLeast(0)

internal class WorkManagerDeleteWork @Inject constructor(
    @ApplicationContext private val context: Context,
) : DeleteWork {
    override fun enqueue(policy: ExistingWorkPolicy, delayMs: Long) {
        val request = OneTimeWorkRequestBuilder<QueuedDeletesWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, RETRY_DELAY_MINUTES, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, policy, request)
    }

    private companion object {
        const val WORK_NAME = "delete-queued-files"
        const val RETRY_DELAY_MINUTES = 1L
    }
}

/**
 * Starts the [QueuedDeletesWorker] whenever a delete waits for the server, and again on a new network or session,
 * when the server may be reachable again. Built in `UploadsModule`.
 */
internal class QueuedDeletesScheduler(
    private val store: QueuedDeleteStore,
    /** the owner on the selected server, null without one */
    private val owner: suspend () -> UploadOwner?,
    private val work: DeleteWork,
    private val retriggers: Flow<Unit>,
) {
    fun start(scope: CoroutineScope) {
        scope.launch {
            // only for deletes new to the queue: the worker itself takes deletes out of it, and needs no other run
            // for that
            var known = emptySet<Long>()
            store.changes.map { list -> list.filter { it.isDue(Long.MAX_VALUE) }.mapTo(mutableSetOf()) { it.id } }
                .distinctUntilChanged()
                .collect { queued ->
                    if ((queued - known).isNotEmpty()) work.enqueue(ExistingWorkPolicy.APPEND_OR_REPLACE, 0)
                    known = queued
                }
        }
        scope.launch {
            retriggers.collect { if (hasQueued()) work.enqueue(ExistingWorkPolicy.APPEND_OR_REPLACE, 0) }
        }
    }

    private suspend fun hasQueued(): Boolean {
        val owner = owner() ?: return false
        return withContext(Dispatchers.IO) { store.ofOwner(owner).any { it.isDue(Long.MAX_VALUE) } }
    }
}
