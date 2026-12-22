package de.markusressel.mkdocseditor.feature.editor.sync

import android.app.Application
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocsrestclient.AuthorizationProvider
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.ConnectGate
import de.markusressel.mkdocsrestclient.sync.automerge.InMemoryDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.RateLimitDeadlines
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.CloseCode
import de.markusressel.mkdocsrestclient.sync.websocket.WebsocketConnectionHandler
import de.markusressel.mkdocsrestclient.sync.websocket.WebsocketConnectionListener
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the manager does when OkHttp has no room for a message, and with closes it posted for an older connection */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class SendBacklogTest {

    /** a socket that opens at once and answers each message with [answer] */
    private class FakeSocket : WebsocketConnectionHandler(AuthorizationProvider.NONE) {
        var socketListener: WebsocketConnectionListener? = null
        var answer: (String) -> SendResult = { SendResult.SENT }
        val sent = mutableListOf<String>()
        var connects = 0
        private var open = false

        override var isConnected: Boolean
            get() = open
            set(value) {
                open = value
            }

        override fun setListener(listener: WebsocketConnectionListener?) {
            socketListener = listener
        }

        override fun connect(url: String) {
            connects++
            open = true
            socketListener?.onOpen()
        }

        override fun send(message: String, size: Long): SendResult {
            if (!open) return SendResult.NOT_CONNECTED
            return answer(message).also { if (it == SendResult.SENT) sent += message }
        }

        override fun disconnect(code: Int, reason: String) {
            open = false
        }
    }

    private val socket = FakeSocket()
    private val closeCodes = mutableListOf<Int?>()
    private var opened = 0
    private var manager: AutomergeDocumentSyncManager? = null

    @After
    fun stop() {
        manager?.shutdown()
    }

    private fun manager(gate: ConnectGate = ConnectGate.OPEN) = AutomergeDocumentSyncManager(
        websocketBaseUrl = "ws://localhost/",
        origin = "localhost:80",
        authorizationProvider = AuthorizationProvider.NONE,
        documentId = "doc-1",
        store = InMemoryDocumentStore(),
        listener = object : AutomergeDocumentSyncManager.Listener {
            override fun onConnectionStatusChanged(connected: Boolean, closeCode: Int?, throwable: Throwable?) {
                if (connected) opened++ else closeCodes += closeCode
            }
        },
        gate = gate,
        rateLimits = RateLimitDeadlines(),
        connection = socket,
    ).also { manager = it }

    private fun idleMain(forMs: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(forMs))

    private fun hellos() = socket.sent.count { it.contains("\"hello\"") }

    @Test
    fun `a message waits while OkHttp has no room, and goes once it has`() {
        socket.answer = { WebsocketConnectionHandler.SendResult.QUEUE_FULL }
        val manager = manager()
        manager.connect()
        idleMain()
        assertEquals(1, manager.backlogSize, "the hello waits")

        socket.answer = { WebsocketConnectionHandler.SendResult.SENT }
        idleMain(forMs = AutomergeDocumentSyncManager.BACKLOG_RETRY_MS)
        assertEquals(0, manager.backlogSize)
        assertEquals(1, hellos())
        assertTrue(closeCodes.isEmpty())
    }

    @Test
    fun `a new connection drops what waited for the old socket, so its hello goes first`() {
        socket.answer = { WebsocketConnectionHandler.SendResult.QUEUE_FULL }
        val manager = manager()
        manager.connect()
        idleMain()
        assertEquals(1, manager.backlogSize)

        socket.answer = { WebsocketConnectionHandler.SendResult.SENT }
        manager.connect()
        idleMain(forMs = AutomergeDocumentSyncManager.BACKLOG_RETRY_MS * 3)

        assertEquals(2, socket.connects)
        assertEquals(0, manager.backlogSize)
        assertEquals(1, hellos(), "only the hello of the new socket")
    }

    @Test
    fun `two connects in a row send one hello on the new socket`() {
        val manager = manager()
        manager.connect()
        manager.connect()
        // now the onOpen of both sockets runs
        idleMain()

        assertEquals(2, socket.connects)
        assertEquals(1, hellos())

        // a later connection gets its own
        manager.connect()
        idleMain()
        assertEquals(2, hellos())
    }

    @Test
    fun `a socket that opened just before the disconnect does not count as connected`() {
        val manager = manager()
        manager.connect()
        manager.disconnect("Closed")
        idleMain()

        assertEquals(0, hellos())
        assertEquals(0, opened)
    }

    @Test
    fun `a close posted for the old connection does not end a connect that waits for its gate`() {
        val gateOpen = CompletableDeferred<Unit>().apply { complete(Unit) }
        var gate = gateOpen
        // the hello is too large for OkHttp: the manager posts a 1009 close for that connection
        socket.answer = { WebsocketConnectionHandler.SendResult.TOO_LARGE }
        val manager = manager(ConnectGate { gate.await() })
        manager.connect()
        // runs the posted onOpen, which sends the hello and posts the close
        shadowOf(Looper.getMainLooper()).runOneTask()

        // the user tries again before the close ran; the gate holds the new connection back
        gate = CompletableDeferred()
        manager.connect()
        idleMain()

        assertFalse(CloseCode.TOO_LARGE in closeCodes, "the stale close was dropped")
    }

    @Test
    fun `a close of the old socket that runs after a new connect does not end the new connection`() {
        val manager = manager()
        manager.connect()
        idleMain()

        // the old socket closes, and the user connects again before the posted close ran
        socket.socketListener!!.onClosed(CloseCode.GOING_AWAY, null, null)
        manager.connect()
        idleMain()

        assertTrue(closeCodes.isEmpty(), "the stale close was dropped: $closeCodes")
        assertEquals(2, socket.connects)
        assertTrue(manager.isConnected)
        assertEquals(2, hellos())
    }
}
