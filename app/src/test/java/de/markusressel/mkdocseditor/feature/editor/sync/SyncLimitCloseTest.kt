package de.markusressel.mkdocseditor.feature.editor.sync

import android.app.Application
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocsrestclient.AuthorizationProvider
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.InMemoryDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.RateLimitDeadlines
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.CloseCode
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The closes of the sync limits (docs/sync-protocol.md "Limits"): 1009 is not reconnected, 1013 only after a while */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class SyncLimitCloseTest {

    private val server = MockWebServer()
    private val managers = mutableListOf<AutomergeDocumentSyncManager>()
    private val closeCodes = mutableListOf<Int?>()
    private val rateLimits = RateLimitDeadlines()

    @After
    fun stop() {
        managers.forEach { it.shutdown() }
        server.close()
    }

    /** every upgrade is accepted, and the server closes the socket with [code] at once */
    private fun startServer(code: Int) {
        repeat(3) {
            server.enqueue(MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.close(code, "limit")
                }
            }).build())
        }
        server.start()
    }

    private fun idleMain(forMs: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(forMs))

    private fun newManager() = AutomergeDocumentSyncManager(
            websocketBaseUrl = server.url("/").toString().replace("http://", "ws://"),
            origin = "${server.hostName}:${server.port}",
            authorizationProvider = AuthorizationProvider.NONE,
            documentId = "doc-1",
            store = InMemoryDocumentStore(),
            listener = object : AutomergeDocumentSyncManager.Listener {
                override fun onConnectionStatusChanged(connected: Boolean, closeCode: Int?, throwable: Throwable?) {
                    if (!connected) closeCodes += closeCode
                }
            },
            rateLimits = rateLimits,
        ).also { managers += it }

    /** connects and waits until the server closed the connection with [code] */
    private fun connectUntilClosed(code: Int): AutomergeDocumentSyncManager {
        val manager = newManager()
        manager.connect()
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))

        val deadline = System.currentTimeMillis() + 10_000
        while (code !in closeCodes && System.currentTimeMillis() < deadline) {
            idleMain()
            Thread.sleep(50)
        }
        assertEquals(listOf<Int?>(code), closeCodes)
        return manager
    }

    @Test
    fun `a close with 1009 is reported and not followed by a reconnect, only connect tries again`() {
        startServer(CloseCode.TOO_LARGE)
        val manager = connectUntilClosed(CloseCode.TOO_LARGE)

        // longer than every backoff of a reconnect
        idleMain(forMs = AutomergeDocumentSyncManager.RECONNECT_MAX_DELAY_MS * 2)
        assertNull(server.takeRequest(500, TimeUnit.MILLISECONDS), "no reconnect")

        manager.connect()
        idleMain()
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS), "the user tries again")
    }

    @Test
    fun `a close with 1013 reconnects, but not before 10 seconds, also when asked to connect meanwhile`() {
        startServer(CloseCode.RATE_LIMITED)
        val manager = connectUntilClosed(CloseCode.RATE_LIMITED)

        // a retry of the user, a network change or a new manager of the same page (the background upload)
        manager.connect()
        newManager().connect()
        idleMain(forMs = AutomergeDocumentSyncManager.RATE_LIMITED_MIN_DELAY_MS - 1_000)
        assertNull(server.takeRequest(500, TimeUnit.MILLISECONDS), "still waiting")

        idleMain(forMs = 1_000)
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS), "reconnects after the wait")
    }
}
