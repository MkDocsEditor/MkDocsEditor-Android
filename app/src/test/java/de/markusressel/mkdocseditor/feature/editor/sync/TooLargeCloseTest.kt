package de.markusressel.mkdocseditor.feature.editor.sync

import android.app.Application
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocsrestclient.AuthorizationProvider
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.InMemoryDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.CloseCode
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Before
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

/** A connection the server closed with 1009 (`too-large`) is not opened again by the manager */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class TooLargeCloseTest {

    private val server = MockWebServer()
    private var manager: AutomergeDocumentSyncManager? = null
    private val closeCodes = mutableListOf<Int?>()

    /** every upgrade is accepted, and the server closes the socket with [CloseCode.TOO_LARGE] at once */
    private fun tooLarge() = MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.close(CloseCode.TOO_LARGE, "sync message too large")
        }
    }).build()

    @Before
    fun start() {
        repeat(3) { server.enqueue(tooLarge()) }
        server.start()
    }

    @After
    fun stop() {
        manager?.shutdown()
        server.close()
    }

    private fun idleMain(forMs: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(forMs))

    @Test
    fun `a close with 1009 is reported and not followed by a reconnect, only connect tries again`() {
        val manager = AutomergeDocumentSyncManager(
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
        ).also { manager = it }
        manager.connect()
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))

        val deadline = System.currentTimeMillis() + 10_000
        while (CloseCode.TOO_LARGE !in closeCodes && System.currentTimeMillis() < deadline) {
            idleMain()
            Thread.sleep(50)
        }
        assertEquals(listOf<Int?>(CloseCode.TOO_LARGE), closeCodes)

        // longer than every backoff of a reconnect
        idleMain(forMs = AutomergeDocumentSyncManager.RECONNECT_MAX_DELAY_MS * 2)
        assertNull(server.takeRequest(500, TimeUnit.MILLISECONDS), "no reconnect")

        manager.connect()
        idleMain()
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS), "the user tries again")
    }
}
