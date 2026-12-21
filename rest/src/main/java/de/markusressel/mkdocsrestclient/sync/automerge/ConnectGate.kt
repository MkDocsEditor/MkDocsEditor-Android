package de.markusressel.mkdocsrestclient.sync.automerge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Awaited before every connect of a document websocket, reconnects included. What this device created offline is
 * registered with the server first, so the server knows about it before the link text of the pages arrives (section
 * 10 of docs/offline-resources.md in the backend). It opens at once when there is nothing to register, and after an
 * error or a timeout, so text sync never depends on files.
 */
fun interface ConnectGate {
    suspend fun awaitOpen()

    companion object {
        /** a gate that never waits */
        val OPEN = ConnectGate { }
    }
}

/**
 * Runs each connect after the [gate] opened, one at a time: a new connect or [cancel] drops a connect that still
 * waits. Without a wait (the normal case) and with an immediate dispatcher in [scope], the connect runs within the call.
 */
class GatedConnector(
    private val scope: CoroutineScope,
    private val gate: ConnectGate,
) {
    private var waiting: Job? = null

    /** @param connect called once the gate is open, unless a later call or [cancel] came first */
    fun connect(connect: () -> Unit) {
        waiting?.cancel()
        waiting = scope.launch {
            try {
                gate.awaitOpen()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // the gate never keeps the text from syncing
                Timber.e(e, "The connect gate failed, connecting anyway")
            }
            connect()
        }
    }

    fun cancel() {
        waiting?.cancel()
        waiting = null
    }
}
