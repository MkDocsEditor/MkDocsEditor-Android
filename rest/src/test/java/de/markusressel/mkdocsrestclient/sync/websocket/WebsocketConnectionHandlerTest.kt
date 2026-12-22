package de.markusressel.mkdocsrestclient.sync.websocket

import de.markusressel.mkdocsrestclient.AuthorizationProvider
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.ServerSocket
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebsocketConnectionHandlerTest {

    private val server = ServerSocket(0)
    private val url = "ws://127.0.0.1:${server.localPort}/"

    /** the header lines of the first request, then the connection is closed */
    private val requestHeaders = CompletableFuture<List<String>>().also { result ->
        thread(isDaemon = true) {
            runCatching {
                server.accept().use { socket ->
                    val lines = socket.getInputStream().bufferedReader()
                    result.complete(generateSequence { lines.readLine() }.takeWhile { it.isNotEmpty() }.toList())
                }
            }
        }
    }

    @AfterTest
    fun cleanup() {
        server.close()
    }

    @Test
    fun `the upgrade request carries the authorization`() {
        val handler = WebsocketConnectionHandler(AuthorizationProvider { "Bearer secret" })

        handler.connect(url)

        val headers = requestHeaders.get(5, TimeUnit.SECONDS)
        assertTrue("Authorization: Bearer secret" in headers, "$headers")
        assertTrue(headers.any { it.equals("Upgrade: websocket", ignoreCase = true) }, "$headers")
        handler.disconnect(1000, "done")
    }

    @Test
    fun `an upgrade that never gets an answer fails`() {
        // accepts the connection and then stays silent, like a proxy without a backend
        val silent = ServerSocket(0)
        val failed = CountDownLatch(1)
        val handler = WebsocketConnectionHandler(
            AuthorizationProvider { null },
            WebsocketConnectionHandler.newDefaultClient(upgradeTimeoutMs = 200),
        )
        handler.setListener(object : WebsocketConnectionListener {
            override fun onOpen() = Unit
            override fun onMessage(text: String) = Unit
            override fun onClosed(code: Int?, httpStatus: Int?, throwable: Throwable?) = failed.countDown()
        })

        silent.use {
            handler.connect("ws://127.0.0.1:${silent.localPort}/")
            assertTrue(failed.await(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `a connection that fails before connect returns is reported`() {
        // OkHttp runs the call on its own thread, so the failure can come before connect has kept the socket: when the
        // app may not use the network (Doze, background), connecting fails at once. Here it runs on the calling thread.
        val inline = TestExecutor { it.run() }
        val closed = ServerSocket(0).use { it.localPort }
        var failures = 0
        val handler = WebsocketConnectionHandler(
            AuthorizationProvider.NONE,
            OkHttpClient.Builder().dispatcher(Dispatcher(inline)).build(),
        )
        handler.setListener(object : WebsocketConnectionListener {
            override fun onOpen() = Unit
            override fun onMessage(text: String) = Unit
            override fun onClosed(code: Int?, httpStatus: Int?, throwable: Throwable?) {
                failures++
            }
        })

        handler.connect("ws://127.0.0.1:$closed/")

        assertEquals(1, failures)
        assertFalse(handler.isConnected)
    }

    /** runs what OkHttp enqueues as [run] says */
    private class TestExecutor(private val run: (Runnable) -> Unit) : AbstractExecutorService() {
        override fun execute(command: Runnable) = run(command)
        override fun shutdown() = Unit
        override fun shutdownNow() = emptyList<Runnable>()
        override fun isShutdown() = false
        override fun isTerminated() = false
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
    }

    /** a server that keeps what it receives, per socket in the order they opened */
    private class HelloServer(sockets: Int) : AutoCloseable {
        private val server = MockWebServer()
        val received = List(sockets) { LinkedBlockingQueue<String>() }
        val url: String

        init {
            received.forEach { messages ->
                server.enqueue(MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        messages += text
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        // answers the close of the client, so the server can shut down
                        webSocket.close(code, null)
                    }
                }).build())
            }
            server.start()
            url = server.url("/").toString().replaceFirst("http", "ws")
        }

        override fun close() = server.close()
    }

    /** sends a hello as soon as the socket is open, as the events connection does */
    private class HelloListener(private val handler: WebsocketConnectionHandler) : WebsocketConnectionListener {
        val results = LinkedBlockingQueue<WebsocketConnectionHandler.SendResult>()

        override fun onOpen() {
            results += handler.send("hello")
        }

        override fun onMessage(text: String) = Unit
        override fun onClosed(code: Int?, httpStatus: Int?, throwable: Throwable?) = Unit
    }

    private fun handler(executor: TestExecutor) = WebsocketConnectionHandler(
        AuthorizationProvider.NONE,
        OkHttpClient.Builder().dispatcher(Dispatcher(executor)).build(),
    )

    @Test
    fun `the hello arrives when the socket opens before connect returns, also after a reconnect`() {
        // OkHttp opens the socket on its own thread. Here the caller of connect gets no further until that has happened,
        // as when the system gives the CPU to other threads. The wait has an end, because the callback may wait for it.
        val opened = Semaphore(0)
        val handler = handler(TestExecutor { command ->
            thread(isDaemon = true) { command.run() }
            opened.tryAcquire(500, TimeUnit.MILLISECONDS)
        })
        val hello = HelloListener(handler)
        handler.setListener(object : WebsocketConnectionListener by hello {
            override fun onOpen() {
                hello.onOpen()
                opened.release()
            }
        })

        HelloServer(sockets = 2).use { server ->
            server.received.forEach { messages ->
                handler.connect(server.url)

                assertEquals(WebsocketConnectionHandler.SendResult.SENT, hello.results.poll(5, TimeUnit.SECONDS))
                assertEquals("hello", messages.poll(5, TimeUnit.SECONDS))
            }
            handler.disconnect(1000, "done")
            assertTrue(server.received.all { it.isEmpty() }, "one hello for each connection")
        }
    }

    @Test
    fun `two connects in a row send one hello, on the second socket`() {
        // the first socket opens only after the second connect
        val waiting = mutableListOf<Runnable>()
        val handler = handler(TestExecutor { waiting += it })
        val hello = HelloListener(handler)
        handler.setListener(hello)

        HelloServer(sockets = 2).use { server ->
            handler.connect(server.url)
            handler.connect(server.url)
            assertEquals(2, waiting.size)

            val first = thread(isDaemon = true) { waiting[0].run() }
            first.join(5_000)
            assertFalse(first.isAlive, "the first socket closes, it was replaced")
            assertTrue(hello.results.isEmpty())

            thread(isDaemon = true) { waiting[1].run() }
            assertEquals(WebsocketConnectionHandler.SendResult.SENT, hello.results.poll(5, TimeUnit.SECONDS))
            assertEquals("hello", server.received[1].poll(5, TimeUnit.SECONDS))
            handler.disconnect(1000, "done")
            assertTrue(hello.results.isEmpty())
            assertTrue(server.received.all { it.isEmpty() }, "one hello for both connects")
        }
    }

    @Test
    fun `without an authorization the upgrade request has no such header`() {
        val handler = WebsocketConnectionHandler(AuthorizationProvider.NONE)

        handler.connect(url)

        val headers = requestHeaders.get(5, TimeUnit.SECONDS)
        assertFalse(headers.any { it.startsWith("Authorization", ignoreCase = true) }, "$headers")
        handler.disconnect(1000, "done")
    }

    @Test
    fun `connect does not wait for the authorization`() {
        val release = CountDownLatch(1)
        val handler = WebsocketConnectionHandler(AuthorizationProvider {
            release.await(5, TimeUnit.SECONDS)
            "Bearer secret"
        })

        val caller = thread { handler.connect(url) }
        caller.join(2_000)
        val returned = !caller.isAlive
        release.countDown()

        assertTrue(returned, "connect is blocked by the authorization")
        assertEquals(true, requestHeaders.get(5, TimeUnit.SECONDS).any { it == "Authorization: Bearer secret" })
        handler.disconnect(1000, "done")
    }
}
