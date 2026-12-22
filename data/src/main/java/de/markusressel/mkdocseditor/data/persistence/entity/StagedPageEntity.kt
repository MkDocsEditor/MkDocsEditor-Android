package de.markusressel.mkdocseditor.data.persistence.entity

import io.objectbox.annotation.ConflictStrategy
import io.objectbox.annotation.Entity
import io.objectbox.annotation.Id
import io.objectbox.annotation.Index
import io.objectbox.annotation.Unique

/**
 * A page or folder created on this device (docs/offline-resources.md section 7 of the backend), or a page the server no
 * longer has while this device still has text of it. The text itself is in the local copy of the page.
 */
@Entity
data class StagedPageEntity(
    @Id var entityId: Long = 0,
    /** the id of the page or folder, a UUID v4 in canonical lowercase form; also the key of its registration */
    @Unique(onConflict = ConflictStrategy.FAIL) var pageId: String = "",
    /** the server, as `host:port` like the local copies of documents */
    @Index var origin: String = "",
    /** the username of the account that created it; only that account registers it */
    @Index var account: String = "",
    /** `document` or `section` */
    var type: String = "",
    /** the intended path relative to the docs folder, of a page with `.md` */
    var path: String = "",
    /** the name the server showed for a page it deleted */
    var title: String? = null,
    /** `staged`, `done`, `rejected` or `discarded` */
    @Index var state: String = "",
    /** why the server refused it, see docs/offline-resources.md section 13 */
    var reason: String? = null,
    var message: String? = null,
    /** a registration went out and may have reached the server, although no answer said so */
    var sent: Boolean = false,
    /** from the answer of the server */
    var finalPath: String? = null,
    /** another id than [pageId] only for a folder the server had already */
    var finalId: String? = null,
    /** the lineage the server started for the page, and the heads it adopted, as a JSON array */
    var epoch: String? = null,
    var headsJson: String? = null,
    /** the server changed the name because it was taken; true until the user has seen it */
    var renamedNotice: Boolean = false,
    /** the page went on with an earlier text because its copy could not be read; true until the user has seen it */
    var earlierTextNotice: Boolean = false,
    /** false for a page of the server that was deleted there while this device still needed it */
    var createdHere: Boolean = true,
    /** a tree that was read after [doneAt] arrived: from then on the tree decides about the page */
    var settled: Boolean = false,
    /** earlier ids of the page, as a JSON array: it got a new one because the server refused the old one for good */
    var formerIdsJson: String = "[]",
    var failures: Int = 0,
    /** not registered again before this time (ms since the epoch), after an error of the server */
    var retryAt: Long = 0,
    var doneAt: Long = 0,
    var createdAt: Long = 0,
)
