package de.markusressel.mkdocseditor.feature.editor.sync

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocsrestclient.AuthorizationProvider
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.InMemoryDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.RateLimitDeadlines
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.CloseCode
import de.markusressel.mkdocsrestclient.sync.websocket.WebsocketConnectionHandler
import de.markusressel.mkdocsrestclient.sync.websocket.WebsocketConnectionListener
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The closes of the sync limits (docs/sync-protocol.md "Limits"): 1009 is not reconnected, 1013 only after a while */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class SyncLimitCloseTest {

    /** a socket that the server accepts and closes with [code] at once, all on the clock of the main thread */
    private class ClosingSocket(private val code: Int, private val connects: MutableList<Long>) : WebsocketConnectionHandler(AuthorizationProvider.NONE) {
        private var socketListener: WebsocketConnectionListener? = null

        override fun setListener(listener: WebsocketConnectionListener?) {
            socketListener = listener
        }

        override fun connect(url: String) {
            connects += SystemClock.elapsedRealtime()
            socketListener?.onOpen()
            socketListener?.onClosed(code)
        }

        override fun send(message: String, size: Long) = SendResult.NOT_CONNECTED

        override fun disconnect(code: Int, reason: String) = Unit
    }

    private val managers = mutableListOf<AutomergeDocumentSyncManager>()
    private val closeCodes = mutableListOf<Int?>()
    private val rateLimits = RateLimitDeadlines()

    /** when the managers connected */
    private val connects = mutableListOf<Long>()

    @After
    fun stop() {
        managers.forEach { it.shutdown() }
    }

    private fun idleMain(forMs: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(forMs))

    private fun newManager(code: Int) = AutomergeDocumentSyncManager(
            websocketBaseUrl = "ws://localhost/",
            origin = "localhost:80",
            authorizationProvider = AuthorizationProvider.NONE,
            documentId = "doc-1",
            store = InMemoryDocumentStore(),
            listener = object : AutomergeDocumentSyncManager.Listener {
                override fun onConnectionStatusChanged(connected: Boolean, closeCode: Int?, throwable: Throwable?) {
                    if (!connected) closeCodes += closeCode
                }
            },
            connection = ClosingSocket(code, connects),
            rateLimits = rateLimits,
        ).also { managers += it }

    private fun connectUntilClosed(code: Int): AutomergeDocumentSyncManager {
        val manager = newManager(code)
        manager.connect()
        idleMain()
        assertEquals(1, connects.size)
        assertEquals(listOf<Int?>(code), closeCodes)
        return manager
    }

    @Test
    fun `a close with 1009 is reported and not followed by a reconnect, only connect tries again`() {
        val manager = connectUntilClosed(CloseCode.TOO_LARGE)

        // longer than every backoff of a reconnect
        idleMain(forMs = AutomergeDocumentSyncManager.RECONNECT_MAX_DELAY_MS * 2)
        assertEquals(1, connects.size, "no reconnect")

        manager.connect()
        idleMain()
        assertEquals(2, connects.size, "the user tries again")
    }

    @Test
    fun `a close with 1013 reconnects, but not before 10 seconds, also when asked to connect meanwhile`() {
        val manager = connectUntilClosed(CloseCode.RATE_LIMITED)

        // a retry of the user, a network change or a new manager of the same page (the background upload)
        manager.connect()
        newManager(CloseCode.RATE_LIMITED).connect()
        idleMain(forMs = AutomergeDocumentSyncManager.RATE_LIMITED_MIN_DELAY_MS - 1_000)
        assertEquals(1, connects.size, "still waiting")

        idleMain(forMs = 1_000)
        assertTrue(connects.size > 1, "reconnects after the wait")
        assertTrue(connects[1] - connects[0] >= AutomergeDocumentSyncManager.RATE_LIMITED_MIN_DELAY_MS)
    }
}
