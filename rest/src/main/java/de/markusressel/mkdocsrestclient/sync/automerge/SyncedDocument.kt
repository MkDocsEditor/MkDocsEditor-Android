package de.markusressel.mkdocsrestclient.sync.automerge

/**
 * A document that is kept in sync with the server, see [AutomergeDocumentSyncManager]
 */
interface SyncedDocument : EditableTextDocument {
    val documentId: String
    val hasLocalCopy: Boolean
    val hasUnsyncedChanges: Boolean
    val readOnly: Boolean
    val isConnected: Boolean

    /** the id of this client instance on the server, it can differ from the one this client asked for */
    val instanceIdInUse: String?

    /** the actor and lineage of the local copy, null while there is none */
    val lineage: CopyLineage?

    /** Connects (and keeps reconnecting) until [disconnect] is called */
    fun connect()

    fun disconnect(reason: String)

    fun onLocalSelectionChanged(anchor: Int?, head: Int?)

    /** @param top the first visible character, null if the editor is not visible */
    fun onLocalViewportChanged(top: Int?, bottom: Int?)

    /** @param color what other users see this client in, `#rrggbb`, null for the color of the account */
    fun onLocalColorChanged(color: String?)

    /** @param enabled whether presence carries the position as indexes too, see [DocumentSyncSession.sendPresenceIndexes] */
    fun onPresenceIndexesChanged(enabled: Boolean)

    /** Writes the local copy to disk right away */
    fun persistNow()

    /** Ends the connection and writes the local copy. The object can not be used after this. */
    fun shutdown()

    /**
     * The server registered the page this device created as [LocalIds] id: the copy takes its lineage and moves to
     * [finalId], then connects if a connection was asked for (docs/offline-resources.md section 7, "After the answer")
     *
     * @return false if this document is not that local page
     */
    fun adoptRegistration(adoption: PageAdoption): Boolean
}

/**
 * Who makes the local changes of a copy, and which lineage of the server document they belong to
 *
 * @param actorId the actor of this copy's local changes (32 hex characters)
 * @param epoch the lineage of the server document
 */
data class CopyLineage(
    val actorId: String,
    val epoch: String,
    /** the uuid of the server's document state, null while unknown; files name the page by it when known */
    val uuid: String? = null,
)
