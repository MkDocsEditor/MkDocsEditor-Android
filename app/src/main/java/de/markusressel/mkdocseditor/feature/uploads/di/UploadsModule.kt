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
import kotlinx.coroutines.CoroutineScope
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
}
