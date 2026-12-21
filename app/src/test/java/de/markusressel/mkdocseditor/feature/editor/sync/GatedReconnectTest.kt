package de.markusressel.mkdocseditor.feature.editor.sync

import android.app.Application
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocsrestclient.AuthorizationProvider
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.ConnectGate
import de.markusressel.mkdocsrestclient.sync.automerge.InMemoryDocumentStore
import kotlinx.coroutines.CompletableDeferred
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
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

/** The gate of a document's websocket is awaited before the first connect and before every reconnect */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class GatedReconnectTest {

    private val server = MockWebServer()
    private var manager: AutomergeDocumentSyncManager? = null

    @Before
    fun start() {
        // every upgrade is refused with a server error, which the manager answers with a reconnect later
        repeat(5) { server.enqueue(MockResponse.Builder().code(503).build()) }
        server.start()
    }

    @After
    fun stop() {
        manager?.shutdown()
        server.close()
    }

    private fun manager(gate: ConnectGate) = AutomergeDocumentSyncManager(
        websocketBaseUrl = server.url("/").toString().replace("http://", "ws://"),
        origin = "${server.hostName}:${server.port}",
        authorizationProvider = AuthorizationProvider.NONE,
        documentId = "doc-1",
        store = InMemoryDocumentStore(),
        listener = object : AutomergeDocumentSyncManager.Listener {},
        gate = gate,
    ).also { manager = it }

    private fun idleMain(forMs: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(forMs))

    @Test
    fun `nothing reaches the server while the gate is closed, and every reconnect waits for it again`() {
        var opened = CompletableDeferred<Unit>()
        var calls = 0
        manager(ConnectGate {
            calls++
            opened.await()
            Unit
        }).connect()
        idleMain()

        assertEquals(1, calls)
        assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS), "the gate holds the connection back")

        opened.complete(Unit)
        idleMain()
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS), "connects once the gate is open")

        // the refused upgrade comes back on a network thread and is handled on the main thread
        opened = CompletableDeferred()
        val deadline = System.currentTimeMillis() + 10_000
        while (calls < 2 && System.currentTimeMillis() < deadline) {
            idleMain(forMs = AutomergeDocumentSyncManager.RECONNECT_BASE_DELAY_MS)
            Thread.sleep(50)
        }
        assertEquals(2, calls, "the reconnect asks the gate again")
        assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS), "and waits for it")
    }
}
