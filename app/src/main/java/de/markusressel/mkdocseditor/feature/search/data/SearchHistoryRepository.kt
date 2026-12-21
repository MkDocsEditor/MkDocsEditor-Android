package de.markusressel.mkdocseditor.feature.search.data

import de.markusressel.mkdocseditor.auth.api.ServerFeature
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.feature.auth.common.data.AuthBackends
import de.markusressel.mkdocseditor.feature.common.data.ServerFeatures
import de.markusressel.mkdocseditor.feature.search.domain.SearchHistoryEntries
import de.markusressel.mkdocseditor.feature.search.domain.SearchHistoryEntry
import de.markusressel.mkdocseditor.feature.search.domain.SearchHistoryOutbox
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The recent searches. On a server with the feature `search-history` they belong to the account and are synced with
 * its other devices, see docs/search-history.md of the backend: this device shows the last answer of the server with
 * its own searches on top at once, also offline, and sends them when it can. Elsewhere, and while the user is not
 * signed in, they stay on this device as before.
 */
@Singleton
internal class SearchHistoryRepository(
    private val store: SearchHistoryStore,
    private val deviceHistory: RecentSearchStore,
    private val account: suspend () -> SearchHistoryAccount?,
    private val serverHasHistory: suspend () -> Boolean,
    private val server: SearchHistoryServer,
    private val requestSync: () -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Inject
    constructor(
        store: SearchHistoryStore,
        deviceHistory: RecentSearchStore,
        backends: AuthBackends,
        authRepository: AuthRepository,
        features: ServerFeatures,
        server: RestSearchHistoryServer,
        scheduler: SearchHistorySyncScheduler,
    ) : this(
        store = store,
        deviceHistory = deviceHistory,
        account = {
            backends.selected()?.let { config ->
                authRepository.session(config.id)?.username?.let { SearchHistoryAccount(config.id, it) }
            }
        },
        serverHasHistory = { features.has(ServerFeature.SEARCH_HISTORY) },
        server = server,
        requestSync = scheduler::request,
    )

    /** for changes of the outbox and of the server's answer, which come from different coroutines */
    private val storeLock = Mutex()

    /** one sync at a time, so two of them do not both remove what they sent */
    private val syncLock = Mutex()

    private val version = MutableStateFlow(0)

    /** the last used term first */
    val terms: Flow<List<String>> = version.map { current() }

    private suspend fun current(): List<String> {
        val account = account()
        return if (account != null && store.isSynced(account)) {
            storeLock.withLock { shown(account) }.map { it.term }
        } else {
            deviceHistory.load()
        }
    }

    private fun shown(account: SearchHistoryAccount) = SearchHistoryEntries.shown(store.server(account), store.outbox(account))

    /** a search counts when it was submitted or led somewhere */
    suspend fun remember(term: String) {
        val cleaned = SearchHistoryEntries.cleaned(term)
        if (cleaned.isEmpty()) return
        change(
            onServer = { account -> SearchHistoryEntries.withUse(store.outbox(account), SearchHistoryEntry(cleaned, now())) },
            // the first sync moves it to the server, if it has a history
            onDevice = { deviceHistory.remember(cleaned) },
        )
    }

    /** removes [term] from the history, on the other devices of the account too */
    suspend fun forget(term: String) = change(
        onServer = { account -> SearchHistoryEntries.withDeletion(store.outbox(account), shown(account), term, now()) },
        onDevice = { deviceHistory.forget(term) },
    )

    /** removes every term, on the other devices of the account too */
    suspend fun clear() = change(
        onServer = { account -> SearchHistoryEntries.withClear(store.outbox(account), shown(account), now()) },
        onDevice = { deviceHistory.clear() },
    )

    private suspend fun change(onServer: (SearchHistoryAccount) -> SearchHistoryOutbox, onDevice: () -> Unit) {
        val account = account()
        if (account != null && store.isSynced(account)) {
            storeLock.withLock { store.setOutbox(account, onServer(account)) }
        } else {
            onDevice()
        }
        version.update { it + 1 }
        requestSync()
    }

    /**
     * Sends the outbox of the signed in account and keeps the answer of the server. Only the sent changes leave the
     * outbox, so a change made meanwhile is sent the next time.
     *
     * @return false when it should be tried again later
     */
    suspend fun sync(): Boolean = syncLock.withLock {
        val account = account() ?: return true
        if (!store.isSynced(account)) {
            if (!serverHasHistory()) return true
            moveDeviceHistory(account)
        }

        val sent = storeLock.withLock { store.outbox(account) }
        val answer = try {
            server.sync(account, sent) ?: return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Could not sync the search history")
            return false
        }
        // the answer belongs to the account that was signed in when it was asked for
        if (account() != account) return false

        storeLock.withLock {
            store.setServer(account, answer)
            store.setOutbox(account, store.outbox(account).without(sent))
        }
        version.update { it + 1 }
        true
    }

    private suspend fun moveDeviceHistory(account: SearchHistoryAccount) = storeLock.withLock {
        if (!store.deviceHistoryMoved) {
            val terms = SearchHistoryEntries.fromDevice(deviceHistory.load(), now())
            val outbox = store.outbox(account)
            store.setOutbox(account, outbox.copy(entries = SearchHistoryEntries.merged(outbox.entries, terms)))
            store.deviceHistoryMoved = true
        }
        store.markSynced(account)
    }
}
