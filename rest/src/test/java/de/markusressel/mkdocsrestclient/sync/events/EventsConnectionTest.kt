package de.markusressel.mkdocsrestclient.sync.events

import de.markusressel.mkdocsrestclient.AuthorizationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

private const val WEBSOCKET_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
private const val TIMEOUT_MS = 5_000L

@OptIn(ExperimentalCoroutinesApi::class)
class EventsConnectionTest {

    private val server = ServerSocket(0)
    private val url = "ws://127.0.0.1:${server.localPort}/events/ws/"

    @AfterTest
    fun cleanup() {
        server.close()
    }

    /** Answers the next connection with what [answer] does; the socket stays open afterwards */
    private fun onConnection(answer: (Socket, headers: List<String>) -> Unit) {
        thread(isDaemon = true) {
            runCatching {
                val socket = server.accept()
                val lines = socket.getInputStream().bufferedReader()
                answer(socket, generateSequence { lines.readLine() }.takeWhile { it.isNotEmpty() }.toList())
            }
        }
    }

    private fun Socket.acceptUpgrade(headers: List<String>) {
        val key = headers.first { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }.substringAfter(":").trim()
        val accept = Base64.getEncoder()
            .encodeToString(MessageDigest.getInstance("SHA-1").digest((key + WEBSOCKET_GUID).toByteArray()))
        getOutputStream().write(
            ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray()
        )
        getOutputStream().flush()
    }

    private fun assertRefusalEndsTheFlowQuietly() = runBlocking {
        var refused = 0

        val changes = withTimeout(TIMEOUT_MS) {
            eventsConnection(url, AuthorizationProvider.NONE, onRefused = { refused++ }).toList()
        }

        assertEquals(1, refused)
        changes
    }

    @Test
    fun `a refused upgrade ends the flow without an exception`() {
        onConnection { socket, _ ->
            socket.getOutputStream().write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n\r\n".toByteArray())
            socket.getOutputStream().flush()
        }

        assertEquals(emptyList(), assertRefusalEndsTheFlowQuietly())
    }

    @Test
    fun `a close with 4001 ends the flow without an exception`() {
        onConnection { socket, headers ->
            socket.acceptUpgrade(headers)
            // a close frame with the code 4001
            socket.getOutputStream().write(byteArrayOf(0x88.toByte(), 2, 0x0F, 0xA1.toByte()))
            socket.getOutputStream().flush()
        }

        assertEquals(listOf<ServerEvent>(ServerEvent.Connected), assertRefusalEndsTheFlowQuietly())
    }

    @Test
    fun `a server that went silent counts as disconnected`() {
        onConnection { socket, headers -> socket.acceptUpgrade(headers) }

        assertFailsWith<IOException> {
            runBlocking {
                withTimeout(TIMEOUT_MS) {
                    connectOnce(url, AuthorizationProvider.NONE, onRefused = {}, heartbeatIntervalMs = 10, serverTimeoutMs = 50)
                        .collect()
                }
            }
        }
    }

    private fun Socket.sendText(text: String) {
        val bytes = text.toByteArray()
        // a text frame from the server is not masked
        getOutputStream().write(byteArrayOf(0x81.toByte(), bytes.size.toByte()) + bytes)
        getOutputStream().flush()
    }

    @Test
    fun `a change a newer server knows and this app does not is passed over, and the connection stays`() {
        onConnection { socket, headers ->
            socket.acceptUpgrade(headers)
            socket.sendText("""{"type":"wiki-renamed","name":"Neu"}""")
            socket.sendText("""{"type":"tree-changed"}""")
        }

        val events = runBlocking {
            withTimeout(TIMEOUT_MS) { eventsConnection(url, AuthorizationProvider.NONE, onRefused = {}).take(2).toList() }
        }

        assertEquals(listOf(ServerEvent.Connected, ServerEvent.TreeChanged), events)
    }

    @Test
    fun `every message counts as a sign of life, also the heartbeat`() {
        onConnection { socket, headers ->
            socket.acceptUpgrade(headers)
            socket.sendText("""{"type":"heartbeat"}""")
            socket.sendText("""{"type":"tree-changed"}""")
        }
        var received = 0

        runBlocking {
            withTimeout(TIMEOUT_MS) {
                eventsConnection(url, AuthorizationProvider.NONE, onRefused = {}, onReceived = { received++ }).take(2).toList()
            }
        }

        // the open connection, the heartbeat and the change
        assertEquals(3, received)
    }

    @Test
    fun `only the change messages count as changes`() {
        assertEquals(ServerEvent.TreeChanged, serverEventOf("""{"type":"tree-changed"}"""))
        assertEquals(ServerEvent.PinsChanged, serverEventOf("""{"type":"pins-changed"}"""))
        assertEquals(ServerEvent.FeedChanged, serverEventOf("""{"type":"feed-changed"}"""))
        assertEquals(ServerEvent.SearchHistoryChanged, serverEventOf("""{"type":"search-history-changed"}"""))
        assertEquals(ServerEvent.FeedAudiencesChanged, serverEventOf("""{"type":"feed-audiences-changed"}"""))
        assertNull(serverEventOf("""{"type":"heartbeat"}"""))
        assertNull(serverEventOf("""{"type":"online","documents":[]}"""))
        assertNull(serverEventOf("""{"type":"some-change-of-a-newer-server"}"""))
    }

    @Test
    fun `an unreadable message is no change`() {
        assertNull(serverEventOf("not json"))
    }

    @Test
    fun `waiting grows with each attempt, up to a limit`() {
        assertEquals(1_000, reconnectDelayMs(0))
        assertEquals(2_000, reconnectDelayMs(1))
        assertEquals(30_000, reconnectDelayMs(5))
        assertEquals(30_000, reconnectDelayMs(1_000))
    }

    @Test
    fun `every kind of change can be read from a message`() {
        val declared = ServerEvent.Change::class.sealedSubclasses.mapNotNull { it.objectInstance }.toSet()
        assertEquals(declared, ServerEvent.Change.all.toSet())
        declared.forEach { assertEquals(it, serverEventOf("""{"type":"${it.type}"}""")) }
    }

    @Test
    fun `changes that are not taken fast enough end the connection instead of getting lost`() {
        onConnection { socket, headers ->
            socket.acceptUpgrade(headers)
            repeat(200) { socket.sendText("""{"type":"tree-changed"}""") }
        }

        assertFailsWith<IOException> {
            runBlocking {
                withTimeout(TIMEOUT_MS) {
                    eventsConnection(url, AuthorizationProvider.NONE, onRefused = {}).collect {
                        // a collector that is stuck while the messages come in
                        if (it == ServerEvent.Connected) Thread.sleep(1_000)
                    }
                }
            }
        }
    }
}
