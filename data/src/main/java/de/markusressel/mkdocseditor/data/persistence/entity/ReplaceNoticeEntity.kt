package de.markusressel.mkdocseditor.data.persistence.entity

import io.objectbox.annotation.Entity
import io.objectbox.annotation.Id
import io.objectbox.annotation.Index

/**
 * What a replace did instead of replacing the file (docs/offline-resources.md section 12 in the backend): it kept both
 * versions because the file had changed, or brought back a file that had been deleted. It stays until the user decides
 * or dismisses it.
 */
@Entity
data class ReplaceNoticeEntity(
    @Id var entityId: Long = 0,
    /** the server, as `host:port` like the local copies of documents */
    @Index var origin: String = "",
    /** the username, empty on a server without accounts */
    @Index var account: String = "",
    /** `kept-both` or `recreated` */
    var kind: String = "",
    /** the path of the file the user replaced, as the user knew it */
    var replacedPath: String = "",
    /** the user's version on the server: its id, path, hash, size and time */
    var mineId: String = "",
    var minePath: String = "",
    var mineSha256: String = "",
    var mineSize: Long = 0,
    var mineModtime: Long = 0,
    /** the server had this version already, as a file someone added before */
    var mineShared: Boolean = false,
    /** with `kept-both`: the version that had changed, which the pages keep showing */
    var otherId: String? = null,
    var otherPath: String? = null,
    var otherSha256: String? = null,
    var otherSize: Long = -1,
    var otherModtime: Long = 0,
    /** with `kept-both`: who changed it last, null when not known */
    var changedBy: String? = null,
    var createdAt: Long = 0,
)
