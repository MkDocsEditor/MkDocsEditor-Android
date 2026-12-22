package de.markusressel.mkdocseditor.feature.editor.sync

import android.app.Application
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocsrestclient.AuthorizationProvider
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeTextDocument
import de.markusressel.mkdocsrestclient.sync.automerge.InMemoryDocumentStore
import de.markusressel.mkdocsrestclient.sync.automerge.StoredDocument
import de.markusressel.mkdocsrestclient.sync.automerge.hexToBytes
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.CloseCode
import de.markusressel.mkdocsrestclient.sync.websocket.WebsocketConnectionHandler
import de.markusressel.mkdocsrestclient.sync.websocket.WebsocketConnectionListener
import org.automerge.SyncState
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

/**
 * The server has other changes with the actor and the numbers of those in the stored copy, as after the app was killed
 * between sending and saving: the page comes out of that by itself.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class StartOverTest {

    private val actor = "ab".repeat(16)
    private val start = AutomergeTextDocument.create("start\n", "cd".repeat(16).hexToBytes()).save()
    private val startHeads = AutomergeTextDocument.load(start).headsHex

    private fun typed(text: String) = AutomergeTextDocument.load(start, actor.hexToBytes()).also { it.applyLocalText(text) }

    private val serverDocument = typed("start\nsent, not saved\n")
    private val mine = typed("start\ntyped offline\n")
    private val store = InMemoryDocumentStore().apply {
        save("doc-1", StoredDocument(mine.save(), actor, "epoch-1", startHeads, mine.headsHex, "localhost:80"))
    }

    private val hellos = mutableListOf<String>()
    private val closeCodes = mutableListOf<Int?>()

    /** @param refuses the server gets the changes of the client before the client gets its own, on each connection */
    private inner class Socket(private val refuses: Boolean) : WebsocketConnectionHandler(AuthorizationProvider.NONE) {
        private var socketListener: WebsocketConnectionListener? = null
        private var syncState = SyncState()
        private val base64 = Base64.getEncoder()

        override fun setListener(listener: WebsocketConnectionListener?) {
            socketListener = listener
        }

        override fun connect(url: String) {
            isConnected = true
            syncState = SyncState()
            socketListener?.onOpen()
        }

        override fun send(message: String, size: Long): SendResult {
            if ("\"hello\"" in message) {
                hellos += message
                answer("""{"type":"initial-content","documentId":"doc-1","epoch":"epoch-1","documentState":"${base64.encodeToString(serverDocument.save())}"}""")
            } else if ("\"syncMessage\"" in message) {
                if (refuses) {
                    answer("""{"type":"error","code":"bad-request","message":"unable to apply the sync message"}""")
                    isConnected = false
                    socketListener?.onClosed(CloseCode.PROTOCOL_ERROR)
                } else {
                    val bytes = Base64.getDecoder().decode(Regex("\"syncMessage\":\"([^\"]*)\"").find(message)!!.groupValues[1])
                    serverDocument.receiveSyncMessage(syncState, bytes)
                    while (true) {
                        val next = serverDocument.generateSyncMessage(syncState) ?: break
                        answer("""{"type":"sync-request","documentId":"doc-1","syncMessage":"${base64.encodeToString(next)}"}""")
                    }
                }
            }
            return SendResult.SENT
        }

        private fun answer(message: String) {
            socketListener?.onMessage(message)
        }

        override fun disconnect(code: Int, reason: String) {
            isConnected = false
        }
    }

    private var manager: AutomergeDocumentSyncManager? = null

    @After
    fun stop() {
        manager?.shutdown()
    }

    private fun connect(refuses: Boolean) = AutomergeDocumentSyncManager(
        websocketBaseUrl = "ws://localhost/",
        origin = "localhost:80",
        authorizationProvider = AuthorizationProvider.NONE,
        documentId = "doc-1",
        store = store,
        listener = object : AutomergeDocumentSyncManager.Listener {
            override fun onConnectionStatusChanged(connected: Boolean, closeCode: Int?, throwable: Throwable?) {
                if (!connected) closeCodes += closeCode
            }
        },
        connection = Socket(refuses),
    ).also {
        manager = it
        it.connect()
    }

    private fun runFor(ms: Long) = repeat((ms / 100).toInt()) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        // the rebase runs on another thread
        Thread.sleep(5)
    }

    @Test
    fun `the client notices it, and the edits reach the server`() {
        val manager = connect(refuses = false)
        runFor(5_000)

        assertEquals("start\ntyped offline\nsent, not saved\n", serverDocument.text)
        assertEquals(serverDocument.text, manager.text)
        assertFalse(manager.hasUnsyncedChanges)
        assertEquals(listOf(true, false), hellos.map { "\"epoch\":\"epoch-1\"" in it })
        assertEquals(listOf<Int?>(null), closeCodes)
    }

    @Test
    fun `the server notices it, and it is no error unless it happens again`() {
        val manager = connect(refuses = true)
        runFor(20_000)

        assertEquals("start\ntyped offline\nsent, not saved\n", manager.text)
        assertEquals(listOf(true, false), hellos.map { "\"epoch\":\"epoch-1\"" in it }, "no third try")
        assertEquals(listOf(null, CloseCode.PROTOCOL_ERROR), closeCodes)
    }
}
