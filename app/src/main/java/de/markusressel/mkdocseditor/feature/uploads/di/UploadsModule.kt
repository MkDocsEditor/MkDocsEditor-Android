package de.markusressel.mkdocseditor.feature.uploads.di

import com.squareup.moshi.Moshi
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.data.persistence.QueuedDeletePersistenceManager
import de.markusressel.mkdocseditor.data.persistence.StagedUploadPersistenceManager
import de.markusressel.mkdocseditor.feature.uploads.data.ObjectBoxQueuedDeleteStore
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDeleteStore
import de.markusressel.mkdocseditor.feature.uploads.domain.QueueDelete
import de.markusressel.mkdocseditor.feature.uploads.domain.QueuedDeleteActions
import de.markusressel.mkdocseditor.feature.uploads.domain.QueuedDeleteApi
import de.markusressel.mkdocseditor.feature.uploads.domain.SendQueuedDeletes
import de.markusressel.mkdocseditor.feature.uploads.domain.sha256Of
import de.markusressel.mkdocseditor.feature.uploads.domain.HashedFile
import com.github.ajalt.timberkt.Timber
import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.result.Result
import com.github.kittinunf.result.map
import de.markusressel.mkdocseditor.service.DeleteWork
import de.markusressel.mkdocseditor.service.QueuedDeletesScheduler
import de.markusressel.mkdocseditor.service.WorkManagerDeleteWork
import de.markusressel.mkdocseditor.storage.ResourceStore
import de.markusressel.mkdocseditor.storage.ResourceVariant
import de.markusressel.mkdocsrestclient.reference.ItemType
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.WikiScope
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.AppScope
import de.markusressel.mkdocseditor.feature.uploads.data.ObjectBoxStagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.domain.CompleteStagedUpload
import de.markusressel.mkdocseditor.feature.uploads.domain.CountWaitingForSyncUseCase
import de.markusressel.mkdocseditor.feature.uploads.domain.WaitingForSyncCounter
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingRegistrations
import de.markusressel.mkdocseditor.feature.uploads.domain.SendStagedFiles
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadOwners
import de.markusressel.mkdocseditor.network.NetworkManager
import de.markusressel.mkdocseditor.network.newValues
import de.markusressel.mkdocseditor.service.StagedFilesScheduler
import de.markusressel.mkdocseditor.feature.uploads.domain.ServerReservations
import de.markusressel.mkdocseditor.service.UploadWork
import de.markusressel.mkdocseditor.service.WorkManagerUploadWork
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

    /** one gate for the whole app, so every document session and both uploads wait for the same registration */
    @Provides
    @Singleton
    fun providePendingRegistrations(
        store: StagedUploadStore,
        restClient: IMkDocsRestClient,
        completion: CompleteStagedUpload,
        authRepository: AuthRepository,
        @AppScope scope: CoroutineScope,
    ): PendingRegistrations = PendingRegistrations(
        store = store,
        api = restClient,
        completion = completion,
        scope = scope,
        device = { authRepository.deviceName },
    )

    @Provides
    fun provideWaitingForSyncCounter(useCase: CountWaitingForSyncUseCase): WaitingForSyncCounter = useCase

    @Provides
    fun provideSendStagedFiles(
        store: StagedUploadStore,
        restClient: IMkDocsRestClient,
        registrations: PendingRegistrations,
        completion: CompleteStagedUpload,
    ): SendStagedFiles = SendStagedFiles(store, restClient, registrations, completion)

    @Provides
    @Singleton
    fun provideUploadWork(work: WorkManagerUploadWork): UploadWork = work

    @OptIn(ExperimentalCoroutinesApi::class)
    @Provides
    @Singleton
    fun provideStagedFilesScheduler(
        store: StagedUploadStore,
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
    )

    @Provides
    @Singleton
    fun provideQueuedDeleteStore(persistence: QueuedDeletePersistenceManager): QueuedDeleteStore =
        ObjectBoxQueuedDeleteStore(persistence, Moshi.Builder().build())

    @Provides
    fun provideQueueDelete(store: QueuedDeleteStore, owners: UploadOwners, resourceStore: ResourceStore): QueueDelete = QueueDelete(
        store = store,
        owner = { owners.current()?.owner },
        keptFile = { resource ->
            resourceStore.current().file(resource.id, resource.modtime, ResourceVariant.Original(resource.name)).takeIf { it.isFile }
        },
    )

    @Provides
    fun provideSendQueuedDeletes(
        store: QueuedDeleteStore,
        restClient: IMkDocsRestClient,
        owners: UploadOwners,
        resourceStore: ResourceStore,
    ): SendQueuedDeletes = SendQueuedDeletes(
        store = store,
        api = object : QueuedDeleteApi {
            override suspend fun backlinks(resourceId: String) =
                restClient.getBacklinks(ItemType.RESOURCE, resourceId).map { it.backlinks }
            override suspend fun resource(resourceId: String) = restClient.getResource(resourceId)
            override suspend fun sha256(resourceId: String): Result<HashedFile, FuelError> {
                val target = resourceStore.current().incoming()
                try {
                    return restClient.downloadResourceTo(resourceId, target)
                        .map { file -> HashedFile(file.inputStream().use(::sha256Of), file.length()) }
                } finally {
                    if (target.exists() && !target.delete()) Timber.w { "Could not delete the download ${target.name}" }
                }
            }
            override suspend fun deleteIf(resourceId: String, sha256: String) = restClient.deleteResourceIf(resourceId, sha256)
        },
        // a server that answers only owners with a send right; signed out as another account, nothing goes
        owner = { owners.current()?.takeIf { it.maySend }?.owner },
        onDeleted = { delete -> resourceStore.current().drop(delete.resourceId) },
    )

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
    ): QueuedDeletesScheduler = QueuedDeletesScheduler(
        store = store,
        owner = { owners.current()?.takeIf { it.maySend }?.owner },
        work = work,
        retriggers = merge(networkManager.defaultNetwork.newValues().map { }, authRepository.sessionChanges.map { }),
    )

    @Provides
    fun provideQueuedDeleteActions(store: QueuedDeleteStore, owners: UploadOwners): QueuedDeleteActions =
        QueuedDeleteActions(store, owner = { owners.current()?.owner })
}

/**
 * What starts the staged files again that wait. Another wiki too: its files may wait behind the next try of a run for the
 * wiki selected before, or that run went past them.
 */
internal fun uploadRetriggers(networks: Flow<*>, sessionChanges: Flow<*>, scopeChanges: Flow<*>): Flow<Unit> =
    merge(networks.map { }, sessionChanges.map { }, scopeChanges.map { })
