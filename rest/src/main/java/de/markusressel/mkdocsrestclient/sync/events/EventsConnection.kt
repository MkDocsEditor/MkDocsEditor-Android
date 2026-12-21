package de.markusressel.mkdocsrestclient.sync.events

import de.markusressel.mkdocsrestclient.AuthorizationProvider
import de.markusressel.mkdocsrestclient.moshi
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager.Companion.HEARTBEAT_INTERVAL_MS
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager.Companion.RECONNECT_BASE_DELAY_MS
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager.Companion.RECONNECT_MAX_DELAY_MS
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager.Companion.SERVER_TIMEOUT_MS
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.CloseCode
import de.markusressel.mkdocsrestclient.sync.automerge.protocol.MessageEnvelope
import de.markusressel.mkdocsrestclient.sync.websocket.WebsocketConnectionHandler
import de.markusressel.mkdocsrestclient.sync.websocket.WebsocketConnectionListener
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

private const val HELLO = """{"type":"hello","client":"MkDocsEditor-Android"}"""
private const val HEARTBEAT = """{"type":"heartbeat"}"""
private const val HTTP_UNAUTHORIZED = 401

private val envelopes = moshi.adapter(MessageEnvelope::class.java)

/**
 * What the events websocket says may have changed on the server. A new kind of change is a new [Change], so every
 * place that has to know about it fails to compile until it does.
 */
sealed interface ServerEvent {
    /**
     * A new connection, or a new subscriber of an open one. Changes get lost while there is no connection, so this
     * means: load again what you show.
     */
    data object Connected : ServerEvent

    /** a change the server reported, see docs/sync-protocol.md "Events websocket" */
    sealed class Change(internal val type: String) : ServerEvent {
        internal companion object {
            /** every change that can be read from a message */
            val all: List<Change> get() = listOf(TreeChanged, PinsChanged, FeedChanged, SearchHistoryChanged, FeedAudiencesChanged, ReservationsChanged)
        }
    }

    data object TreeChanged : Change("tree-changed")
    data object PinsChanged : Change("pins-changed")
    data object FeedChanged : Change("feed-changed")
    data object SearchHistoryChanged : Change("search-history-changed")
    data object FeedAudiencesChanged : Change("feed-audiences-changed")

    /** files on their way to the server were registered, moved or finished, see docs/offline-resources.md */
    data object ReservationsChanged : Change("reservations-changed")
}

/**
 * @return the change this message of the events websocket reports, null for other messages, also for changes of a newer
 * server that this app does not know yet
 */
internal fun serverEventOf(message: String): ServerEvent.Change? = try {
    val type = envelopes.fromJson(message)?.type
    ServerEvent.Change.all.firstOrNull { it.type == type }
} catch (e: Exception) {
    Timber.w(e, "Unreadable message of the events websocket")
    null
}

/** @return how long to wait before the given attempt to connect again */
fun reconnectDelayMs(attempt: Long): Long =
    (RECONNECT_BASE_DELAY_MS shl attempt.coerceAtMost(5).toInt()).coerceAtMost(RECONNECT_MAX_DELAY_MS)

/** a connection that stayed up this long starts the waits before reconnecting over */
const val STABLE_CONNECTION_MS = RECONNECT_MAX_DELAY_MS

/** a server this silent is gone: it answers each heartbeat, and the client sends one every [HEARTBEAT_INTERVAL_MS] */
const val EVENTS_SERVER_TIMEOUT_MS = SERVER_TIMEOUT_MS

/**
 * One connection to the events websocket: emits [ServerEvent.Connected] when it is open, then the changes. Fails when
 * the connection is lost, so the caller decides when to connect again. When the server refuses the session it completes
 * instead, because connecting again does not help until the user signs in.
 *
 * @param url the url of the events websocket, see docs/sync-protocol.md "Events websocket"
 * @param onRefused called on another thread, right before this flow completes because of a refused session
 * @param onReceived called on another thread for every message, also the heartbeats, so the caller can tell a silent
 * connection
 */
fun eventsConnection(
    url: String,
    authorizationProvider: AuthorizationProvider,
    onRefused: () -> Unit,
    onReceived: () -> Unit = {},
): Flow<ServerEvent> = connectOnce(url, authorizationProvider, onRefused, onReceived)

/** @param serverTimeoutMs a server this silent is gone, even if the socket doesn't know yet: it sends heartbeats itself */
internal fun connectOnce(
    url: String,
    authorizationProvider: AuthorizationProvider,
    onRefused: () -> Unit,
    onReceived: () -> Unit = {},
    heartbeatIntervalMs: Long = HEARTBEAT_INTERVAL_MS,
    serverTimeoutMs: Long = SERVER_TIMEOUT_MS,
): Flow<ServerEvent> = callbackFlow {
    val connection = WebsocketConnectionHandler(authorizationProvider)
    val lastReceivedAt = AtomicLong(nowMs())
    connection.setListener(object : WebsocketConnectionListener {
        override fun onOpen() {
            lastReceivedAt.set(nowMs())
            onReceived()
            connection.send(HELLO)
            trySend(ServerEvent.Connected)
        }

        override fun onMessage(text: String) {
            lastReceivedAt.set(nowMs())
            onReceived()
            val change = serverEventOf(text) ?: return
            // a lost change is never silent: a new connection makes everyone load again
            if (trySend(change).isFailure) close(IOException("The events of the websocket are not taken fast enough"))
        }

        override fun onClosed(code: Int?, httpStatus: Int?, throwable: Throwable?) {
            if (code == CloseCode.UNAUTHORIZED || httpStatus == HTTP_UNAUTHORIZED) {
                onRefused()
                close()
            } else {
                close(IOException("Events websocket closed: $code", throwable))
            }
        }
    })
    connection.connect(url)
    val heartbeat = launch {
        while (isActive) {
            delay(heartbeatIntervalMs)
            if (connection.isConnected && nowMs() - lastReceivedAt.get() > serverTimeoutMs) {
                close(IOException("No message on the events websocket for $serverTimeoutMs ms"))
                return@launch
            }
            connection.send(HEARTBEAT)
        }
    }
    awaitClose {
        heartbeat.cancel()
        connection.disconnect(CloseCode.NORMAL, "Done")
    }
}

private fun nowMs() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
