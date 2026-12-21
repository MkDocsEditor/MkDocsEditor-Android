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
import dagger.hilt.android.qualifiers.ApplicationContext
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.ServerEvents
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingRegistrations
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadOwners
import de.markusressel.mkdocseditor.network.NetworkManager
import de.markusressel.mkdocseditor.network.newValues
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.reservation.ReservationState
import de.markusressel.mkdocsrestclient.sync.events.ServerEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Starts the [StagedFilesWorker] whenever files wait for the server. WorkManager runs it once there is a network, and
 * keeps it across restarts of the app.
 */
@Singleton
internal class StagedFilesScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: StagedUploadStore,
    private val registrations: PendingRegistrations,
    private val owners: UploadOwners,
    private val networkManager: NetworkManager,
    private val authRepository: AuthRepository,
    private val serverEvents: ServerEvents,
    private val restClient: IMkDocsRestClient,
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    fun start(scope: CoroutineScope) {
        // new files: send them now, also when an earlier run waits for its next try
        scope.launch {
            store.changes.map { list -> list.filter { it.state == StagedState.Staged }.mapTo(mutableSetOf()) { it.reservationId } }
                .distinctUntilChanged()
                .collect { staged -> if (staged.isNotEmpty()) enqueueNow() }
        }
        scope.launch {
            store.changes.map { list -> list.any { it.state == StagedState.Registered } }
                .distinctUntilChanged()
                .collect { registered -> if (registered) enqueue(ExistingWorkPolicy.KEEP) }
        }

        // the server may be reachable now (a new network, a VPN), or may accept us again: the gate waits for a
        // registration again, and the files do not sit out the waiting time of the last failed try
        scope.launch {
            merge(
                networkManager.defaultNetwork.newValues().map { },
                authRepository.sessionChanges.map { },
            ).collect {
                registrations.reset()
                if (hasWaitingFiles()) enqueue(ExistingWorkPolicy.REPLACE)
            }
        }

        // the server moved or expired a reservation: follow it by reservation id, never by path
        scope.launch {
            store.changes.map { list -> list.any { it.state == StagedState.Registered } }
                .distinctUntilChanged()
                .flatMapLatest { registered ->
                    if (registered) serverEvents.resyncOn(ServerEvent.ReservationsChanged::class) else emptyFlow()
                }
                .collect { followServer() }
        }
    }

    private suspend fun hasWaitingFiles(): Boolean = withContext(Dispatchers.IO) {
        val owner = owners.current()?.owner ?: return@withContext false
        store.ofOwner(owner).any { it.state != StagedState.Rejected || it.retriesLater }
    }

    /** reads the final paths and ids of the own files, they change when a folder of them moves */
    private suspend fun followServer() {
        val owner = owners.current()?.owner ?: return
        val reservations = restClient.listReservations().fold(
            success = { list -> list.associateBy { it.reservationId } },
            failure = { error ->
                Timber.w(error) { "Could not read the reservations" }
                return
            },
        )
        var expired = false
        withContext(Dispatchers.IO) {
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
        val running = try {
            WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(WORK_NAME).first()
                .any { it.state == WorkInfo.State.RUNNING }
        } catch (e: Exception) {
            Timber.w(e) { "Could not read the state of the upload" }
            false
        }
        // a run that sends right now registers new files when it is through with the others
        enqueue(if (running) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE)
    }

    private fun enqueue(policy: ExistingWorkPolicy) {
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
