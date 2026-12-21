package de.markusressel.mkdocseditor.service

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.github.ajalt.timberkt.Timber
import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.result.Result
import dagger.hilt.android.qualifiers.ApplicationContext
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocsrestclient.reservation.ReservationModel
import de.markusressel.mkdocsrestclient.reservation.ReservationState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * The runs of the [StagedFilesWorker]. A run that is known to send right now is never cancelled. One that WorkManager
 * starts between the read of its state and the request may be replaced by a new one, which goes on where it stopped.
 */
internal interface UploadWork {
    /** a run now; while one runs, exactly one more after it, because it may be past the files this is about */
    suspend fun request()

    /** makes sure that a run is planned, one that waits for its next try keeps waiting */
    fun ensure()

    /** a run after the current one ended, replacing an earlier such time */
    fun requestAfter(delayMs: Long)

    /**
     * The run [id] is about to end, and decides with this how. A [request] until its end is recorded starts a run of
     * its own after it: one planned behind this run would wait for this run's next try.
     *
     * @return whether [request] planned another run after it
     */
    suspend fun endRun(id: UUID): Boolean

    companion object {
        /** a run that is about to end has ended by then */
        const val NEXT_RUN_DELAY_MS = 1_000L
    }
}

internal class WorkManagerUploadWork(private val workManager: () -> WorkManager) : UploadWork {
    @Inject
    constructor(@ApplicationContext context: Context) : this({ WorkManager.getInstance(context) })

    /** the read of the states and the enqueue go together */
    private val requests = Mutex()

    /**
     * The try of a run that decided how it ends. It names the try, so it means nothing any more for a later try, also
     * when this one was stopped before its end was recorded.
     */
    private data class Ending(val id: UUID, val attempt: Int)

    private var ending: Ending? = null

    override suspend fun request() = requests.withLock {
        val runs = runs()
        when {
            // unknown: a run may send right now, and is worth more than an early start
            runs == null -> enqueue(ExistingWorkPolicy.KEEP)
            runs.any { it.state == WorkInfo.State.RUNNING && it.asEnding() == ending } -> requestAfter(UploadWork.NEXT_RUN_DELAY_MS)
            else -> policyForRequest(runs.map { it.state })?.let(::enqueue) ?: Unit
        }
    }

    override suspend fun endRun(id: UUID): Boolean = requests.withLock {
        val runs = runs().orEmpty()
        val followUp = runs.any { it.state == WorkInfo.State.BLOCKED }
        if (!followUp) ending = runs.firstOrNull { it.id == id }?.asEnding()
        followUp
    }

    private fun WorkInfo.asEnding() = Ending(id, runAttemptCount)

    override fun ensure() = enqueue(ExistingWorkPolicy.KEEP)

    override fun requestAfter(delayMs: Long) {
        val request = OneTimeWorkRequestBuilder<StagedFilesRetryWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .build()
        workManager().enqueueUniqueWork(RETRY_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
    }

    /** null if they can not be read */
    private suspend fun runs(): List<WorkInfo>? = try {
        withContext(Dispatchers.IO) { workManager().getWorkInfosForUniqueWork(WORK_NAME).get() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w(e) { "Could not read the state of the upload" }
        null
    }

    private fun enqueue(policy: ExistingWorkPolicy) {
        val request = OneTimeWorkRequestBuilder<StagedFilesWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, RETRY_DELAY_MINUTES, TimeUnit.MINUTES)
            .build()
        workManager().enqueueUniqueWork(WORK_NAME, policy, request)
    }

    internal companion object {
        const val WORK_NAME = "upload-staged-files"
        const val RETRY_WORK_NAME = "upload-staged-files-retry"
        private const val RETRY_DELAY_MINUTES = 1L
    }
}

/**
 * Starts the [StagedFilesWorker] whenever files wait for the server. WorkManager runs it once there is a network, and
 * keeps it across restarts of the app. Built in `UploadsModule`.
 */
internal class StagedFilesScheduler(
    private val store: StagedUploadStore,
    /** the owner on the selected server, null without one */
    private val owner: suspend () -> UploadOwner?,
    private val work: UploadWork,
    /** the gate waits for the next registration again */
    private val resetGate: suspend () -> Unit,
    /** a new network or another session: the server may be reachable now, or accept us again */
    private val retriggers: Flow<Unit>,
    /** the server's list of reservations changed, or its events connected */
    private val reservationsChanged: Flow<Unit>,
    private val listReservations: suspend () -> Result<List<ReservationModel>, FuelError>,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    fun start(scope: CoroutineScope) {
        // what a cancel or a crash left in the staging directory
        scope.launch(io) {
            try {
                val deleted = store.sweep()
                if (deleted > 0) Timber.i { "Deleted $deleted stray staged files" }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e) { "Could not clean up the staging directory" }
            }
        }
        // new files: send them now, also when an earlier run waits for its next try
        scope.launch {
            // a run stages files again itself (the server had no room, or lost a reservation). Those must not ask for
            // another run after it, or a server that keeps refusing them would get one run right after the other.
            // Whoever else stages a known file again asks for the run with [sendNow]
            val known = mutableSetOf<String>()
            store.changes.map { list -> list.map { it.reservationId to (it.state == StagedState.Staged) } }
                .distinctUntilChanged()
                .collect { files ->
                    val staged = files.filter { (_, isStaged) -> isStaged }.map { (id, _) -> id }
                    when {
                        staged.any { it !in known } -> work.request()
                        staged.isNotEmpty() -> work.ensure()
                    }
                    known += files.map { (id, _) -> id }
                }
        }
        scope.launch {
            store.changes.map { list -> list.any { it.state == StagedState.Registered } }
                .distinctUntilChanged()
                .collect { registered -> if (registered) work.ensure() }
        }

        // the server may be reachable now (a new network, a VPN), or may accept us again: the gate waits for a
        // registration again, and the files do not sit out the waiting time of the last failed try
        scope.launch {
            retriggers.collect {
                resetGate()
                if (hasWaitingFiles()) work.request()
            }
        }

        // the server moved or expired a reservation: follow it by reservation id, never by path
        scope.launch {
            store.changes.map { list -> list.any { it.state == StagedState.Registered } }
                .distinctUntilChanged()
                .flatMapLatest { registered -> if (registered) reservationsChanged else emptyFlow() }
                .collect { followServer() }
        }
    }

    /**
     * The user asked for it, or a known file has to register again: a run starts now, also when one waits for its next try. A run that
     * sends right now is left alone, so the chunk in flight is not cancelled; another one follows it.
     */
    suspend fun sendNow() {
        resetGate()
        if (hasWaitingFiles()) work.request()
    }

    private suspend fun hasWaitingFiles(): Boolean = withContext(io) {
        val owner = owner() ?: return@withContext false
        store.ofOwner(owner).any { it.waitsForServer }
    }

    /** reads the final paths and ids of the own files, they change when a folder of them moves */
    internal suspend fun followServer() {
        val owner = owner() ?: return
        val reservations = listReservations().fold(
            success = { list -> list.associateBy { it.reservationId } },
            failure = { error ->
                Timber.w(error) { "Could not read the reservations" }
                return
            },
        )
        var expired = false
        withContext(io) {
            store.ofOwner(owner).filter { it.state == StagedState.Registered }.forEach { upload ->
                val reservation = reservations[upload.reservationId] ?: return@forEach
                store.update(upload.reservationId) { current ->
                    when {
                        current.state != StagedState.Registered -> current
                        // the server let it go after a long time without activity; it registers again with the same id
                        reservation.state == ReservationState.EXPIRED -> current.restaged().also { expired = true }
                        else -> current.copy(finalPath = reservation.path ?: current.finalPath, finalId = reservation.id ?: current.finalId)
                    }
                }
            }
        }
        if (expired) work.request()
    }
}
