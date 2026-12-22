package de.markusressel.mkdocsrestclient.sync.automerge

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.MainThread
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import de.markusressel.mkdocsrestclient.AuthorizationProvider
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.CloseCode
import de.markusressel.mkdocsrestclient.sync.text.TextSplice
import de.markusressel.mkdocsrestclient.sync.websocket.WebsocketConnectionHandler
import de.markusressel.mkdocsrestclient.sync.websocket.WebsocketConnectionListener
import timber.log.Timber

/**
 * Connects a [DocumentSyncSession] to the document websocket of the backend.
 *
 * Everything runs on the main thread: websocket messages are posted to it, so the
 * session and the editor never see concurrent changes. This class also does the timing
 * the protocol asks for: batched sync messages while typing, throttled presence,
 * heartbeats, reconnects with backoff, and debounced persistence of the local copy.
 */
@MainThread
class AutomergeDocumentSyncManager(
    private val websocketBaseUrl: String,
    origin: String,
    authorizationProvider: AuthorizationProvider,
    documentId: String,
    store: LocalDocumentStore,
    private val listener: Listener,
    /** stays the same across reconnects, see [newInstanceId] */
    instanceId: String? = null,
    /** awaited before every connect of the websocket, reconnects included */
    gate: ConnectGate = ConnectGate.OPEN,
    /**
     * waits for the answer of the server to the registration of this page, for a page created on this device. Until then
     * the page does not connect, and every edit stays in its copy
     */
    registration: suspend () -> PageAdoption = { awaitCancellation() },
    /**
     * asks the server whether it has no such page, after it refused the websocket with a 404 or closed it with 4004. That
     * 404 is the same for a proxy in front of a server that restarts, and 4004 is also the answer for a page that is not
     * UTF-8, so neither proves anything. False when the server can't say.
     */
    private val isGone: suspend () -> Boolean = { false },
    /** the websocket; replaced in tests */
    private val connection: WebsocketConnectionHandler = WebsocketConnectionHandler(authorizationProvider),
    /** when the server takes the documents again after a close with [CloseCode.RATE_LIMITED], shared by all managers */
    private val rateLimits: RateLimitDeadlines = RateLimitDeadlines.SHARED,
    /** runs the work of the session that would block the main thread, see [runInBackground]; replaced in tests */
    backgroundDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : SyncedDocument {

    interface Listener : DocumentSyncSession.Listener {
        /**
         * @param closeCode the websocket close code when the connection ended, see [CloseCode]
         */
        fun onConnectionStatusChanged(connected: Boolean, closeCode: Int? = null, throwable: Throwable? = null) {}
    }

    private val handler = Handler(Looper.getMainLooper())

    private val session = DocumentSyncSession(
        documentId = documentId,
        store = store,
        listener = object : DocumentSyncSession.Listener by listener {
            override fun onLocalCopyChanged() {
                schedulePersist()
                listener.onLocalCopyChanged()
            }

            override fun onServerAnswered() {
                // a connection only counts as working once the document arrived: one that fails before keeps backing off
                reconnectAttempt = 0
                initialContentFailures = 0
                listener.onServerAnswered()
            }

            // the only final word: the connection closes next
            override fun onDocumentDeleted() = onGone()
        },
        origin = origin,
        instanceId = instanceId,
        background = object : BackgroundRunner {
            override fun <T> run(work: () -> T, done: (Result<T>) -> Unit, unused: (T) -> Unit) =
                runInBackground(work, done, unused)
        },
    )


    private val gateScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val gatedConnector = GatedConnector(gateScope) {
        try {
            gate.awaitOpen()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "The connect gate failed")
        }
        // not part of what may fail: a page the server does not know has nothing to connect to
        if (session.isUnregistered) {
            val adoption = registration()
            recovering({}) { session.adopt(adoption) }
        }
    }

    /** for the work of the session that would block the main thread, see [runInBackground] */
    private val backgroundScope = CoroutineScope(SupervisorJob() + backgroundDispatcher)

    /** the connection whose messages wait for work of the session in the background, see [runInBackground] */
    private var heldGeneration: Long? = null

    /** messages of the server that arrived while the session waits for work in the background */
    private val heldMessages = ArrayDeque<String>()

    /** true while the user of this manager wants to be connected */
    private var wantConnection = false
    private var reconnectAttempt = 0
    /** documents of the server in a row that could not be taken, see [onInitialContentFailed] */
    private var initialContentFailures = 0
    /** true after a 4003 close was answered with one reconnect (a changed role, docs/auth.md) */
    private var forbiddenRetried = false
    /** asks [isGone] */
    private var goneCheck: Job? = null
    private var lastSentAt = 0L
    private var lastReceivedAt = 0L

    /**
     * grows with every connect and disconnect: something posted for one connection must not end the next one, a retry
     * of the user in between for example
     */
    @Volatile
    private var connectionGeneration = 0L

    /** the connection that got its hello: each one gets exactly one */
    private var openedGeneration: Long? = null

    /** a message and its size in UTF-8, measured once */
    private class Outgoing(val text: String, val size: Long)

    /** messages OkHttp has no room for yet, sent in order once its queue has drained, see [send] */
    private val backlog = ArrayDeque<Outgoing>()

    /** the number of messages that wait for room in OkHttp's queue */
    @VisibleForTesting
    val backlogSize: Int
        get() = backlog.size

    override val documentId: String
        get() = session.documentId

    override val text: String?
        get() = recovering({ session.text }) { session.text }

    override val version: DocumentVersion?
        get() = recovering({ session.version }) { session.version }

    override val localAuthor: String?
        get() = session.localAuthor

    override val hasLocalCopy: Boolean
        get() = session.hasLocalCopy

    override val hasUnsyncedChanges: Boolean
        get() = recovering({ session.hasUnsyncedChanges }) { session.hasUnsyncedChanges }

    override val readOnly: Boolean
        get() = session.readOnly

    override val isConnected: Boolean
        get() = connection.isConnected

    override val instanceIdInUse: String?
        get() = session.instanceIdInUse

    override val lineage: CopyLineage?
        get() = session.lineage

    override val isUnregistered: Boolean
        get() = session.isUnregistered

    val isSyncing: Boolean
        get() = session.isSyncing

    private val websocketUrl: String
        get() = documentWebsocketUrl(websocketBaseUrl, session.documentId)

    init {
        connection.setListener(object : WebsocketConnectionListener {
            override fun onOpen() = post {
                // posted for a socket that was replaced or closed since, or the hello of this connection is out already
                if (!connection.isConnected || openedGeneration == connectionGeneration) return@post
                openedGeneration = connectionGeneration
                lastReceivedAt = SystemClock.elapsedRealtime()
                session.onConnected(send = ::send)
                listener.onConnectionStatusChanged(true)
                scheduleHeartbeat()
            }

            override fun onMessage(text: String) = post {
                lastReceivedAt = SystemClock.elapsedRealtime()
                if (heldGeneration == connectionGeneration) {
                    heldMessages.addLast(text)
                } else {
                    handleMessage(text)
                }
            }

            override fun onClosed(code: Int?, httpStatus: Int?, throwable: Throwable?) {
                // on the thread of the socket: the connection it belongs to, before a connect of the user can follow
                val generation = connectionGeneration
                post {
                    // a connect in between started another connection, which this close must not end
                    if (generation == connectionGeneration) onConnectionClosed(code, httpStatus, throwable)
                }
            }
        })
    }

    /**
     * Connects (and keeps reconnecting) until [disconnect] is called
     */
    override fun connect() {
        wantConnection = true
        forbiddenRetried = false
        reconnectAttempt = 0
        initialContentFailures = 0
        // a close posted for the connection before must not end this one, while it waits for the gate or the deadline
        nextConnectionGeneration()
        handler.removeCallbacks(reconnectRunnable)
        openConnection()
    }

    override fun disconnect(reason: String) = disconnect(CloseCode.NORMAL, reason)

    fun disconnect(code: Int, reason: String) {
        wantConnection = false
        gatedConnector.cancel()
        handler.removeCallbacks(reconnectRunnable)
        handler.removeCallbacks(heartbeatRunnable)
        if (connection.isConnected) {
            recovering({}) { session.flushSync() }
        }
        dropConnection(code, reason)
        session.onDisconnected()
        listener.onConnectionStatusChanged(false)
        persistNow()
    }

    /**
     * Applies an edit of the editor to the local copy. Works offline; changes are sent batched.
     */
    override fun applyLocalEdit(
        base: DocumentVersion,
        baseText: String,
        splices: List<TextSplice>,
    ): DocumentVersion? {
        val applied = recovering({ null }) { session.applyLocalEdit(base, baseText, splices) }
        if (applied != null && !handler.hasCallbacks(syncRunnable)) {
            handler.postDelayed(syncRunnable, SYNC_BATCH_DELAY_MS)
        }
        return applied
    }

    /**
     * @param anchor UTF-16 index where the selection started, null if the editor has no focus
     * @param head UTF-16 index of the caret
     */
    override fun onLocalSelectionChanged(anchor: Int?, head: Int?) = presence.onSelection(anchor, head)

    override fun onLocalColorChanged(color: String?) = recovering({}) { session.updateLocalColor(color) }

    override fun onLocalViewportChanged(top: Int?, bottom: Int?) = presence.onViewport(top, bottom)

    override fun onPresenceIndexesChanged(enabled: Boolean) {
        recovering({}) { session.sendPresenceIndexes = enabled }
    }

    /**
     * Writes the local copy to disk now. Call when the app goes to the background.
     */
    override fun persistNow(): Boolean {
        handler.removeCallbacks(persistRunnable)
        return try {
            recovering({ false }) {
                session.persist()
                true
            }
        } catch (e: Exception) {
            Timber.e(e, "Could not persist document")
            false
        }
    }

    /**
     * Disconnects, persists and frees the document. The manager must not be used afterwards.
     */
    override fun shutdown() {
        disconnect(reason = "Closed")
        handler.removeCallbacksAndMessages(null)
        gateScope.cancel()
        backgroundScope.cancel()
        // a listener may have called this from within a call of the session, which still needs the document
        handler.post {
            // and may have edited it since
            persistNow()
            session.close()
        }
    }

    private val presence = PresenceThrottle(
        post = { runnable, delayMs -> handler.postDelayed(runnable, delayMs) },
        cancel = handler::removeCallbacks,
        isPosted = handler::hasCallbacks,
        send = { selection, viewport -> recovering({}) { session.updateLocalPresence(selection, viewport) } },
    )

    private val syncRunnable = Runnable { recovering({}) { session.flushSync() } }

    private val persistRunnable = Runnable { persistNow() }

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (!connection.isConnected) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastReceivedAt > SERVER_TIMEOUT_MS) {
                Timber.w("No message from the server for ${now - lastReceivedAt} ms, reconnecting")
                dropConnection(CloseCode.HEARTBEAT_TIMEOUT, "Heartbeat timeout")
                onConnectionClosed(CloseCode.HEARTBEAT_TIMEOUT, null, null)
                return
            }
            // a heartbeat would only wait behind the messages OkHttp has no room for yet
            if (now - lastSentAt >= HEARTBEAT_INTERVAL_MS && backlog.isEmpty()) {
                recovering({}) { session.sendHeartbeat() }
            }
            scheduleHeartbeat()
        }
    }

    private val reconnectRunnable = Runnable {
        if (wantConnection) openConnection()
    }

    /**
     * Connects once the gate is open. After a close with
     * [CloseCode.RATE_LIMITED] it waits until the server takes the document again, whoever asks for the connection.
     */
    private fun openConnection() {
        val wait = rateLimits.remainingMs(session.documentId, SystemClock.elapsedRealtime())
        if (wait > 0) {
            handler.removeCallbacks(reconnectRunnable)
            handler.postDelayed(reconnectRunnable, wait)
            return
        }
        gatedConnector.connect {
            if (session.isUnregistered) {
                Timber.e("Not connecting ${session.documentId}, the server did not register it")
            } else if (wantConnection) {
                nextConnectionGeneration()
                // the messages of the old socket must not keep the hello of the new one waiting
                clearBacklog()
                connection.connect(websocketUrl)
            }
        }
    }

    /** closes the socket without a callback; whatever was posted for it does not apply any more */
    private fun dropConnection(code: Int, reason: String) {
        nextConnectionGeneration()
        clearBacklog()
        connection.disconnect(code, reason)
    }

    private fun clearBacklog() {
        backlog.clear()
        handler.removeCallbacks(backlogRunnable)
    }

    /** ends the current connection as if the socket closed with [code], see [onConnectionClosed] */
    private fun endConnection(code: Int?, reason: String) {
        dropConnection(CloseCode.NORMAL, reason)
        val generation = connectionGeneration
        handler.post {
            // a connect of the user (a retry) in between started another connection
            if (generation == connectionGeneration) onConnectionClosed(code, null, null)
        }
    }

    private fun send(message: String) {
        if (!connection.isConnected) return
        val outgoing = Outgoing(message, WebsocketConnectionHandler.utf8Size(message))
        if (backlog.isNotEmpty()) {
            // the order of the messages matters to the sync
            backlog.addLast(outgoing)
            return
        }
        trySend(outgoing)
    }

    /** @return false when the message waits in [backlog] or the connection ended */
    private fun trySend(message: Outgoing): Boolean = when (connection.send(message.text, message.size)) {
        WebsocketConnectionHandler.SendResult.SENT -> {
            lastSentAt = SystemClock.elapsedRealtime()
            true
        }

        WebsocketConnectionHandler.SendResult.TOO_LARGE -> {
            // OkHttp would close the socket with 1001 and the reconnect would try the same again
            // and again, so this ends like a message the server refused as too large
            Timber.w("Sync message of ${message.size} bytes is too large to send, not reconnecting")
            endConnection(CloseCode.TOO_LARGE, "Message too large")
            false
        }

        WebsocketConnectionHandler.SendResult.QUEUE_FULL -> {
            // it fits once OkHttp has sent what it queued
            backlog.addFirst(message)
            if (!handler.hasCallbacks(backlogRunnable)) handler.postDelayed(backlogRunnable, BACKLOG_RETRY_MS)
            false
        }

        WebsocketConnectionHandler.SendResult.REFUSED -> {
            // the socket is closing although it counts as open: start over like after a failure
            Timber.w("The websocket refused a message, reconnecting")
            endConnection(null, "Send refused")
            false
        }

        WebsocketConnectionHandler.SendResult.NOT_CONNECTED -> false
    }

    private val backlogRunnable = object : Runnable {
        override fun run() {
            while (backlog.isNotEmpty() && connection.isConnected) {
                val message = backlog.removeFirst()
                if (!trySend(message)) return
            }
        }
    }

    private fun scheduleHeartbeat() {
        handler.removeCallbacks(heartbeatRunnable)
        handler.postDelayed(heartbeatRunnable, HEARTBEAT_CHECK_MS)
    }

    private fun schedulePersist() {
        handler.removeCallbacks(persistRunnable)
        handler.postDelayed(persistRunnable, PERSIST_DEBOUNCE_MS)
    }

    private fun onConnectionClosed(code: Int?, httpStatus: Int?, throwable: Throwable?) {
        // work of the session in the background was for this connection: its result and the held messages are dropped,
        // so nothing replays stale presence or counts as an answer of the server while offline
        nextConnectionGeneration()
        handler.removeCallbacks(heartbeatRunnable)
        clearBacklog()
        if (code == CloseCode.RATE_LIMITED) {
            rateLimits.limit(session.documentId, SystemClock.elapsedRealtime() + RATE_LIMITED_MIN_DELAY_MS)
        }
        session.onDisconnected()
        persistNow()
        if (code == CloseCode.PROTOCOL_ERROR && session.startOverWhenRefused()) {
            // no error to show: the next connection brings the edits to the server in another way
            listener.onConnectionStatusChanged(false, null, throwable)
            if (wantConnection) handler.post(reconnectRunnable)
            return
        }
        listener.onConnectionStatusChanged(false, code ?: httpStatus, throwable)

        if (!wantConnection) return
        if (code == null && (httpStatus == 401 || httpStatus == 403)) {
            // the upgrade was refused: reconnecting does not help until the user signs in again
            wantConnection = false
            return
        }
        // neither says that the page is deleted, see [isGone]: the tries go on until the server does
        if (code == CloseCode.NOT_FOUND || (code == null && httpStatus == 404)) checkGone()
        when (code) {
            // not recoverable by reconnecting
            CloseCode.NORMAL, CloseCode.UNAUTHORIZED, CloseCode.PROTOCOL_ERROR -> wantConnection = false

            // the changes stay in the copy, and another connection would send them again: only
            // the user tries again, see [connect]
            CloseCode.TOO_LARGE -> wantConnection = false

            // the role of the account changed: one reconnect applies the new role, a second
            // 4003 means the actor is really not allowed
            CloseCode.FORBIDDEN -> if (forbiddenRetried) {
                wantConnection = false
            } else {
                forbiddenRetried = true
                handler.post(reconnectRunnable)
            }

            else -> {
                val backoff = (RECONNECT_BASE_DELAY_MS shl reconnectAttempt.coerceAtMost(5))
                    .coerceAtMost(RECONNECT_MAX_DELAY_MS)
                // the server takes the message again once the user's rate allows it
                val delay = if (code == CloseCode.RATE_LIMITED) backoff.coerceAtLeast(RATE_LIMITED_MIN_DELAY_MS) else backoff
                reconnectAttempt++
                handler.postDelayed(reconnectRunnable, delay)
            }
        }
    }

    private fun checkGone() {
        if (goneCheck?.isActive == true) return
        goneCheck = gateScope.launch {
            val gone = try {
                isGone()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Could not ask whether ${session.documentId} still exists")
                false
            }
            if (gone && wantConnection && !connection.isConnected) onGone()
        }
    }

    /** the server does not have the page any more: another try would only get the same answer */
    private fun onGone() {
        wantConnection = false
        handler.removeCallbacks(reconnectRunnable)
        gatedConnector.cancel()
        listener.onDocumentDeleted()
    }

    /**
     * Runs [block] on the session. A panic of Automerge breaks the copy in memory for good (every later call panics
     * too), so instead of ending the app the copy is loaded again from the store and the connection starts over.
     *
     * @param fallback what to answer when [block] panicked, after the copy was loaded again
     */
    private inline fun <T> recovering(fallback: () -> T, block: () -> T): T = try {
        block()
    } catch (e: RuntimeException) {
        if (!e.isAutomergePanic()) throw e
        recoverFromPanic(e)
        fallback()
    }

    private fun recoverFromPanic(panic: RuntimeException) {
        Timber.e(panic, "Automerge panicked, loading the local copy of ${session.documentId} again")
        handler.removeCallbacks(syncRunnable)
        handler.removeCallbacks(persistRunnable)
        try {
            session.reloadAfterPanic()
        } catch (e: UnreadableCopyException) {
            Timber.e(e, "The stored copy of ${session.documentId} can't be read either")
            disconnect(reason = "No readable copy")
            listener.onLocalCopyUnreadable()
            return
        }
        if (connection.isConnected) {
            dropConnection(CloseCode.GOING_AWAY, "Reloading the document")
            // reconnects like after a failure, with a new sync state for the new copy
            onConnectionClosed(code = null, httpStatus = null, throwable = panic)
        }
    }

    /**
     * The session stopped syncing (see [InitialContentException]). The connection ends with the error, and a new one
     * starts over after the backoff of a failure. After [MAX_INITIAL_CONTENT_FAILURES] in a row it gives up with a
     * [DocumentNotLoadableException], until [connect] is called again: the same document would only fail again.
     */
    private fun onInitialContentFailed(e: InitialContentException) {
        Timber.e(e, "Could not take the document ${session.documentId} from the server")
        handler.removeCallbacks(syncRunnable)
        initialContentFailures++
        val gaveUp = initialContentFailures >= MAX_INITIAL_CONTENT_FAILURES
        if (gaveUp) wantConnection = false
        if (connection.isConnected) {
            dropConnection(CloseCode.GOING_AWAY, "Could not load the document")
            onConnectionClosed(code = null, httpStatus = null, throwable = if (gaveUp) DocumentNotLoadableException(e) else e)
        } else if (gaveUp) {
            // the close of the socket is on its way and reconnects no more, but the user has to learn why
            listener.onConnectionStatusChanged(false, null, DocumentNotLoadableException(e))
        }
    }

    /** whatever was posted or held for the connection before does not apply any more */
    private fun nextConnectionGeneration() {
        connectionGeneration++
        heldGeneration = null
        heldMessages.clear()
    }

    private fun handleMessage(text: String) = handleSessionCall { session.onMessage(text) }

    private fun handleSessionCall(block: () -> Unit) {
        try {
            recovering({}) { block() }
        } catch (e: InitialContentException) {
            onInitialContentFailed(e)
        } catch (e: UnmergeableException) {
            Timber.w(e, "Starting over with the document of the server")
            if (connection.isConnected) {
                dropConnection(CloseCode.GOING_AWAY, "Starting over")
                onConnectionClosed(code = null, httpStatus = null, throwable = null)
            }
        } catch (e: Exception) {
            Timber.e(e, "Error handling sync message")
        }
    }

    /**
     * Runs [work] of the session off the main thread (a rebase onto a new lineage takes seconds on a big page, an ANR
     * on the main thread). The messages of the server wait meanwhile, in order: they belong to what [done] sets up. A
     * result for a connection that ended does not apply any more, the next one starts over.
     */
    private fun <T> runInBackground(work: () -> T, done: (Result<T>) -> Unit, unused: (T) -> Unit) {
        val generation = connectionGeneration
        heldGeneration = generation
        backgroundScope.launch {
            val result = runCatching(work)
            handler.post {
                if (generation != connectionGeneration) {
                    result.onSuccess(unused)
                    return@post
                }
                heldGeneration = null
                handleSessionCall { done(result) }
                // a message may start background work again
                while (heldMessages.isNotEmpty() && heldGeneration != connectionGeneration) {
                    handleMessage(heldMessages.removeFirst())
                }
            }
        }
    }

    private fun post(block: () -> Unit) {
        handler.post(block)
    }

    companion object {
        /** @param websocketBaseUrl what all websocket URLs of the server start with, ending in a slash */
        fun documentWebsocketUrl(websocketBaseUrl: String, documentId: String) =
            "${websocketBaseUrl}document/$documentId/ws/"

        /** identifies a server in a stored copy */
        fun originOf(hostname: String, port: Int) = "$hostname:$port"

        /** batch keystrokes into one sync message (protocol: 50 to 100 ms) */
        const val SYNC_BATCH_DELAY_MS = 75L

        const val PERSIST_DEBOUNCE_MS = 1000L

        const val HEARTBEAT_INTERVAL_MS = 5_000L
        const val HEARTBEAT_CHECK_MS = 1_000L
        const val SERVER_TIMEOUT_MS = 15_000L

        const val RECONNECT_BASE_DELAY_MS = 1_000L
        const val RECONNECT_MAX_DELAY_MS = 30_000L

        /** see [onInitialContentFailed] */
        const val MAX_INITIAL_CONTENT_FAILURES = 5

        /** the shortest wait after a close with [CloseCode.RATE_LIMITED], docs/sync-protocol.md "Limits" */
        const val RATE_LIMITED_MIN_DELAY_MS = 10_000L

        /** how often a message that OkHttp had no room for is tried again */
        const val BACKLOG_RETRY_MS = 100L

    }
}
