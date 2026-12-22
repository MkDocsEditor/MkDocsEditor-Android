package de.markusressel.mkdocseditor.feature.editor.sync

import android.app.Application
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocsrestclient.AuthorizationProvider
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeTextDocument
import de.markusressel.mkdocsrestclient.sync.automerge.CopyLineage
import de.markusressel.mkdocsrestclient.sync.automerge.DocumentSyncSession
import de.markusressel.mkdocsrestclient.sync.automerge.FakeSyncServer
import de.markusressel.mkdocsrestclient.sync.automerge.InMemoryDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.RateLimitDeadlines
import de.markusressel.mkdocsrestclient.sync.automerge.StoredDocument
import de.markusressel.mkdocsrestclient.sync.automerge.onLocalTextChanged
import de.markusressel.mkdocsrestclient.sync.text.TextSplice
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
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
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The rebase onto a new lineage runs off the main thread, and the messages of the server wait for it */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class LineageRebaseInBackgroundTest {

    private val server = MockWebServer()
    private val managers = mutableListOf<AutomergeDocumentSyncManager>()
    private val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private var storageFull = false
    private val copies = InMemoryDocumentStore()
    private val store = object : LocalDocumentStore by copies {
        override fun save(documentId: String, document: StoredDocument) {
            if (storageFull) throw IOException("No space left on device")
            copies.save(documentId, document)
        }

        override fun update(documentId: String, change: (StoredDocument?) -> StoredDocument) = save(documentId, change(load(documentId)))
    }

    /** the work of the manager in the background, run by the test when it wants */
    private val backgroundWork = LinkedBlockingQueue<Runnable>()
    private val manualDispatcher = Executor { backgroundWork.add(it) }.asCoroutineDispatcher()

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

    /**
     * A copy with an offline edit ("alpha\nbeta\ngamma\n") of a server that lost its state since, and now has
     * "ALPHA\nbeta\n"
     *
     * @return the document id and the state of the new lineage, base64
     */
    private fun newLineage(): Pair<String, String> {
        val fake = FakeSyncServer("alpha\nbeta\n")
        val first = DocumentSyncSession(fake.documentId, store, object : DocumentSyncSession.Listener {})
        val connection = fake.connect(first)
        fake.pump()
        fake.disconnect(connection)
        first.onLocalTextChanged("alpha\nbeta\ngamma\n")
        first.persist()
        fake.restartWithLostState("ALPHA\nbeta\n")
        return fake.documentId to Base64.getEncoder().encodeToString(fake.document.save())
    }

    /** answers a hello with the document and then an `error` with the code "after"; then closes the socket if [close] */
    private fun serveDocument(documentId: String, state: String, close: Boolean = false) {
        server.enqueue(MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if ("\"hello\"" in text) {
                    webSocket.send(
                        """{"type":"initial-content","documentId":"$documentId","epoch":"epoch-2","documentState":"$state"}"""
                    )
                    webSocket.send("""{"type":"error","code":"after","message":"sent after the document"}""")
                    if (close) webSocket.close(1000, "bye")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
            }
        }).build())
    }

    private fun newManager(documentId: String, dispatcher: CoroutineDispatcher = Dispatchers.Default) =
        AutomergeDocumentSyncManager(
            websocketBaseUrl = server.url("/").toString().replace("http://", "ws://"),
            origin = "${server.hostName}:${server.port}",
            authorizationProvider = AuthorizationProvider.NONE,
            documentId = documentId,
            store = store,
            listener = object : AutomergeDocumentSyncManager.Listener {
                override fun onLineageChanged(lineage: CopyLineage) {
                    events += "lineage"
                }

                override fun onServerError(code: String, message: String?) {
                    events += code
                }

                override fun onServerAnswered() {
                    events += "answered"
                }

                override fun onConnectionStatusChanged(connected: Boolean, closeCode: Int?, throwable: Throwable?) {
                    events += if (connected) "connected" else "closed"
                }
            },
            rateLimits = RateLimitDeadlines(),
            backgroundDispatcher = dispatcher,
        ).also { managers += it }

    /** types [insert] at the end, like the editor */
    private fun AutomergeDocumentSyncManager.typeAtEnd(insert: String) {
        val text = text!!
        assertTrue(applyLocalEdit(version!!, text, listOf(TextSplice(text.length, 0, insert))) != null)
    }

    @Test
    fun `offline edits are rebased onto a new lineage, and the messages after it wait for the rebase`() {
        val (documentId, state) = newLineage()
        serveDocument(documentId, state)
        server.start()
        val manager = newManager(documentId)
        manager.connect()

        runUntil(maxMs = 30_000) { "after" in events }
        assertEquals(listOf("connected", "lineage", "answered", "after"), events.toList())
        assertEquals("ALPHA\nbeta\ngamma\n", manager.text)
        assertEquals("epoch-2", manager.lineage?.epoch)
    }

    @Test
    fun `edits made while the rebase runs in the background are rebased too`() {
        val (documentId, state) = newLineage()
        serveDocument(documentId, state)
        server.start()
        val manager = newManager(documentId, manualDispatcher)
        manager.connect()

        runUntil(maxMs = 30_000) { backgroundWork.isNotEmpty() }
        // the old copy takes them meanwhile
        manager.typeAtEnd("delta\n")
        assertEquals("epoch-1", manager.lineage?.epoch)
        backgroundWork.take().run()

        runUntil(maxMs = 30_000) { "after" in events }
        assertEquals("ALPHA\nbeta\ngamma\ndelta\n", manager.text)
        assertEquals("epoch-2", manager.lineage?.epoch)
        assertEquals(listOf("connected", "lineage", "answered", "after"), events.toList())
    }

    @Test
    fun `a rebase that ends after the socket closed is dropped, with the messages it held`() {
        val (documentId, state) = newLineage()
        serveDocument(documentId, state, close = true)
        server.start()
        val manager = newManager(documentId, manualDispatcher)
        manager.connect()

        runUntil(maxMs = 30_000) { backgroundWork.isNotEmpty() && "closed" in events }
        backgroundWork.take().run()
        runUntil(maxMs = 1_000) { false }

        // no lineage, no answer of the server, and the held error never shows
        assertEquals(listOf("connected", "closed"), events.toList())
        assertEquals("alpha\nbeta\ngamma\n", manager.text)
        assertEquals("epoch-1", manager.lineage?.epoch)
        manager.persistNow()
        assertEquals("epoch-1", copies.documents.getValue(documentId).epoch)
    }

    @Test
    fun `a reconnect during the rebase drops its result, the edits survive into the next one`() {
        val (documentId, state) = newLineage()
        serveDocument(documentId, state)
        serveDocument(documentId, state)
        server.start()
        val manager = newManager(documentId, manualDispatcher)
        manager.connect()

        runUntil(maxMs = 30_000) { backgroundWork.isNotEmpty() }
        val first = backgroundWork.take()
        manager.typeAtEnd("delta\n")
        manager.connect()
        runUntil(maxMs = 30_000) { backgroundWork.isNotEmpty() }
        val second = backgroundWork.take()

        // the result of the first connection comes too late
        first.run()
        runUntil(maxMs = 1_000) { false }
        assertFalse("lineage" in events)
        assertEquals("epoch-1", manager.lineage?.epoch)
        assertEquals("alpha\nbeta\ngamma\ndelta\n", manager.text)

        second.run()
        runUntil(maxMs = 30_000) { "after" in events }
        assertEquals(listOf("lineage"), events.filter { it == "lineage" })
        assertEquals("ALPHA\nbeta\ngamma\ndelta\n", manager.text)
        assertEquals("epoch-2", manager.lineage?.epoch)
    }

    @Test
    fun `writing the copy tells when there is no space for it, and works once there is`() {
        val (documentId, _) = newLineage()
        server.start()
        val manager = newManager(documentId)
        manager.typeAtEnd("delta\n")

        storageFull = true
        assertFalse(manager.persistNow())
        assertEquals("alpha\nbeta\ngamma\ndelta\n", manager.text)

        storageFull = false
        assertTrue(manager.persistNow())
        assertEquals("alpha\nbeta\ngamma\ndelta\n", AutomergeTextDocument.load(copies.documents.getValue(documentId).documentState).text)
    }
}
