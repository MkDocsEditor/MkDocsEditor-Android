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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/** Sends the deletes queued without a connection, see [SendQueuedDeletes] */
@HiltWorker
internal class QueuedDeletesWorker(
    appContext: Context,
    workerParams: WorkerParameters,
    private val send: suspend () -> QueuedDeletesOutcome,
    private val work: DeleteWork,
) : CoroutineWorker(appContext, workerParams) {

    @AssistedInject
    constructor(@Assisted appContext: Context, @Assisted workerParams: WorkerParameters, send: SendQueuedDeletes, work: DeleteWork) :
        this(appContext, workerParams, { send.run() }, work)

    private val now: () -> Long = System::currentTimeMillis

    override suspend fun doWork(): Result = try {
        when (val outcome = send()) {
            is QueuedDeletesOutcome.Done -> {
                outcome.nextDueAt?.let { followUp(work, it, now()) }
                Result.success()
            }
            QueuedDeletesOutcome.Unreachable -> retryOrFollowUp()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e) { "Sending the queued deletes failed" }
        retryOrFollowUp()
    }

    /** a new network or delete during the run: the run after it starts at once, instead of behind this one's next try */
    private suspend fun retryOrFollowUp(): Result = if (work.endRun(id)) Result.success() else Result.retry()
}

/**
 * After a run: a delete due already gets one more run after this one; one that waits after an error gets a run when it
 * is due. Never appended to the main work itself with a delay, where the waiting runs would pile up while the delete
 * keeps failing.
 */
internal suspend fun followUp(work: DeleteWork, nextDueAt: Long, now: Long) {
    if (nextDueAt <= now) work.request() else work.requestAt(nextDueAt)
}

/** Waits until a delete that failed is due again, then starts the [QueuedDeletesWorker] */
@HiltWorker
internal class QueuedDeletesRetryWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val work: DeleteWork,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        work.request()
        return Result.success()
    }
}

/** The runs of the [QueuedDeletesWorker], see [UniqueRuns] */
internal interface DeleteWork {
    /** a run now; while one runs, exactly one more after it, because it may have read the deletes before the change */
    suspend fun request()

    /** a run at [time], replacing an earlier such time */
    fun requestAt(time: Long)

    /** the run [id] is about to end; @return whether [request] planned another run after it, see [UniqueRuns.endRun] */
    suspend fun endRun(id: UUID): Boolean
}

internal class WorkManagerDeleteWork(
    private val workManager: () -> WorkManager,
    private val now: () -> Long = System::currentTimeMillis,
) : DeleteWork {
    @Inject
    constructor(@ApplicationContext context: Context) : this({ WorkManager.getInstance(context) })

    private val runs = UniqueRuns(workManager, WORK_NAME, ::enqueue, requestSoon = { requestAt(now() + NEXT_RUN_DELAY_MS) })

    override suspend fun request() = runs.request()

    override suspend fun endRun(id: UUID): Boolean = runs.endRun(id)

    private fun enqueue(policy: ExistingWorkPolicy) {
        val request = OneTimeWorkRequestBuilder<QueuedDeletesWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, RETRY_DELAY_MINUTES, TimeUnit.MINUTES)
            .build()
        workManager().enqueueUniqueWork(WORK_NAME, policy, request)
    }

    override fun requestAt(time: Long) {
        val request = OneTimeWorkRequestBuilder<QueuedDeletesRetryWorker>()
            .setInitialDelay((time - now()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            .build()
        workManager().enqueueUniqueWork(RETRY_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
    }

    internal companion object {
        const val WORK_NAME = "delete-queued-files"
        const val RETRY_WORK_NAME = "delete-queued-files-retry"
        private const val RETRY_DELAY_MINUTES = 1L
    }
}

/**
 * Starts the [QueuedDeletesWorker] whenever a delete waits for the server, and again on a new network, session or wiki,
 * when the server may be reachable again or is another one. Built in `UploadsModule`.
 */
internal class QueuedDeletesScheduler(
    private val store: QueuedDeleteStore,
    /** the owner on the selected server, null without one */
    private val owner: suspend () -> UploadOwner?,
    private val work: DeleteWork,
    private val retriggers: Flow<Unit>,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    fun start(scope: CoroutineScope) {
        scope.launch {
            // only for deletes new to the queue: the worker itself takes deletes out of it, and needs no other run
            // for that
            // with the owner and the file: the deletes of another wiki have the same ids
            var known = emptySet<Triple<Long, UploadOwner, String>>()
            store.changes
                .map { list -> list.filter { it.isDue(Long.MAX_VALUE) }.mapTo(mutableSetOf()) { Triple(it.id, it.owner, it.resourceId) } }
                .distinctUntilChanged()
                .collect { queued ->
                    if ((queued - known).isNotEmpty()) work.request()
                    known = queued
                }
        }
        scope.launch {
            retriggers.collect { if (hasQueued()) work.request() }
        }
    }

    private suspend fun hasQueued(): Boolean {
        val owner = owner() ?: return false
        return withContext(io) { store.ofOwner(owner).any { it.isDue(Long.MAX_VALUE) } }
    }
}
