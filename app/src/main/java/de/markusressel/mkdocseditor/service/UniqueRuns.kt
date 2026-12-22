package de.markusressel.mkdocseditor.service

import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.github.ajalt.timberkt.Timber
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

/** a run that is about to end has ended by then */
internal const val NEXT_RUN_DELAY_MS = 1_000L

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

/**
 * Requests for runs of a unique work. A run that is known to work right now is never cancelled. One that WorkManager
 * starts between the read of its state and the request may be replaced by a new one, which goes on where it stopped.
 */
internal class UniqueRuns(
    private val workManager: () -> WorkManager,
    private val workName: String,
    private val enqueue: (ExistingWorkPolicy) -> Unit,
    /** requests a run through a work of its own, once the one that is about to end has ended ([NEXT_RUN_DELAY_MS]) */
    private val requestSoon: () -> Unit,
    /** reads the database of WorkManager; replaced in tests */
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    /** the read of the states and the enqueue go together */
    private val requests = Mutex()

    /**
     * The try of a run that decided how it ends. It names the try, so it means nothing any more for a later try, also
     * when this one was stopped before its end was recorded.
     */
    private data class Ending(val id: UUID, val attempt: Int)

    private var ending: Ending? = null

    /** a run now; while one runs, exactly one more after it, because it may be past what this is about */
    suspend fun request() = requests.withLock {
        val runs = runs()
        when {
            // unknown: a run may work right now, and is worth more than an early start
            runs == null -> enqueue(ExistingWorkPolicy.KEEP)
            runs.any { it.state == WorkInfo.State.RUNNING && it.asEnding() == ending } -> requestSoon()
            else -> policyForRequest(runs.map { it.state })?.let(enqueue) ?: Unit
        }
    }

    /**
     * The run [id] is about to end, and decides with this how. A [request] until its end is recorded starts a run of
     * its own after it: one planned behind this run would wait for this run's next try.
     *
     * @return whether [request] planned another run after it
     */
    suspend fun endRun(id: UUID): Boolean = requests.withLock {
        val runs = runs().orEmpty()
        val followUp = runs.any { it.state == WorkInfo.State.BLOCKED }
        if (!followUp) ending = runs.firstOrNull { it.id == id }?.asEnding()
        followUp
    }

    private fun WorkInfo.asEnding() = Ending(id, runAttemptCount)

    /** null if they can not be read */
    private suspend fun runs(): List<WorkInfo>? = try {
        withContext(io) { workManager().getWorkInfosForUniqueWork(workName).get() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w(e) { "Could not read the state of $workName" }
        null
    }
}
