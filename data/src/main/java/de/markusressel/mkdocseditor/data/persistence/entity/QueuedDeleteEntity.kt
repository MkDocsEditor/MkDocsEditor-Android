package de.markusressel.mkdocseditor.data.persistence.entity

import io.objectbox.annotation.Entity
import io.objectbox.annotation.Id
import io.objectbox.annotation.Index

/**
 * A file the user deleted without a connection (docs/offline-resources.md section 14 in the backend). It is deleted on
 * the server only if it is still the version the user saw and no more pages link to it than the user was shown;
 * otherwise it stays, and the record holds what the user is told.
 */
@Entity
data class QueuedDeleteEntity(
    @Id var entityId: Long = 0,
    /** the server, as `host:port` like the local copies of documents */
    @Index var origin: String = "",
    /** the username, empty on a server without accounts */
    @Index var account: String = "",
    @Index var resourceId: String = "",
    /** relative to the docs folder, as the user saw it */
    var path: String = "",
    var name: String = "",
    /** of the version the user saw, lowercase hex; null when its bytes were not on the device */
    var sha256: String? = null,
    /** the version the user saw */
    var modtime: Long = 0,
    var filesize: Long = 0,
    /**
     * JSON list of the ids of the pages the user was shown as linking to it; null when they could not be loaded, then
     * every page that links to it keeps it
     */
    var seenPagesJson: String? = null,
    /** `queued`, `changed` or `more-links` */
    @Index var state: String = "",
    /** with `changed`: the hash of the version on the server now */
    var currentSha256: String? = null,
    /** with `changed`, when the bytes there were not hashed: the time of the version on the server now, else 0 */
    var currentModtime: Long = 0,
    /** with `changed`, when the bytes there were not hashed: the size of the version on the server now, else -1 */
    var currentFilesize: Long = -1,
    /** the user deleted it anyway without a known hash: whatever version is there goes */
    var anyVersion: Boolean = false,
    /**
     * the pages that link to it when it is sent count as confirmed: for a delete the app makes on the user's behalf,
     * like deleting a file a replace brought back again; never for a delete whose links were not checked
     */
    var confirmLinksAtSend: Boolean = false,
    /** JSON of the version of another file with the same bytes that has to be on the server for this delete; else null */
    var sameAsJson: String? = null,
    /** with `more-links`: JSON list of the pages that link to it now and were not shown, `{id, path}` */
    var newPagesJson: String = "[]",
    var failures: Int = 0,
    var retryAt: Long = 0,
    var createdAt: Long = 0,
)
