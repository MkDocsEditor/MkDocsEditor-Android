package de.markusressel.mkdocsrestclient.sync.automerge

/**
 * Pages and folders created on this device carry the id `local:<reservationId>` until the server registered them
 * (docs/offline-resources.md section 7 in the backend). A page's local copy is stored under that id with the same
 * placeholder epoch, which never reaches the server: no websocket opens for a local id, and neither the text upload
 * nor the move lookups touch it. Everything that has to tell these ids apart goes through this object.
 */
object LocalIds {
    const val PREFIX = "local:"

    /** the id of a page or folder created with [reservationId] */
    fun of(reservationId: String): String = PREFIX + reservationId

    fun isLocal(id: String): Boolean = id.startsWith(PREFIX)

    /** the placeholder epoch of the local copy of a page created on this device, see [isPlaceholderEpoch] */
    fun placeholderEpoch(localId: String): String = localId

    /** an epoch that was never the server's: sent in `hello`, it would name a lineage the server does not know */
    fun isPlaceholderEpoch(epoch: String?): Boolean = epoch != null && epoch.startsWith(PREFIX)
}
