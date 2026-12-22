package de.markusressel.mkdocseditor.data.persistence.entity

import io.objectbox.annotation.ConflictStrategy
import io.objectbox.annotation.Entity
import io.objectbox.annotation.Id
import io.objectbox.annotation.Index
import io.objectbox.annotation.Unique

/**
 * A file or page of this device that the server has by now. A page with text the server does not have can still link to
 * it. When that page gets a new actor, the item registers again for its links, see docs/offline-resources.md section 5
 * of the backend.
 */
@Entity
data class SentItemEntity(
    @Id var entityId: Long = 0,
    /** the key of its registration */
    @Unique(onConflict = ConflictStrategy.REPLACE) var reservationId: String = "",
    /** the server, as `host:port` like the local copies of documents */
    @Index var origin: String = "",
    /** the username of the account that registered it */
    @Index var account: String = "",
    /** `document` or `resource` */
    var type: String = "",
    /** the path it was registered with */
    var path: String = "",
    /** of a file */
    var sha256: String? = null,
    var size: Long = 0,
    var mimeType: String? = null,
    /** the links the server does not know the actor of yet, as JSON: an array of `{id, actorId, path, destination}` */
    var waitingJson: String = "[]",
    var failures: Int = 0,
    /** not registered again before this time (ms since the epoch), after an error of the server */
    var retryAt: Long = 0,
    var doneAt: Long = 0,
    /** when the server first answered with its name (ms since the epoch), null when it is not known */
    var namedAt: Long? = null,
)
