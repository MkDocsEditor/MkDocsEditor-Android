package de.markusressel.mkdocseditor.feature.uploads.di

import com.squareup.moshi.Moshi
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.data.persistence.QueuedDeletePersistenceManager
import de.markusressel.mkdocseditor.data.persistence.ReplaceNoticePersistenceManager
import de.markusressel.mkdocseditor.feature.common.data.ServerFeatures
import de.markusressel.mkdocseditor.feature.editor.domain.EditorFiles
import de.markusressel.mkdocseditor.feature.uploads.data.ObjectBoxReplaceNoticeStore
import de.markusressel.mkdocseditor.feature.uploads.data.ReplaceNoticeStore
import de.markusressel.mkdocseditor.feature.uploads.domain.ReplaceFile
import de.markusressel.mkdocseditor.feature.uploads.domain.ReplaceNoticeActions
import de.markusressel.mkdocseditor.data.persistence.StagedUploadPersistenceManager
import de.markusressel.mkdocseditor.feature.uploads.data.ObjectBoxQueuedDeleteStore
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDeleteStore
import de.markusressel.mkdocseditor.feature.uploads.domain.QueuedDeleteActions
import de.markusressel.mkdocseditor.feature.uploads.domain.SendQueuedDeletes
import com.github.kittinunf.result.map
import de.markusressel.mkdocseditor.service.DeleteWork
import de.markusressel.mkdocseditor.service.QueuedDeletesScheduler
import de.markusressel.mkdocseditor.service.WorkManagerDeleteWork
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.WikiScope
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.AppScope
import de.markusressel.mkdocseditor.feature.uploads.data.ObjectBoxStagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocseditor.feature.uploads.domain.CountWaitingForSyncUseCase
import de.markusressel.mkdocseditor.feature.uploads.domain.WaitingForSyncCounter
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingRegistrations
import de.markusressel.mkdocseditor.feature.uploads.domain.SendStagedFiles
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadOwners
import de.markusressel.mkdocseditor.network.NetworkManager
import de.markusressel.mkdocseditor.network.newValues
import de.markusressel.mkdocseditor.service.StagedFilesScheduler
import de.markusressel.mkdocseditor.feature.uploads.domain.ServerReservations
import de.markusressel.mkdocseditor.service.UnsyncedChangesWork
import de.markusressel.mkdocseditor.service.UploadWork
import de.markusressel.mkdocseditor.service.WorkManagerUnsyncedChangesWork
import de.markusressel.mkdocseditor.service.WorkManagerUploadWork
import de.markusressel.mkdocseditor.data.persistence.SentItemPersistenceManager
import de.markusressel.mkdocseditor.data.persistence.StagedPagePersistenceManager
import de.markusressel.mkdocseditor.feature.uploads.data.SentItemStore
import de.markusressel.mkdocseditor.feature.uploads.data.notOnServer
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPageStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
internal object UploadsModule {

    @Provides
    @Singleton
    fun provideStagedUploadStore(persistence: StagedUploadPersistenceManager, wikiScope: WikiScope): StagedUploadStore =
        ObjectBoxStagedUploadStore(persistence, wikiScope.stagedBlobs, Moshi.Builder().build())

    @Provides
    @Singleton
    fun provideStagedPageStore(persistence: StagedPagePersistenceManager): StagedPageStore = StagedPageStore(persistence, Moshi.Builder().build())

    @Provides
    @Singleton
    fun provideSentItemStore(persistence: SentItemPersistenceManager): SentItemStore = SentItemStore(persistence, Moshi.Builder().build())

    /** one gate for the whole app, so every document session and both uploads wait for the same registration */
    @Provides
    @Singleton
    fun providePendingRegistrations(
        wikis: BoundWikis,
        authRepository: AuthRepository,
        @AppScope scope: CoroutineScope,
    ): PendingRegistrations = PendingRegistrations(
        targetOf = { owner -> wikis.of(owner)?.uploads },
        scope = scope,
        device = { authRepository.deviceName },
    )

    @Provides
    fun provideWaitingForSyncCounter(useCase: CountWaitingForSyncUseCase): WaitingForSyncCounter = useCase

    @Provides
    fun provideSendStagedFiles(registrations: PendingRegistrations): SendStagedFiles = SendStagedFiles(registrations)

    @Provides
    @Singleton
    fun provideUploadWork(work: WorkManagerUploadWork): UploadWork = work

    @Provides
    @Singleton
    fun provideUnsyncedChangesWork(work: WorkManagerUnsyncedChangesWork): UnsyncedChangesWork = work

    @OptIn(ExperimentalCoroutinesApi::class)
    @Provides
    @Singleton
    fun provideStagedFilesScheduler(
        store: StagedUploadStore,
        pages: StagedPageStore,
        sent: SentItemStore,
        owners: UploadOwners,
        work: UploadWork,
        registrations: PendingRegistrations,
        networkManager: NetworkManager,
        authRepository: AuthRepository,
        reservations: ServerReservations,
        wikiScope: WikiScope,
    ): StagedFilesScheduler = StagedFilesScheduler(
        store = store,
        owner = { owners.current()?.owner },
        work = work,
        resetGate = { registrations.reset() },
        retriggers = uploadRetriggers(networkManager.defaultNetwork.newValues(), authRepository.sessionChanges, wikiScope.scopeChanges),
        // the same list the screens show: one request for both
        reservationsChanged = reservations.changes,
        listReservations = { reservations.read().result },
        pageChanges = merge(pages.changes, sent.changes).map { },
        hasWaitingPages = { owner ->
            withContext(Dispatchers.IO) {
                val local = pages.ofOwner(owner)
                local.any { it.waitsForServer } || local.notOnServer().let { ids -> sent.ofOwner(owner).any { it.hasLinksToSend(ids) } }
            }
        },
    )

    @Provides
    @Singleton
    fun provideQueuedDeleteStore(persistence: QueuedDeletePersistenceManager): QueuedDeleteStore =
        ObjectBoxQueuedDeleteStore(persistence, Moshi.Builder().build())

    @Provides
    @Singleton
    fun provideReplaceNoticeStore(persistence: ReplaceNoticePersistenceManager): ReplaceNoticeStore = ObjectBoxReplaceNoticeStore(persistence)

    @Provides
    fun provideReplaceFile(
        files: EditorFiles,
        serverFeatures: ServerFeatures,
        registrations: PendingRegistrations,
    ): ReplaceFile = ReplaceFile(
        source = files,
        maxUploadBytes = { backend -> serverFeatures.maxUploadBytes(backend) },
        onStaged = { registrations.reset() },
    )

    @Provides
    fun provideReplaceNoticeActions(
        notices: ReplaceNoticeStore,
        owners: UploadOwners,
        wikis: BoundWikis,
        registrations: PendingRegistrations,
    ): ReplaceNoticeActions = ReplaceNoticeActions(
        notices = notices,
        owner = { owners.current()?.owner },
        wikiOf = { owner -> wikis.of(owner)?.replaces },
        onStaged = { registrations.reset() },
    )

    @Provides
    fun provideSendQueuedDeletes(wikis: BoundWikis): SendQueuedDeletes =
        // a server that answers only owners with a send right; signed out as another account, nothing goes
        SendQueuedDeletes(target = { wikis.current()?.takeIf { it.maySend }?.deletes })

    @Provides
    @Singleton
    fun provideDeleteWork(work: WorkManagerDeleteWork): DeleteWork = work

    @OptIn(ExperimentalCoroutinesApi::class)
    @Provides
    @Singleton
    fun provideQueuedDeletesScheduler(
        store: QueuedDeleteStore,
        owners: UploadOwners,
        work: DeleteWork,
        networkManager: NetworkManager,
        authRepository: AuthRepository,
        wikiScope: WikiScope,
    ): QueuedDeletesScheduler = QueuedDeletesScheduler(
        store = store,
        owner = { owners.current()?.takeIf { it.maySend }?.owner },
        work = work,
        retriggers = uploadRetriggers(networkManager.defaultNetwork.newValues(), authRepository.sessionChanges, wikiScope.scopeChanges),
    )

    @Provides
    fun provideQueuedDeleteActions(store: QueuedDeleteStore, owners: UploadOwners): QueuedDeleteActions =
        QueuedDeleteActions(store, owner = { owners.current()?.owner })
}

/**
 * What starts the staged files and the queued deletes again that wait. Another wiki too: they may wait behind the next
 * try of a run for the wiki selected before, or that run went past them.
 */
internal fun uploadRetriggers(networks: Flow<*>, sessionChanges: Flow<*>, scopeChanges: Flow<*>): Flow<Unit> =
    merge(networks.map { }, sessionChanges.map { }, scopeChanges.map { })
