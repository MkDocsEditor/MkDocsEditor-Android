package de.markusressel.mkdocsrestclient.sync.automerge

/**
 * A document that is kept in sync with the server, see [AutomergeDocumentSyncManager]
 */
interface SyncedDocument : EditableTextDocument {
    val documentId: String
    val hasLocalCopy: Boolean
    val hasUnsyncedChanges: Boolean
    val readOnly: Boolean

    /** a page created on this device that the server did not register yet, it can't connect until then */
    val isUnregistered: Boolean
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

    /** Writes the local copy to disk right away. @return false when that failed, for example without space on the device */
    fun persistNow(): Boolean

    /** Ends the connection and writes the local copy. The object can not be used after this. */
    fun shutdown()
}

/**
 * Who makes the local changes of a copy, and which lineage of the server document they belong to
 *
 * @param actorId the actor of the next local change of this copy (32 hex characters)
 * @param epoch the lineage of the server document
 * @param lastEditAt when the text was rebased onto this lineage: the time of the newest edit in it that the server does
 * not have, see [StoredDocument.lastEditAt]
 * @param keepsHistory whether the text of the actors before is still in the document, with what they linked to
 */
data class CopyLineage(val actorId: String, val epoch: String, val lastEditAt: Long? = null, val keepsHistory: Boolean = false)
