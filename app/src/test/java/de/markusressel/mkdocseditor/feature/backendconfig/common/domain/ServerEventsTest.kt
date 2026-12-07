package de.markusressel.mkdocseditor.feature.backendconfig.common.domain

import de.markusressel.mkdocseditor.feature.backendconfig.common.data.eventSessions
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.BackendConfig
import de.markusressel.mkdocseditor.feature.auth.backendConfig
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.CompletableDeferred
import de.markusressel.mkdocsrestclient.sync.events.ServerEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ServerEventsTest {

    private val foreground = MutableStateFlow(true)
    private val network = MutableStateFlow<Any?>("wifi")
    private val session = MutableStateFlow<EventSession?>(EventSession(1, "ws://wiki/events/ws/", 0))

    /** one socket of [FakeConnector], open until [lose], [refuse] or the cancel of its collector */
    private class FakeSocket(val session: EventSession, val openedAt: Long, private val onReceived: () -> Unit) {
        val changes = Channel<ServerEvent.Change>(Channel.UNLIMITED)
        var closed = false

        fun send(change: ServerEvent.Change) {
            onReceived()
            changes.trySend(change)
        }

        /** a heartbeat of the server */
        fun heartbeat() = onReceived()

        fun lose() = changes.close(IOException("lost"))
        fun refuse() = changes.close()
    }

    private inner class FakeConnector : EventsConnector {
        val sockets = mutableListOf<FakeSocket>()
        val open get() = sockets.filter { !it.closed }

        /** the server answers the heartbeats; false is a socket that died without knowing it */
        var heartbeats = true

        /** each try to connect fails */
        var failing = false

        /** how long the server takes to accept a socket */
        var handshakeMs = 0L

        lateinit var scope: TestScope

        override fun connect(session: EventSession, onReceived: () -> Unit): Flow<ServerEvent> = channelFlow {
            val socket = FakeSocket(session, scope.currentTime, onReceived).also { sockets += it }
            try {
                if (failing) throw IOException("no connection")
                delay(handshakeMs)
                send(ServerEvent.Connected)
                launch {
                    while (true) {
                        delay(5_000)
                        if (heartbeats) onReceived()
                    }
                }
                for (change in socket.changes) send(change)
                // the server refused the session
                close()
            } finally {
                socket.closed = true
            }
        }
    }

    private val connector = FakeConnector()

    private fun TestScope.serverEvents(sessions: EventSessions = EventSessions { session }): ServerEvents {
        connector.scope = this
        return ServerEvents(
            sessions = sessions,
            connector = connector,
            appForeground = { foreground },
            defaultNetwork = { network },
            clock = { currentTime },
            scope = backgroundScope,
        )
    }

    private fun <T> TestScope.collect(flow: Flow<T>): MutableList<T> {
        val received = mutableListOf<T>()
        backgroundScope.launch { flow.collect { received += it } }
        runCurrent()
        return received
    }

    @Test
    fun `all subscribers share one socket, and a late one is told it is connected`() = runTest {
        val events = serverEvents()
        val first = collect(events.all)
        val second = collect(events.all)

        connector.open.single().send(ServerEvent.TreeChanged)
        runCurrent()
        val late = collect(events.all)

        assertEquals(1, connector.sockets.size)
        assertEquals(listOf(ServerEvent.Connected, ServerEvent.TreeChanged), first)
        assertEquals(listOf(ServerEvent.Connected, ServerEvent.TreeChanged), second)
        assertEquals(listOf<ServerEvent>(ServerEvent.Connected), late)
    }

    @Test
    fun `the socket stays a moment after the last subscriber left, so the next screen gets it`() = runTest {
        val events = serverEvents()
        val subscriber = backgroundScope.launch { events.all.collect {} }
        runCurrent()
        subscriber.cancel()

        advanceTimeBy(4_000)
        val next = collect(events.all)
        assertEquals(1, connector.sockets.size)
        assertEquals(listOf<ServerEvent>(ServerEvent.Connected), next)
    }

    @Test
    fun `without subscribers the socket closes after the linger`() = runTest {
        val events = serverEvents()
        val subscriber = backgroundScope.launch { events.all.collect {} }
        runCurrent()
        subscriber.cancel()

        advanceTimeBy(LAST_SUBSCRIBER_LINGER_MS - 1)
        assertEquals(1, connector.open.size)
        advanceTimeBy(2)
        assertEquals(0, connector.open.size)
    }

    @Test
    fun `subscribers get only the events they asked for`() = runTest {
        val events = serverEvents()
        val audiences = collect(events.of<ServerEvent.FeedAudiencesChanged>())
        val pins = collect(events.anyOf(ServerEvent.PinsChanged::class, ServerEvent.FeedChanged::class))
        val tree = collect(events.resyncOn(ServerEvent.TreeChanged::class))

        val socket = connector.open.single()
        listOf(ServerEvent.TreeChanged, ServerEvent.PinsChanged, ServerEvent.FeedAudiencesChanged, ServerEvent.SearchHistoryChanged)
            .forEach(socket::send)
        runCurrent()

        assertEquals(listOf(ServerEvent.FeedAudiencesChanged), audiences)
        assertEquals(listOf<ServerEvent.Change>(ServerEvent.PinsChanged), pins)
        // once for the connect and once for the change
        assertEquals(listOf(Unit, Unit), tree)
    }

    @Test
    fun `back from another app within the grace, the socket is still there`() = runTest {
        val events = serverEvents()
        val received = collect(events.all)

        foreground.value = false
        advanceTimeBy(30_000)
        foreground.value = true
        runCurrent()

        assertEquals(1, connector.sockets.size)
        assertEquals(listOf<ServerEvent>(ServerEvent.Connected), received)
    }

    @Test
    fun `after the grace the socket closes, and coming back connects again at once`() = runTest {
        val events = serverEvents()
        val received = collect(events.all)

        foreground.value = false
        advanceTimeBy(BACKGROUND_GRACE_MS + 1)
        assertEquals(0, connector.open.size)

        foreground.value = true
        runCurrent()
        assertEquals(2, connector.sockets.size)
        assertEquals(1, connector.open.size)
        assertEquals(listOf<ServerEvent>(ServerEvent.Connected, ServerEvent.Connected), received)
    }

    @Test
    fun `a socket that went silent in the background is replaced at once when the app comes back`() = runTest {
        val events = serverEvents()
        val received = collect(events.all)

        // frozen in the background: the server closed the socket, and nobody noticed
        connector.heartbeats = false
        foreground.value = false
        advanceTimeBy(STALE_SOCKET_MS + 1_000)
        foreground.value = true
        advanceTimeBy(STALE_PROBE_MS + 1)

        assertEquals(2, connector.sockets.size)
        assertTrue(connector.sockets.first().closed)
        assertEquals(listOf<ServerEvent>(ServerEvent.Connected, ServerEvent.Connected), received)
    }

    @Test
    fun `another default network replaces the socket at once`() = runTest {
        val events = serverEvents()
        collect(events.all)

        network.value = "cellular"
        runCurrent()

        assertEquals(2, connector.sockets.size)
        assertTrue(connector.sockets.first().closed)
        assertEquals(currentTime, connector.sockets.last().openedAt)
    }

    @Test
    fun `a new session closes the old socket, and its events do not reach the new one`() = runTest {
        val events = serverEvents()
        val received = collect(events.all)
        val old = connector.open.single()

        session.value = EventSession(2, "ws://other/events/ws/", 0)
        runCurrent()
        old.send(ServerEvent.TreeChanged)
        runCurrent()

        assertTrue(old.closed)
        assertEquals(2L, connector.open.single().session.backendId)
        assertEquals(listOf<ServerEvent>(ServerEvent.Connected, ServerEvent.Connected), received)

        // signing in again on the same server is a new session too
        session.value = EventSession(2, "ws://other/events/ws/", 1)
        runCurrent()
        assertEquals(3, connector.sockets.size)
        assertEquals(1L, connector.open.single().session.generation)
    }

    @Test
    fun `a lost socket is tried again with growing waits`() = runTest {
        connector.failing = true
        val events = serverEvents()
        collect(events.all)

        advanceTimeBy(7_001)

        assertEquals(listOf(0L, 1_000L, 3_000L, 7_000L), connector.sockets.map { it.openedAt })
    }

    @Test
    fun `a network that comes back connects at once, without waiting`() = runTest {
        connector.failing = true
        val events = serverEvents()
        collect(events.all)
        network.value = null
        advanceTimeBy(1_500)
        val tries = connector.sockets.size

        connector.failing = false
        network.value = "wifi"
        runCurrent()

        assertEquals(tries + 1, connector.sockets.size)
        assertEquals(1, connector.open.size)
    }

    @Test
    fun `a socket lost in the background waits for the app to come back`() = runTest {
        val events = serverEvents()
        collect(events.all)

        foreground.value = false
        connector.open.single().lose()
        advanceTimeBy(10_000)
        assertEquals(1, connector.sockets.size)

        foreground.value = true
        runCurrent()
        assertEquals(2, connector.sockets.size)
        assertEquals(1, connector.open.size)
    }

    @Test
    fun `a refused session is not tried again until the session changes`() = runTest {
        val events = serverEvents()
        collect(events.all)

        connector.open.single().refuse()
        advanceTimeBy(120_000)
        assertEquals(1, connector.sockets.size)

        session.value = EventSession(1, "ws://wiki/events/ws/", 1)
        runCurrent()
        assertEquals(2, connector.sockets.size)
        assertEquals(1, connector.open.size)
    }

    @Test
    fun `a socket that answers right after the app thawed is kept`() = runTest {
        val events = serverEvents()
        val received = collect(events.all)
        val socket = connector.open.single()

        // frozen in the background, so the heartbeats of the server wait in the buffer
        connector.heartbeats = false
        foreground.value = false
        advanceTimeBy(STALE_SOCKET_MS + 1_000)
        foreground.value = true
        runCurrent()
        socket.heartbeat()
        advanceTimeBy(STALE_PROBE_MS + 1)

        assertEquals(1, connector.sockets.size)
        assertEquals(listOf<ServerEvent>(ServerEvent.Connected), received)
    }

    @Test
    fun `screens that stop following in the background do not end the grace`() = runTest {
        val events = serverEvents()
        val screen = backgroundScope.launch { events.all.collect {} }
        runCurrent()

        // the screen stops with the app
        foreground.value = false
        screen.cancel()
        advanceTimeBy(30_000)
        assertEquals(1, connector.open.size)

        foreground.value = true
        val again = collect(events.all)
        assertEquals(1, connector.sockets.size)
        assertEquals(listOf<ServerEvent>(ServerEvent.Connected), again)
    }

    @Test
    fun `a subscriber that is stuck holds up neither the socket nor the others, and loads again afterwards`() = runTest {
        val events = serverEvents()
        val gate = CompletableDeferred<Unit>()
        val stuck = mutableListOf<ServerEvent>()
        backgroundScope.launch { events.all.collect { stuck += it; gate.await() } }
        val others = collect(events.all)

        val socket = connector.open.single()
        repeat(200) { socket.send(ServerEvent.TreeChanged) }
        runCurrent()
        assertEquals(201, others.size)

        gate.complete(Unit)
        runCurrent()
        assertEquals(1, connector.sockets.size)
        assertTrue(stuck.size < 201)
        // what did not fit comes as one resync
        assertEquals(ServerEvent.Connected, stuck.last())
    }

    @Test
    fun `a slow handshake is not taken for a silent socket`() = runTest {
        connector.handshakeMs = 20_000
        connector.heartbeats = false
        val events = serverEvents()
        val received = collect(events.all)

        advanceTimeBy(12_000)
        foreground.value = false
        advanceTimeBy(500)
        foreground.value = true
        advanceTimeBy(STALE_PROBE_MS + 1)
        advanceTimeBy(8_000)

        assertEquals(1, connector.sockets.size)
        assertEquals(listOf<ServerEvent>(ServerEvent.Connected), received)
    }

    @Test
    fun `without subscribers after the grace, coming back connects only when someone subscribes`() = runTest {
        val events = serverEvents()
        val screen = backgroundScope.launch { events.all.collect {} }
        runCurrent()

        foreground.value = false
        screen.cancel()
        advanceTimeBy(BACKGROUND_GRACE_MS + 1)
        assertEquals(0, connector.open.size)

        foreground.value = true
        advanceTimeBy(LAST_SUBSCRIBER_LINGER_MS + 1)
        assertEquals(1, connector.sockets.size)

        val again = collect(events.all)
        assertEquals(2, connector.sockets.size)
        assertEquals(listOf<ServerEvent>(ServerEvent.Connected), again)
    }

    @Test
    fun `a subscriber that leaves before the socket is open is not counted any more`() = runTest {
        connector.handshakeMs = 3_000
        val events = serverEvents()
        val early = backgroundScope.launch { events.all.collect {} }
        advanceTimeBy(1_000)
        early.cancel()

        advanceTimeBy(LAST_SUBSCRIBER_LINGER_MS + 1)
        assertEquals(0, connector.open.size)
        advanceTimeBy(60_000)
        assertEquals(1, connector.sockets.size)
    }

    @Test
    fun `a refused session is tried once more after signing in on that server, and not for another server`() = runTest {
        val selected = MutableStateFlow<BackendConfig?>(backendConfig(1))
        val sessionChanges = MutableSharedFlow<Long>(extraBufferCapacity = 8)
        val events = serverEvents(EventSessions { eventSessions(selected, sessionChanges) })
        collect(events.all)

        connector.open.single().refuse()
        advanceTimeBy(120_000)
        assertEquals(1, connector.sockets.size)

        sessionChanges.emit(2)
        advanceTimeBy(120_000)
        assertEquals(1, connector.sockets.size)

        sessionChanges.emit(1)
        runCurrent()
        assertEquals(2, connector.sockets.size)
        connector.open.single().refuse()
        advanceTimeBy(120_000)
        assertEquals(2, connector.sockets.size)
    }

    @Test
    fun `a stuck subscriber of only some changes gets each kind it missed once more`() = runTest {
        val events = serverEvents()
        val gate = CompletableDeferred<Unit>()
        val stuck = mutableListOf<ServerEvent.Change>()
        backgroundScope.launch { events.anyOf(ServerEvent.PinsChanged::class, ServerEvent.FeedChanged::class).collect { stuck += it; gate.await() } }
        runCurrent()

        val socket = connector.open.single()
        repeat(200) { socket.send(ServerEvent.PinsChanged) }
        socket.send(ServerEvent.FeedChanged)
        // not asked for, so it takes no room
        repeat(200) { socket.send(ServerEvent.TreeChanged) }
        runCurrent()
        gate.complete(Unit)
        runCurrent()

        assertTrue(stuck.size < 201)
        assertEquals(setOf(ServerEvent.PinsChanged, ServerEvent.FeedChanged), stuck.takeLast(2).toSet())
    }

    @Test
    fun `a handshake stuck on the old network gives way to the new one at once`() = runTest {
        connector.handshakeMs = 60_000
        val events = serverEvents()
        collect(events.all)

        advanceTimeBy(1_000)
        network.value = "cellular"
        runCurrent()

        assertEquals(2, connector.sockets.size)
        assertTrue(connector.sockets.first().closed)
    }
}
