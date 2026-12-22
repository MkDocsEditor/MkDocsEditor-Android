package de.markusressel.mkdocseditor.feature.editor.sync

import android.app.Application
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocsrestclient.AuthorizationProvider
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.InMemoryDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.CloseCode
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.IOException
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A page the server does not have (any more): the app stops only when the server itself says so */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class DeletedPageTest {

    private val server = MockWebServer()
    private var manager: AutomergeDocumentSyncManager? = null
    private var deleted = 0
    private var asked = 0

    @After
    fun stop() {
        manager?.shutdown()
        server.close()
    }

    private fun connect(answer: () -> MockResponse, isGone: suspend () -> Boolean) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = answer()
        }
        server.start()
        manager = AutomergeDocumentSyncManager(
            websocketBaseUrl = server.url("/").toString().replace("http://", "ws://"),
            origin = "${server.hostName}:${server.port}",
            authorizationProvider = AuthorizationProvider.NONE,
            documentId = "doc-1",
            store = InMemoryDocumentStore(),
            listener = object : AutomergeDocumentSyncManager.Listener {
                override fun onDocumentDeleted() {
                    deleted++
                }
            },
            isGone = {
                asked++
                isGone()
            },
        ).also { it.connect() }
    }

    /** lets the reconnects run, each step is longer than the longest backoff */
    private fun pass(until: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!until() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(31))
            Thread.sleep(20)
        }
    }

    private val notFound = { MockResponse.Builder().code(404).body("""{"message":"Not Found"}""").build() }

    @Test
    fun `a 404 the server confirms ends the connection for good`() {
        connect(notFound, isGone = { true })
        pass { deleted > 0 }
        val requests = server.requestCount
        repeat(5) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(31))
            Thread.sleep(20)
        }

        assertEquals(1, deleted)
        assertEquals(requests, server.requestCount)
    }

    @Test
    fun `a 404 of a proxy, or without an answer about the page, keeps trying`() {
        connect(notFound, isGone = { if (asked % 2 == 0) throw IOException("no answer") else false })
        pass { server.requestCount >= 5 }

        assertTrue(server.requestCount >= 5)
        assertTrue(asked >= 2)
        assertEquals(0, deleted)
    }

    private fun closing(vararg messages: String): () -> MockResponse = {
        MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                messages.forEach { webSocket.send(it) }
                webSocket.close(CloseCode.NOT_FOUND, "not found")
            }
        }).build()
    }

    @Test
    fun `the close code of a page that is not there or is not UTF-8 needs the word of the server too`() {
        connect(closing(), isGone = { asked > 2 })
        pass { deleted > 0 }

        assertEquals(1, deleted)
        assertEquals(3, asked)
        assertTrue(server.requestCount >= 3, "it kept trying until then")
    }

    @Test
    fun `a page that is deleted while it is open needs no question`() {
        connect(closing("""{"type":"document-deleted","documentId":"doc-1"}"""), isGone = { false })
        pass { deleted > 0 }
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(31))
            Thread.sleep(20)
        }

        assertEquals(1, deleted)
        assertEquals(0, asked)
        assertEquals(1, server.requestCount)
    }
}
