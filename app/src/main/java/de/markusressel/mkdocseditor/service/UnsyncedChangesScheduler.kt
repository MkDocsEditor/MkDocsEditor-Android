package de.markusressel.mkdocseditor.service

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.github.ajalt.timberkt.Timber
import dagger.hilt.android.qualifiers.ApplicationContext
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.WikiScope
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPage
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPageStore
import de.markusressel.mkdocseditor.network.NetworkManager
import de.markusressel.mkdocseditor.network.newValues
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/** The runs of the [UnsyncedChangesWorker], see [UniqueRuns] */
internal interface UnsyncedChangesWork {
    /** a run now; while one runs, exactly one more after it, because it may be of the wiki selected before */
    suspend fun request()

    /** makes sure that a run is planned, one that waits for its next try keeps waiting */
    fun ensure()

    /** the run [id] is about to end; @return whether [request] planned another run after it, see [UniqueRuns.endRun] */
    suspend fun endRun(id: UUID): Boolean
}

internal class WorkManagerUnsyncedChangesWork(private val workManager: () -> WorkManager) : UnsyncedChangesWork {
    @Inject
    constructor(@ApplicationContext context: Context) : this({ WorkManager.getInstance(context) })

    private val runs = UniqueRuns(workManager, WORK_NAME, ::enqueue, requestSoon = ::requestSoon)

    override suspend fun request() = runs.request()

    override suspend fun endRun(id: UUID): Boolean = runs.endRun(id)

    override fun ensure() = enqueue(ExistingWorkPolicy.KEEP)

    private fun requestSoon() {
        val request = OneTimeWorkRequestBuilder<UnsyncedChangesRetryWorker>()
            .setInitialDelay(NEXT_RUN_DELAY_MS, TimeUnit.MILLISECONDS)
            .build()
        workManager().enqueueUniqueWork(RETRY_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
    }

    private fun enqueue(policy: ExistingWorkPolicy) {
        val request = OneTimeWorkRequestBuilder<UnsyncedChangesWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, RETRY_DELAY_MINUTES, TimeUnit.MINUTES)
            .build()
        workManager().enqueueUniqueWork(WORK_NAME, policy, request)
    }

    internal companion object {
        const val WORK_NAME = "upload-unsynced-changes"
        const val RETRY_WORK_NAME = "upload-unsynced-changes-retry"
        private const val RETRY_DELAY_MINUTES = 1L
    }
}

/**
 * Starts the [UnsyncedChangesWorker] whenever there is something to upload. WorkManager runs it
 * once there is a network, and keeps it across restarts of the app.
 */
@Singleton
internal class UnsyncedChangesScheduler(
    private val store: LocalDocumentStore,
    private val pendingUploads: PendingUploads,
    private val work: UnsyncedChangesWork,
    /**
     * a new network, another session, another wiki whose copies are known now, or a page the server has again: the server
     * may be reachable now, or accept us again, and a run that waits may wait for the server selected before
     */
    private val retriggers: Flow<Unit>,
) {
    @Inject
    constructor(
        store: LocalDocumentStore,
        pendingUploads: PendingUploads,
        work: UnsyncedChangesWork,
        networkManager: NetworkManager,
        authRepository: AuthRepository,
        wikiScope: WikiScope,
        localPages: StagedPageStore,
    ) : this(
        store, pendingUploads, work,
        // not the change of the wiki itself: what waits in the new one is only known after its copies were read
        retriggers = merge(
            networkManager.defaultNetwork.newValues().map { },
            authRepository.sessionChanges.map { },
            wikiScope.copiesScanned,
            pagesBack(localPages.changes).flowOn(Dispatchers.IO),
        ),
    )

    fun start(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            try {
                store.scanUnsynced()
            } catch (e: IOException) {
                Timber.e(e) { "Could not look for unsynced edits" }
            }
        }

        scope.launch {
            pendingUploads.flow.collect { if (it.isNotEmpty()) work.ensure() }
        }

        // do not sit out the waiting time of the last failed try
        scope.launch {
            retriggers.collect { if (pendingUploads.current().isNotEmpty()) work.request() }
        }
    }
}

/**
 * Emits when a page is no longer one the server deleted. Until then its unsent text had nowhere to go, and nothing about
 * its copy changes when the server has the page again.
 */
internal fun pagesBack(records: Flow<List<StagedPage>>): Flow<Unit> = flow {
    var deleted = emptySet<String>()
    records.collect { pages ->
        val now = pages.filter { it.isDeletedOnServer }.mapTo(mutableSetOf()) { it.id }
        val isBack = !now.containsAll(deleted)
        deleted = now
        if (isBack) emit(Unit)
    }
}
