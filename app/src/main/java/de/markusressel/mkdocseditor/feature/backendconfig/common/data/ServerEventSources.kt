package de.markusressel.mkdocseditor.feature.backendconfig.common.data

import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.AccountAuthorization
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.AppForeground
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.AppScope
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.DefaultNetwork
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.EventSession
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.EventSessions
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.EventsConnector
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.GetCurrentBackendConfigFlowUseCase
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.MonotonicClock
import de.markusressel.mkdocseditor.network.NetworkManager
import de.markusressel.mkdocsrestclient.sync.events.ServerEvent
import de.markusressel.mkdocsrestclient.sync.events.eventsConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.scan
import javax.inject.Inject
import javax.inject.Singleton

/** the selected server, and a new generation with every change of the stored sessions */
internal class SelectedEventSessions @Inject constructor(
    private val getCurrentBackendConfigFlowUseCase: GetCurrentBackendConfigFlowUseCase,
    private val authRepository: AuthRepository,
) : EventSessions {
    override fun sessions(): Flow<EventSession?> =
        eventSessions(flow { emitAll(getCurrentBackendConfigFlowUseCase()) }, authRepository.sessionChanges)
}

/**
 * @param sessionChanges the ids of the backends whose stored session changed; only those of the selected one count,
 * so signing in on another server does not connect again
 */
internal fun eventSessions(selected: Flow<BackendConfig?>, sessionChanges: Flow<Long>): Flow<EventSession?> = combine(
    selected,
    sessionChanges.scan(emptyMap<Long, Long>()) { generations, id -> generations + (id to (generations[id] ?: 0) + 1) },
) { config, generations ->
    config?.serverConfig?.let { EventSession(config.id, it.eventsWebsocketUrl, generations[config.id] ?: 0) }
}.distinctUntilChanged()

internal class WebsocketEventsConnector @Inject constructor(
    private val authRepository: AuthRepository,
) : EventsConnector {
    override fun connect(session: EventSession, onReceived: () -> Unit): Flow<ServerEvent> {
        val authorization = AccountAuthorization(authRepository, session.backendId, account = "")
        return eventsConnection(
            url = session.url,
            authorizationProvider = authorization,
            onRefused = authorization::onRefused,
            onReceived = onReceived,
        )
    }
}

internal class ProcessForeground @Inject constructor() : AppForeground {
    override fun isForeground(): Flow<Boolean> = ProcessLifecycleOwner.get().lifecycle.currentStateFlow
        .map { it.isAtLeast(Lifecycle.State.STARTED) }
        // the lifecycle is read on the main thread
        .flowOn(Dispatchers.Main.immediate)
}

internal class DeviceDefaultNetwork @Inject constructor(
    private val networkManager: NetworkManager,
) : DefaultNetwork {
    override fun network(): Flow<Any?> = networkManager.defaultNetwork
}

@Module
@InstallIn(SingletonComponent::class)
internal abstract class ServerEventsModule {
    @Binds
    abstract fun bindSessions(impl: SelectedEventSessions): EventSessions

    @Binds
    abstract fun bindConnector(impl: WebsocketEventsConnector): EventsConnector

    @Binds
    abstract fun bindForeground(impl: ProcessForeground): AppForeground

    @Binds
    abstract fun bindNetwork(impl: DeviceDefaultNetwork): DefaultNetwork

    companion object {
        @Provides
        fun provideClock(): MonotonicClock = MonotonicClock { SystemClock.elapsedRealtime() }

        @Provides
        @Singleton
        @AppScope
        fun provideAppScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}
