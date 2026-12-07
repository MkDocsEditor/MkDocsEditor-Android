package de.markusressel.mkdocseditor.feature.backendconfig.common.domain

import de.markusressel.mkdocsrestclient.sync.events.ServerEvent
import de.markusressel.mkdocsrestclient.sync.events.STABLE_CONNECTION_MS
import de.markusressel.mkdocsrestclient.sync.events.reconnectDelayMs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.reflect.KClass

/** how long the socket stays after the app went to the background, so a quick switch to another app costs nothing */
internal const val BACKGROUND_GRACE_MS = 45_000L

/** how long the socket stays after the last subscriber left, so going from one screen to the next costs nothing */
internal const val LAST_SUBSCRIBER_LINGER_MS = 5_000L

/**
 * Coming back to the foreground, a socket that got no message for this long is taken as dead and replaced at once. The
 * server sends a heartbeat every 5 s, so this is two of them.
 */
internal const val STALE_SOCKET_MS = 10_000L

/**
 * How long a socket that looks stale gets to show it is alive after the app comes back: a frozen app reads the heartbeats
 * the server sent meanwhile only after it thawed, so right then even a live socket looks silent.
 */
internal const val STALE_PROBE_MS = 1_500L

/**
 * The server and account the events websocket connects as
 *
 * @param generation counts the changes of the stored sessions, so signing in again, signing out or a kiosk switch
 * connects again, also with the same server
 */
internal data class EventSession(val backendId: Long, val url: String, val generation: Long)

/** the session to connect as, null without a selected server */
internal fun interface EventSessions {
    fun sessions(): Flow<EventSession?>
}

/**
 * Opens one events websocket for [session], see [de.markusressel.mkdocsrestclient.sync.events.eventsConnection]:
 * [ServerEvent.Connected] when it is open, then the changes; fails when it is lost, completes when the server refuses
 * the session.
 *
 * @param onReceived called for every message, also the heartbeats
 */
internal fun interface EventsConnector {
    fun connect(session: EventSession, onReceived: () -> Unit): Flow<ServerEvent>
}

/** whether the app is in the foreground, so at least one activity is started */
internal fun interface AppForeground {
    fun isForeground(): Flow<Boolean>
}

/** the default network of the device, null without one; emits the current one first */
internal fun interface DefaultNetwork {
    fun network(): Flow<Any?>
}

internal fun interface MonotonicClock {
    fun nowMs(): Long
}

/**
 * The one events websocket of the app, shared by everyone who follows the changes on the server. It is open while
 * someone subscribes, the app is in the foreground, and a server is selected, and it belongs to one session: a new
 * server, account or kiosk user closes it and opens one for the new session, and no event of the old one reaches a
 * subscriber after that.
 *
 * **The contract of [ServerEvent.Connected]:** changes that happen while there is no socket are lost. So every
 * subscriber gets [ServerEvent.Connected] first when the socket is open, and again after each new connection, and
 * has to load again what it shows then. [resyncOn] does that for the usual case. Right after a new session, a change of
 * the old one may still come out of a buffer, before the [ServerEvent.Connected] of the new one: that only loads once
 * more.
 *
 * In the background the socket stays for [BACKGROUND_GRACE_MS], then closes; back in the foreground it connects again
 * at once. The grace is an upper bound: Android freezes cached apps, and a frozen app sends no heartbeats, so the
 * server closes the socket after its own timeout of 15 s. That is why coming back checks the socket: one that got no
 * message for [STALE_SOCKET_MS], and none in the [STALE_PROBE_MS] after, is replaced, and so is one that outlived a change of the default network,
 * which is often dead without knowing it. A lost socket is opened again with growing waits while in the foreground,
 * and at once when a network comes back.
 */
@Singleton
internal class ServerEvents @Inject constructor(
    sessions: EventSessions,
    private val connector: EventsConnector,
    appForeground: AppForeground,
    private val defaultNetwork: DefaultNetwork,
    private val clock: MonotonicClock,
    @AppScope private val scope: CoroutineScope,
) {
    /** one socket while it is open */
    private class OpenConnection {
        val changes = MutableSharedFlow<ServerEvent.Change>(extraBufferCapacity = 64)
    }

    private val connection = MutableStateFlow<OpenConnection?>(null)
    private val subscribers = MutableStateFlow(0)
    private val foreground: StateFlow<Boolean> = appForeground.isForeground().stateIn(scope, SharingStarted.Eagerly, false)
    private val lastReceivedAt = AtomicLong(0)

    /** a session the server refused is not tried again until it changes */
    private var refused: EventSession? = null

    /**
     * Every event of the current session: [ServerEvent.Connected] first while the socket is open, then the changes, and
     * [ServerEvent.Connected] again after each new connection
     */
    val all: Flow<ServerEvent> = events { true }

    /**
     * The events [wanted] lets through, as [all]. Each subscriber filters in its own path, so a slow one only keeps
     * what it asked for, and never holds up the socket or the others. What does not fit into its buffer is not lost:
     * it becomes [ServerEvent.Connected] when the subscriber takes that, else each kind it missed comes once more.
     */
    @PublishedApi
    @OptIn(ExperimentalCoroutinesApi::class)
    internal fun events(wanted: (ServerEvent) -> Boolean): Flow<ServerEvent> = flow {
        subscribers.update { it + 1 }
        try {
            emitAll(connection.flatMapLatest { open -> open?.let { eventsOf(it, wanted) } ?: emptyFlow() })
        } finally {
            subscribers.update { it - 1 }
        }
    }

    /** [ServerEvent.Connected] once subscribed, so no change in between is lost, then the changes of [open] */
    private fun eventsOf(open: OpenConnection, wanted: (ServerEvent) -> Boolean): Flow<ServerEvent> = channelFlow {
        val resyncs = wanted(ServerEvent.Connected)
        val missed = LinkedHashSet<ServerEvent>()
        val draining = AtomicBoolean(false)

        fun drain() {
            if (!draining.compareAndSet(false, true)) return
            launch {
                while (true) {
                    val next = synchronized(missed) { missed.firstOrNull()?.also { missed.remove(it) } }
                    if (next != null) {
                        send(next)
                        continue
                    }
                    draining.set(false)
                    // one may have come in after the last look
                    if (synchronized(missed) { missed.isEmpty() } || !draining.compareAndSet(false, true)) break
                }
            }
        }

        open.changes.onSubscription { if (resyncs) send(ServerEvent.Connected) }.collect { change ->
            if (!wanted(change) || trySend(change).isSuccess) return@collect
            synchronized(missed) { missed += if (resyncs) ServerEvent.Connected else change }
            drain()
        }
    }

    /** only the events of type [T], like `of<ServerEvent.TreeChanged>()` */
    inline fun <reified T : ServerEvent> of(): Flow<T> = events { it is T }.filterIsInstance<T>()

    /** only the given changes, without [ServerEvent.Connected] */
    fun anyOf(vararg changes: KClass<out ServerEvent.Change>): Flow<ServerEvent.Change> {
        val types = changes.toSet()
        return events { it::class in types }.filterIsInstance<ServerEvent.Change>()
    }

    /** when to load again: on [ServerEvent.Connected] and on each of the given changes */
    fun resyncOn(vararg changes: KClass<out ServerEvent.Change>): Flow<Unit> {
        val types = changes.toSet()
        return events { it == ServerEvent.Connected || it::class in types }.map { }
    }

    init {
        scope.launch { drive(sessions.sessions()) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun drive(sessions: Flow<EventSession?>) {
        val subscribed = subscribers.map { it > 0 }.distinctUntilChanged()
            .transformLatest {
                if (it) {
                    emit(true)
                } else {
                    delay(LAST_SUBSCRIBER_LINGER_MS)
                    // screens stop following when the app goes to the background; the grace decides then, and they
                    // get the linger again to subscribe when it comes back
                    if (!foreground.value) {
                        // after the grace there is no socket to keep, and coming back waits for a subscriber
                        val back = withTimeoutOrNull(BACKGROUND_GRACE_MS - LAST_SUBSCRIBER_LINGER_MS) { foreground.first { it } }
                        if (back != null) delay(LAST_SUBSCRIBER_LINGER_MS)
                    }
                    emit(false)
                }
            }
            .onStart { emit(false) }
        val inForegroundOrGrace = foreground
            .transformLatest { if (it) emit(true) else { delay(BACKGROUND_GRACE_MS); emit(false) } }
            .onStart { emit(false) }
        combine(sessions.distinctUntilChanged(), subscribed, inForegroundOrGrace) { session, wanted, shown ->
            session.takeIf { wanted && shown }
        }.distinctUntilChanged().collectLatest { session -> if (session != null) keepConnected(session) }
    }

    /** connects, and connects again after each loss, until cancelled */
    private suspend fun keepConnected(session: EventSession): Unit = coroutineScope {
        if (refused == session) return@coroutineScope
        // a state, so only a real change of the network counts, not a new subscriber that hears the current one again
        val network = defaultNetwork.network().stateIn(this)
        var attempt = 0L
        while (true) {
            val startedAt = clock.nowMs()
            when (val end = connectOnce(session, network)) {
                End.Refused -> {
                    Timber.i("The server refused the events websocket of backend ${session.backendId}")
                    refused = session
                    awaitCancellation()
                }

                End.Replaced -> attempt = 0

                is End.Lost -> {
                    if (end.openedAt != null && clock.nowMs() - end.openedAt >= STABLE_CONNECTION_MS) attempt = 0
                    // a waiting socket comes back at once with the app or the network, and then starts over too
                    if (waitToReconnect(reconnectDelayMs(attempt), network)) attempt = 0 else attempt++
                }
            }
            Timber.d("Connecting the events websocket again, ${clock.nowMs() - startedAt} ms after the last try")
        }
    }

    private sealed interface End {
        data object Refused : End

        /** closed on purpose for a fresh one */
        data object Replaced : End
        data class Lost(val openedAt: Long?) : End
    }

    private suspend fun connectOnce(session: EventSession, network: StateFlow<Any?>): End = coroutineScope {
        val open = OpenConnection()
        var openedAt: Long? = null
        val opened = CompletableDeferred<Unit>()
        val socket = async {
            try {
                connector.connect(session) { lastReceivedAt.set(clock.nowMs()) }.collect { event ->
                    when (event) {
                        ServerEvent.Connected -> {
                            openedAt = clock.nowMs()
                            lastReceivedAt.set(clock.nowMs())
                            connection.value = open
                            opened.complete(Unit)
                        }

                        is ServerEvent.Change -> open.changes.emit(event)
                    }
                }
                End.Refused
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "The events websocket was lost")
                End.Lost(openedAt)
            }
        }
        val replace = async { replacementNeeded(network, opened) }
        try {
            select {
                socket.onAwait { it }
                replace.onAwait { End.Replaced }
            }
        } finally {
            socket.cancel()
            replace.cancel()
            connection.compareAndSet(open, null)
        }
    }

    /** returns once the socket is probably dead: back in the foreground after silence, or on another network */
    private suspend fun replacementNeeded(network: StateFlow<Any?>, opened: CompletableDeferred<Unit>): Unit = coroutineScope {
        val networkAtStart = network.value
        val stale = async {
            // a slow handshake is not a silent socket; one stuck on the old network goes with the network check
            opened.await()
            while (true) {
                nextStart()
                val startedAt = clock.nowMs()
                if (startedAt - lastReceivedAt.get() <= STALE_SOCKET_MS) continue
                delay(STALE_PROBE_MS)
                if (lastReceivedAt.get() < startedAt) return@async
            }
        }
        val otherNetwork = async { network.first { it != null && it != networkAtStart } }
        select {
            stale.onAwait { }
            otherNetwork.onAwait { }
        }
        stale.cancel()
        otherNetwork.cancel()
    }

    /** @return true when it ended early, because the app came to the foreground or a network came */
    private suspend fun waitToReconnect(delayMs: Long, network: StateFlow<Any?>): Boolean = coroutineScope {
        val timer = async {
            delay(delayMs)
            // in the background the next try waits for the app
            foreground.first { it }
            false
        }
        val started = async { nextStart(); true }
        val networkAtStart = network.value
        val networkBack = async { network.first { it != null && it != networkAtStart && foreground.value }; true }
        try {
            select {
                timer.onAwait { it }
                started.onAwait { it }
                networkBack.onAwait { it }
            }
        } finally {
            timer.cancel()
            started.cancel()
            networkBack.cancel()
        }
    }

    /** returns when the app comes to the foreground the next time */
    private suspend fun nextStart() {
        foreground.dropWhile { it }.first { it }
    }
}
