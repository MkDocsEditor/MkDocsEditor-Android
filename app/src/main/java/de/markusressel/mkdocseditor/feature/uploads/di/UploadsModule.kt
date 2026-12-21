package de.markusressel.mkdocseditor.feature.uploads.di

import com.squareup.moshi.Moshi
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.data.persistence.StagedUploadPersistenceManager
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
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.ServerEvents
import de.markusressel.mkdocseditor.feature.uploads.domain.UploadOwners
import de.markusressel.mkdocseditor.network.NetworkManager
import de.markusressel.mkdocseditor.network.newValues
import de.markusressel.mkdocseditor.service.StagedFilesScheduler
import de.markusressel.mkdocseditor.service.UploadWork
import de.markusressel.mkdocseditor.service.WorkManagerUploadWork
import de.markusressel.mkdocsrestclient.sync.events.ServerEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
        serverEvents: ServerEvents,
        restClient: IMkDocsRestClient,
    ): StagedFilesScheduler = StagedFilesScheduler(
        store = store,
        owner = { owners.current()?.owner },
        work = work,
        resetGate = { registrations.reset() },
        retriggers = merge(networkManager.defaultNetwork.newValues().map { }, authRepository.sessionChanges.map { }),
        reservationsChanged = serverEvents.resyncOn(ServerEvent.ReservationsChanged::class),
        listReservations = { restClient.listReservations() },
    )
}
