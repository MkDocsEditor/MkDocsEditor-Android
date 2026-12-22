package de.markusressel.mkdocseditor.data.persistence.entity

import io.objectbox.annotation.ConflictStrategy
import io.objectbox.annotation.Entity
import io.objectbox.annotation.Id
import io.objectbox.annotation.Index
import io.objectbox.annotation.Unique

/**
 * A file this device added and the server does not have yet (a staged item of docs/offline-resources.md in the
 * backend, section 4). It stays until the server confirms the file with the same sha256; the bytes are in the staging
 * directory of the server scope, under their sha256.
 */
@Entity
data class StagedUploadEntity(
    @Id var entityId: Long = 0,
    /** a UUID v4 in canonical lowercase form, the key of the registration and of everything after it */
    @Unique(onConflict = ConflictStrategy.FAIL) var reservationId: String = "",
    /** the server, as `host:port` like the local copies of documents */
    @Index var origin: String = "",
    /** the username of the account that added it; only that account registers and sends it */
    @Index var account: String = "",
    /** the intended path relative to the docs folder */
    var path: String = "",
    /** of the bytes as they are sent (after shrinking), lowercase hex */
    @Index var sha256: String = "",
    var size: Long = 0,
    var mimeType: String = "",
    /** `create`, or `replace` with [replaceId] and [baseSha256] */
    var mode: String = "create",
    /** with `replace`: the id of the file it replaces */
    var replaceId: String? = null,
    /** with `replace`: the hash of the version it replaces, lowercase hex */
    var baseSha256: String? = null,
    /** with `replace`, from the registration: the version that had changed, as JSON, see `KeptBothModel` */
    var keptBothJson: String? = null,
    /** with `replace`, from the registration: the file had been deleted, this brings it back */
    var recreated: Boolean = false,
    /**
     * with `replace`: once it replaced the file, this other file (the copy a replace had kept next to it) is deleted,
     * as JSON, see `Superseded`
     */
    var supersedesJson: String? = null,
    /** the pages that link to it, as JSON: an array of `{id, actorId, path, destination}` */
    var documentsJson: String = "[]",
    /** links that other pages have to it since they got a new actor, as JSON like [documentsJson]; null without any */
    var addedLinksJson: String? = null,
    /** `staged`, `registered` or `rejected`; a file that is done is deleted */
    @Index var state: String = "",
    /** why the server rejected it, see docs/offline-resources.md section 13 */
    var reason: String? = null,
    var message: String? = null,
    /** from the answer of the server, final until a move changes them */
    var finalPath: String? = null,
    var finalId: String? = null,
    /** when that answer came (ms since the epoch), null when it is not known */
    var namedAt: Long? = null,
    /** the bytes the server has, where sending goes on */
    var received: Long = 0,
    /** how often the server found the whole file did not match its sha256 */
    var hashMismatches: Int = 0,
    /** how often in a row the server answered this file with an error; it waits behind the others meanwhile */
    var failures: Int = 0,
    /** not registered or sent again before this time (ms since the epoch), after an error of the server */
    var retryAt: Long = 0,
    /** grows with each change that needs a new registration, so an answer to an older one does not undo it */
    var revision: Long = 0,
    var createdAt: Long = 0,
    var updatedAt: Long = 0,
)
