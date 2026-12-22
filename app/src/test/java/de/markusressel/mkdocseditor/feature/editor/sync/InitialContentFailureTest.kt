package de.markusressel.mkdocseditor.feature.editor.sync

import de.markusressel.mkdocsrestclient.sync.text.TextSplice
import de.markusressel.mkdocsrestclient.sync.automerge.newStoredPage
import de.markusressel.mkdocsrestclient.sync.automerge.adopted
import de.markusressel.mkdocsrestclient.sync.automerge.UnreadableCopyException
import de.markusressel.mkdocsrestclient.sync.automerge.StoredDocument
import de.markusressel.mkdocsrestclient.sync.automerge.PageAdoption
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import java.io.IOException
import android.app.Application
import android.os.Looper
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocsrestclient.AuthorizationProvider
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.DocumentNotLoadableException
import de.markusressel.mkdocsrestclient.sync.automerge.InMemoryDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.RateLimitDeadlines
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A document of the server that cannot be taken: the manager backs off, then gives up until it is asked again */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class InitialContentFailureTest {

    private val server = MockWebServer()
    private val managers = mutableListOf<AutomergeDocumentSyncManager>()

    /** the error of each connection that ended, and when (the clock of the main looper) */
    private val failures = mutableListOf<Pair<Long, Throwable?>>()

    @After
    fun stop() {
        managers.forEach { it.shutdown() }
        server.close()
    }

    /** every upgrade is accepted, and the hello is answered with a document that cannot be loaded */
    private fun startServer(connections: Int) {
        val broken = Base64.getEncoder().encodeToString("no automerge document".toByteArray())
        repeat(connections) {
            server.enqueue(MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    if ("\"hello\"" in text) {
                        webSocket.send("""{"type":"initial-content","documentId":"doc-1","epoch":"epoch-2","documentState":"$broken"}""")
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    // answers the close of the client, so the server can shut down
                    webSocket.close(code, null)
                }
            }).build())
        }
        server.start()
    }

    private fun idleMain(forMs: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(forMs))

    private fun newManager(
        store: LocalDocumentStore = InMemoryDocumentStore(),
        listener: AutomergeDocumentSyncManager.Listener = object : AutomergeDocumentSyncManager.Listener {
            override fun onConnectionStatusChanged(connected: Boolean, closeCode: Int?, throwable: Throwable?) {
                if (!connected && throwable != null) failures += SystemClock.uptimeMillis() to throwable
            }
        },
    ) = AutomergeDocumentSyncManager(
        websocketBaseUrl = server.url("/").toString().replace("http://", "ws://"),
        origin = "${server.hostName}:${server.port}",
        authorizationProvider = AuthorizationProvider.NONE,
        documentId = "doc-1",
        store = store,
        listener = listener,
        rateLimits = RateLimitDeadlines(),
    ).also { managers += it }

    /** lets the clock of the main looper run in small steps, while the sockets work in real time */
    private fun runUntil(maxMs: Long, condition: () -> Boolean) {
        var waited = 0L
        while (!condition() && waited < maxMs) {
            idleMain(forMs = 100)
            waited += 100
            Thread.sleep(10)
        }
    }

    @Test
    fun `a document that cannot be taken is tried again with a growing backoff, then the manager gives up`() {
        val tries = AutomergeDocumentSyncManager.MAX_INITIAL_CONTENT_FAILURES
        startServer(tries + 1)
        val manager = newManager()
        manager.connect()

        runUntil(maxMs = 120_000) { failures.size >= tries }
        assertEquals(tries, failures.size)
        assertEquals(tries, server.requestCount)
        // the backoff grows: 1, 2, 4 and 8 seconds after the failures before
        failures.zipWithNext().forEachIndexed { i, (before, after) ->
            val expected = AutomergeDocumentSyncManager.RECONNECT_BASE_DELAY_MS shl i
            assertTrue(after.first - before.first >= expected, "try ${i + 2} came ${after.first - before.first} ms after the one before")
        }
        assertFalse(failures.dropLast(1).any { it.second is DocumentNotLoadableException })
        assertTrue(failures.last().second is DocumentNotLoadableException)

        // longer than every backoff: no more tries
        runUntil(maxMs = AutomergeDocumentSyncManager.RECONNECT_MAX_DELAY_MS * 2) { false }
        assertEquals(tries, server.requestCount)

        // the user tries again
        manager.connect()
        runUntil(maxMs = 10_000) { server.requestCount > tries }
        assertEquals(tries + 1, server.requestCount)
        assertNotNull(failures.last().second)
    }

    @Test
    fun `a copy that is damaged when Automerge panics does not give way to the document of the server`() {
        val good = newStoredPage("doc-1", "my text", origin = null).adopted(PageAdoption("epoch-1", emptyList()))
        var damaged = false
        val files = InMemoryDocumentStore().also { it.save("doc-1", good) }
        val store = object : LocalDocumentStore by files {
            override fun load(documentId: String) =
                if (damaged) throw UnreadableCopyException(documentId, damaged = true, IOException("no JSON")) else files.load(documentId)

            override fun update(documentId: String, change: (StoredDocument?) -> StoredDocument) = throw RuntimeException("Rust panic: broken")
        }
        startServer(1)
        var unreadable = 0
        val replaced = mutableListOf<String>()
        val manager = newManager(store, object : AutomergeDocumentSyncManager.Listener {
            override fun onLocalCopyUnreadable() {
                unreadable++
            }

            override fun onTextReplaced(text: String) {
                replaced += text
            }
        })
        manager.applyLocalEdit(manager.version!!, "my text", listOf(TextSplice(0, 0, "x")))
        damaged = true

        manager.persistNow()

        assertEquals(1, unreadable)
        assertFalse(manager.hasLocalCopy)
        assertEquals(emptyList(), replaced)
        runUntil(maxMs = 5_000) { false }
        assertEquals(0, server.requestCount)
        assertEquals(good, files.load("doc-1"))
    }
}
