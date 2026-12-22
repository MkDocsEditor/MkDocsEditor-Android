package de.markusressel.mkdocseditor.feature.uploads.domain

import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import de.markusressel.mkdocsrestclient.sync.automerge.ConnectGate
import de.markusressel.mkdocsrestclient.sync.automerge.CopyLineage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The gate of a page's websocket: the files this device staged on the page's server are registered before the link
 * text of the page reaches the server. Signed out as another account, nothing waits.
 */
internal fun stagingGate(owner: () -> CurrentOwner, registrations: PendingRegistrations) = ConnectGate {
    val current = owner()
    if (current.maySend) registrations.awaitRegistered(current.owner)
}

/** tells what a page links to about its new actor, the server rewrites only links of the actor it knows */
internal class StagingListener(
    private val listener: AutomergeDocumentSyncManager.Listener,
    private val documentId: String,
    /** @return whether something has to register again, see [LocalPages.onLineageChanged] */
    private val onNewLineage: (lineage: CopyLineage, text: String?) -> Boolean,
    /** @return whether something has to register again, see [LocalPages.onActorAdded] */
    private val onNewActor: (lineage: CopyLineage) -> Boolean,
    /** files or pages have to register again: the gate waits for them, and a run sends them now */
    private val onRestaged: suspend () -> Unit,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : AutomergeDocumentSyncManager.Listener by listener {

    /** the text that came with the next lineage, both on the thread of the session */
    private var replacedText: String? = null

    override fun onTextReplaced(text: String) {
        replacedText = text
        listener.onTextReplaced(text)
    }

    override fun onLineageChanged(lineage: CopyLineage) {
        val text = replacedText.also { replacedText = null }
        listener.onLineageChanged(lineage)
        relink { onNewLineage(lineage, text) }
    }

    override fun onActorAdded(lineage: CopyLineage) {
        listener.onActorAdded(lineage)
        relink { onNewActor(lineage) }
    }

    private fun relink(change: () -> Boolean) {
        scope.launch {
            try {
                if (withContext(io) { change() }) onRestaged()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e) { "Could not give what $documentId links to the new actor" }
            }
        }
    }
}
