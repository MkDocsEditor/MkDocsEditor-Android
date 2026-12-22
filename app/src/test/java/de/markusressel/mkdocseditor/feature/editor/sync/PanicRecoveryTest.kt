package de.markusressel.mkdocseditor.feature.editor.sync

import android.app.Application
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocsrestclient.AuthorizationProvider
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeTextDocument
import de.markusressel.mkdocsrestclient.sync.automerge.InMemoryDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.PanicFixture
import de.markusressel.mkdocsrestclient.sync.automerge.textOrNull
import de.markusressel.mkdocsrestclient.sync.text.TextSplice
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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A panic of Automerge breaks the document and the sync state. The page loads its copy again and connects anew. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class PanicRecoveryTest {

    private val hellos = AtomicInteger()
    private val server = MockWebServer()

    @After
    fun stop() {
        server.close()
    }

    /** the server sends its document, and to the first connection a message that Automerge panics on */
    private fun connection() = MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            if ("\"hello\"" !in text) return
            val first = hellos.incrementAndGet() == 1
            webSocket.send("""{"type":"initial-content","documentId":"d","epoch":"e1","documentState":"${PanicFixture.STATE}"}""")
            if (first) webSocket.send("""{"type":"sync-request","documentId":"d","epoch":"e1","syncMessage":"${PanicFixture.MESSAGE}"}""")
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
        }
    }).build()

    private fun waitFor(what: String, condition: () -> Boolean) {
        repeat(1_000) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            if (condition()) return
            Thread.sleep(10)
        }
        throw AssertionError("Timed out waiting for $what")
    }

    @Test
    fun `the page syncs again after a panic, and can be left`() {
        repeat(3) { server.enqueue(connection()) }
        server.start()
        val text = AutomergeTextDocument.load(Base64.getDecoder().decode(PanicFixture.STATE)).use { it.text }
        val store = InMemoryDocumentStore()
        val manager = AutomergeDocumentSyncManager(
            websocketBaseUrl = server.url("/").toString().replace("http://", "ws://"),
            origin = "localhost:80",
            authorizationProvider = AuthorizationProvider.NONE,
            documentId = "d",
            store = store,
            listener = object : AutomergeDocumentSyncManager.Listener {},
        )

        manager.connect()
        waitFor("the second connection") { hellos.get() == 2 && manager.isSyncing }

        assertEquals(text, manager.text)
        assertNotNull(manager.applyLocalEdit(manager.version!!, text, listOf(TextSplice(0, 0, "typed "))))
        manager.shutdown()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(manager.text)
        assertEquals("typed $text", store.textOrNull("d"))
        assertTrue(hellos.get() == 2)
    }
}
