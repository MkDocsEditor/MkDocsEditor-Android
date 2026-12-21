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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/** The unique work that sends the staged files, see [StagedFilesWorker] */
internal interface UploadWork {
    /** whether a run sends right now */
    suspend fun isRunning(): Boolean

    fun enqueue(policy: ExistingWorkPolicy)
}

internal class WorkManagerUploadWork @Inject constructor(
    @ApplicationContext private val context: Context,
) : UploadWork {
    override suspend fun isRunning(): Boolean = try {
        WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(WORK_NAME).first()
            .any { it.state == WorkInfo.State.RUNNING }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w(e) { "Could not read the state of the upload" }
        false
    }

    override fun enqueue(policy: ExistingWorkPolicy) {
        val request = OneTimeWorkRequestBuilder<StagedFilesWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, RETRY_DELAY_MINUTES, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, policy, request)
    }

    private companion object {
        const val WORK_NAME = "upload-staged-files"
        const val RETRY_DELAY_MINUTES = 1L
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
            store.changes.map { list -> list.filter { it.state == StagedState.Staged }.mapTo(mutableSetOf()) { it.reservationId } }
                .distinctUntilChanged()
                .collect { staged -> if (staged.isNotEmpty()) enqueueNow() }
        }
        scope.launch {
            store.changes.map { list -> list.any { it.state == StagedState.Registered } }
                .distinctUntilChanged()
                .collect { registered -> if (registered) work.enqueue(ExistingWorkPolicy.KEEP) }
        }

        // the server may be reachable now (a new network, a VPN), or may accept us again: the gate waits for a
        // registration again, and the files do not sit out the waiting time of the last failed try
        scope.launch {
            retriggers.collect {
                resetGate()
                if (hasWaitingFiles()) work.enqueue(ExistingWorkPolicy.REPLACE)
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
     * The user asked for it on the uploads screen: a run starts now, also when one waits for its next try. A run that
     * sends right now is left alone, so the chunk in flight is not cancelled; it reaches the file on its own.
     */
    suspend fun sendNow() {
        resetGate()
        if (hasWaitingFiles()) enqueueNow()
    }

    /** a run ran out of time while files went to the server: the next one starts once it ended */
    fun continueLater() = work.enqueue(ExistingWorkPolicy.APPEND_OR_REPLACE)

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
        if (expired) enqueueNow()
    }

    private suspend fun enqueueNow() {
        // a run that sends right now registers new files when it is through with the others
        work.enqueue(if (work.isRunning()) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE)
    }
}
