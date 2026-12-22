package de.markusressel.mkdocsrestclient.sync.websocket

import de.markusressel.mkdocsrestclient.AuthorizationProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * Simplifies setting up and communicating over a websocket.
 *
 * Listener callbacks run on an OkHttp thread, and [WebsocketConnectionListener.onOpen] holds the lock of this handler:
 * it must not wait for another thread. Callbacks of a socket that was replaced
 * by a newer [connect] or closed with [disconnect] are dropped.
 */
open class WebsocketConnectionHandler(
    /**
     * Supplies the Authorization header of the upgrade request (a bearer session), evaluated
     * on every connect. Without one the server waits for a ticket in the hello message.
     */
    authorizationProvider: AuthorizationProvider,
    client: OkHttpClient = defaultClient,
) {

    /**
     * Reads the token in an interceptor, because [connect] is called on the main thread and the
     * token can take a while: it may have to be decrypted, and others may hold the lock of the
     * store. So connecting stays synchronous, and its order with [disconnect] does not change.
     */
    private val client = client.newBuilder()
        .addInterceptor { chain ->
            val request = chain.request()
            val authorization = authorizationProvider.authorization()
            chain.proceed(
                if (authorization == null) request
                else request.newBuilder().header("Authorization", authorization).build()
            )
        }
        .build()

    private var listener: WebsocketConnectionListener? = null

    @Volatile
    private var webSocket: WebSocket? = null

    /**
     * The listener of the current socket. Callbacks check it rather than [webSocket]: OkHttp can call one before
     * `newWebSocket` returns, a failure even at once, and dropping that one left the connection stuck.
     */
    @Volatile
    private var current: WebSocketListener? = null

    /**
     * Indicates if the websocket is connected
     */
    @Volatile
    open var isConnected = false
        protected set

    open fun setListener(listener: WebsocketConnectionListener?) {
        this.listener = listener
    }

    /**
     * Connects to the given URL, replacing any previous connection
     */
    @Synchronized
    open fun connect(url: String) {
        webSocket?.close(1000, "Reconnecting")
        isConnected = false

        val request = Request.Builder().url(url).build()

        val socketListener = object : WebSocketListener() {
            private val isCurrent get() = current === this

            override fun onOpen(webSocket: WebSocket, response: Response) {
                // holds the lock until the listener has sent its hello: a connect in between would put it on the next socket
                synchronized(this@WebsocketConnectionHandler) {
                    if (markOpen(this, webSocket)) listener?.onOpen()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!isCurrent) return
                listener?.onMessage(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!markClosed(this)) return
                listener?.onClosed(code)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!markClosed(this)) return
                Timber.e(t, "Websocket error")
                listener?.onClosed(code = null, httpStatus = response?.code, throwable = t)
            }
        }
        current = socketListener
        val socket = client.newWebSocket(request, socketListener)
        // it may have failed already
        if (current === socketListener) webSocket = socket
    }

    /**
     * OkHttp can open the socket before `newWebSocket` returns, so before [connect] has kept it. Without keeping it here
     * [send] would drop the hello the listener sends at once, and the server closes a connection without one.
     *
     * @return false if the socket of [socketListener] is not the current one anymore
     */
    @Synchronized
    private fun markOpen(socketListener: WebSocketListener, socket: WebSocket): Boolean {
        if (current !== socketListener) return false
        webSocket = socket
        isConnected = true
        return true
    }

    /** @return false if the socket of [socketListener] is not the current one anymore */
    @Synchronized
    private fun markClosed(socketListener: WebSocketListener): Boolean {
        if (current !== socketListener) return false
        current = null
        isConnected = false
        webSocket = null
        return true
    }

    /** how [send] went */
    enum class SendResult {
        SENT,

        /** there is no open connection */
        NOT_CONNECTED,

        /** the message alone is above what OkHttp queues: it can never be sent */
        TOO_LARGE,

        /** the message fits, but not on top of what OkHttp still has to send: try again later */
        QUEUE_FULL,

        /** OkHttp did not take it although the socket counted as open: it is closing */
        REFUSED,
    }

    /**
     * Send a message over the websocket. OkHttp closes the socket instead of queueing more than
     * [MAX_QUEUE_BYTES], so a message that does not fit is not handed to it.
     *
     * @param size the size of [message] in UTF-8, see [utf8Size]
     */
    open fun send(message: String, size: Long = utf8Size(message)): SendResult {
        val socket = webSocket
        if (!isConnected || socket == null) {
            return SendResult.NOT_CONNECTED
        }
        if (size > MAX_QUEUE_BYTES) return SendResult.TOO_LARGE
        if (socket.queueSize() + size > MAX_QUEUE_BYTES) return SendResult.QUEUE_FULL
        return if (socket.send(message)) SendResult.SENT else SendResult.REFUSED
    }

    /**
     * Closes the connection. The listener is not called.
     */
    @Synchronized
    open fun disconnect(code: Int, reason: String) {
        webSocket?.close(code, reason)
        webSocket = null
        current = null
        isConnected = false
    }

    companion object {
        private const val UPGRADE_TIMEOUT_MS = 15_000L

        /** what OkHttp queues for sending at most (`RealWebSocket.MAX_QUEUE_SIZE`) */
        const val MAX_QUEUE_BYTES = 16L * 1024 * 1024

        /** the size of [text] in UTF-8, as OkHttp sends it; sync messages are ASCII, where it is the length */
        internal fun utf8Size(text: String): Long {
            var size = 0L
            var i = 0
            while (i < text.length) {
                val c = text[i]
                size += when {
                    c.code < 0x80 -> 1
                    c.code < 0x800 -> 2
                    Character.isHighSurrogate(c) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1]) -> {
                        i++
                        4
                    }
                    else -> 3
                }
                i++
            }
            return size
        }

        private val defaultClient: OkHttpClient by lazy { newDefaultClient() }

        /**
         * An open socket can be quiet for a long time, so it has no read timeout. That would also let an upgrade that
         * connects but never gets an answer wait forever. The call timeout only covers the upgrade: OkHttp ends it once
         * the socket is open.
         */
        internal fun newDefaultClient(upgradeTimeoutMs: Long = UPGRADE_TIMEOUT_MS): OkHttpClient =
            OkHttpClient.Builder()
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .connectTimeout(5, TimeUnit.SECONDS)
                .callTimeout(upgradeTimeoutMs, TimeUnit.MILLISECONDS)
                .build()
    }
}
