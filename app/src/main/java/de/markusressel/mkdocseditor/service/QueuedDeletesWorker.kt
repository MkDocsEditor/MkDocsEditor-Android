package de.markusressel.mkdocseditor.service

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

    private val now: () -> Long = System::currentTimeMillis

    override suspend fun doWork(): Result = try {
        when (val outcome = send.run()) {
            is QueuedDeletesOutcome.Done -> {
                outcome.nextDueAt?.let { followUp(work, it, now()) }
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

/** The runs of the [QueuedDeletesWorker] */
internal interface DeleteWork {
    /** a run now; while one runs, exactly one more after it, because it may have read the deletes before the change */
    suspend fun request()

    /** a run at [time], replacing an earlier such time */
    fun requestAt(time: Long)
}

/**
 * How a run is requested, from the states of the unique work: at once (replacing one that waits, also in the backoff
 * after no connection), unless one runs; then one follow-up after it, or none when it has one already.
 *
 * @return null when nothing needs to be enqueued
 */
internal fun policyForRequest(states: List<WorkInfo.State>): ExistingWorkPolicy? {
    val running = WorkInfo.State.RUNNING in states
    val waiting = states.any { it == WorkInfo.State.ENQUEUED || it == WorkInfo.State.BLOCKED }
    return when {
        running && waiting -> null
        running -> ExistingWorkPolicy.APPEND_OR_REPLACE
        else -> ExistingWorkPolicy.REPLACE
    }
}

internal class WorkManagerDeleteWork(
    private val workManager: () -> WorkManager,
    private val now: () -> Long = System::currentTimeMillis,
) : DeleteWork {
    @Inject
    constructor(@ApplicationContext context: Context) : this({ WorkManager.getInstance(context) })

    /** the read of the states and the enqueue go together */
    private val requests = Mutex()

    override suspend fun request() = requests.withLock {
        val states = try {
            withContext(Dispatchers.IO) { workManager().getWorkInfosForUniqueWork(WORK_NAME).get() }.map { it.state }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e) { "Could not read the state of the queued deletes" }
            emptyList()
        }
        val policy = policyForRequest(states) ?: return@withLock
        val request = OneTimeWorkRequestBuilder<QueuedDeletesWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, RETRY_DELAY_MINUTES, TimeUnit.MINUTES)
            .build()
        workManager().enqueueUniqueWork(WORK_NAME, policy, request)
        Unit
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
 * Starts the [QueuedDeletesWorker] whenever a delete waits for the server, and again on a new network or session,
 * when the server may be reachable again. Built in `UploadsModule`.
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
            var known = emptySet<Long>()
            store.changes.map { list -> list.filter { it.isDue(Long.MAX_VALUE) }.mapTo(mutableSetOf()) { it.id } }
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
