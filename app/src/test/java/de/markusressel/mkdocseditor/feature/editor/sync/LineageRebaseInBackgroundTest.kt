package de.markusressel.mkdocseditor.feature.editor.sync

import android.app.Application
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocsrestclient.AuthorizationProvider
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.CopyLineage
import de.markusressel.mkdocsrestclient.sync.automerge.DocumentSyncSession
import de.markusressel.mkdocsrestclient.sync.automerge.FakeSyncServer
import de.markusressel.mkdocsrestclient.sync.automerge.InMemoryDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.RateLimitDeadlines
import de.markusressel.mkdocsrestclient.sync.automerge.onLocalTextChanged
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
import java.util.Collections
import kotlin.test.assertEquals

/** The rebase onto a new lineage runs off the main thread, and the messages of the server wait for it */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class LineageRebaseInBackgroundTest {

    private val server = MockWebServer()
    private val managers = mutableListOf<AutomergeDocumentSyncManager>()
    private val events: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @After
    fun stop() {
        managers.forEach { it.shutdown() }
        server.close()
    }

    private fun runUntil(maxMs: Long, condition: () -> Boolean) {
        var waited = 0L
        while (!condition() && waited < maxMs) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            waited += 100
            Thread.sleep(10)
        }
    }

    @Test
    fun `offline edits are rebased onto a new lineage, and the messages after it wait for the rebase`() {
        // a copy with an offline edit, of a server that lost its state since
        val fake = FakeSyncServer("alpha\nbeta\n")
        val store = InMemoryDocumentStore()
        val first = DocumentSyncSession(fake.documentId, store, object : DocumentSyncSession.Listener {})
        val connection = fake.connect(first)
        fake.pump()
        fake.disconnect(connection)
        first.onLocalTextChanged("alpha\nbeta\ngamma\n")
        first.persist()
        fake.restartWithLostState("ALPHA\nbeta\n")
        val state = Base64.getEncoder().encodeToString(fake.document.save())

        server.enqueue(MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if ("\"hello\"" in text) {
                    webSocket.send(
                        """{"type":"initial-content","documentId":"${fake.documentId}","epoch":"epoch-2","documentState":"$state"}"""
                    )
                    webSocket.send("""{"type":"error","code":"after","message":"sent after the document"}""")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
            }
        }).build())
        server.start()

        val manager = AutomergeDocumentSyncManager(
            websocketBaseUrl = server.url("/").toString().replace("http://", "ws://"),
            origin = "${server.hostName}:${server.port}",
            authorizationProvider = AuthorizationProvider.NONE,
            documentId = fake.documentId,
            store = store,
            listener = object : AutomergeDocumentSyncManager.Listener {
                override fun onLineageChanged(lineage: CopyLineage) {
                    events += "lineage"
                }

                override fun onServerError(code: String, message: String?) {
                    events += code
                }
            },
            rateLimits = RateLimitDeadlines(),
        ).also { managers += it }
        manager.connect()

        runUntil(maxMs = 30_000) { "after" in events }
        assertEquals(listOf("lineage", "after"), events.toList())
        assertEquals("ALPHA\nbeta\ngamma\n", manager.text)
        assertEquals("epoch-2", manager.lineage?.epoch)
    }
}
