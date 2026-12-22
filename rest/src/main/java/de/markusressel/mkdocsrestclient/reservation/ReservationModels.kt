package de.markusressel.mkdocsrestclient.reservation

import com.squareup.moshi.JsonClass
import de.markusressel.mkdocsrestclient.history.HistoryAuthorModel
import de.markusressel.mkdocsrestclient.resource.ResourceModel
import java.util.Date

/**
 * Registers what this client created and the server does not have yet, see `POST /reservations/` in
 * docs/offline-resources.md of the backend (section 5)
 *
 * @param device shown to others while the files are on their way ("Waiting for upload from Anna (Pixel 8)")
 * @param items folders first, then pages, then files; the server works through them in this order
 */
@JsonClass(generateAdapter = true)
data class ReservationRequestModel(
    val device: String?,
    val items: List<ReservationItemModel>,
)

/**
 * @param reservationId a UUID in canonical lowercase form, made by the client; the key of everything that follows
 * @param type `resource`, `document` or `section`
 * @param path the intended path relative to the docs folder
 * @param sha256 files only: of the bytes as they are sent, lowercase hex
 * @param mode files only: `create`, or `replace` with a base
 * @param base with `replace`: the version the client replaced (docs/offline-resources.md section 14)
 * @param documentState pages only: the Automerge document as saved, Base64
 * @param documents files and pages: the pages this client inserted links to the item into
 */
@JsonClass(generateAdapter = true)
data class ReservationItemModel(
    val reservationId: String,
    val type: String,
    val path: String,
    val sha256: String? = null,
    /** at least 1: the server takes no empty files */
    val size: Long? = null,
    val mimeType: String? = null,
    val mode: String? = null,
    val base: ReservationBaseModel? = null,
    val documentState: String? = null,
    val documents: List<ReservationDocumentModel>? = null,
) {
    companion object {
        const val TYPE_RESOURCE = "resource"
        const val TYPE_DOCUMENT = "document"
        const val TYPE_SECTION = "section"
        const val MODE_CREATE = "create"
        const val MODE_REPLACE = "replace"
    }
}

/** the version a replace replaces, by the hash of its bytes, lowercase hex */
@JsonClass(generateAdapter = true)
data class ReservationBaseModel(val sha256: String)

/**
 * The version a replace did not overwrite because it had changed (docs/offline-resources.md sections 12 and 14): the
 * new version went next to it
 *
 * @param id and [path] are those of the file when the server decided
 * @param changedBy the author of its last change, null without git
 */
@JsonClass(generateAdapter = true)
data class KeptBothModel(
    val id: String,
    val path: String,
    val sha256: String,
    val size: Long,
    val modtime: Date,
    val changedBy: HistoryAuthorModel? = null,
)

/**
 * A page that links to a registered item. The server rewrites only links whose destination [actorId] inserted, when the
 * item lands on another path than requested.
 *
 * @param id the id of the page
 * @param actorId the actor of this client's copy of the page
 * @param path the page's path relative to the docs folder
 * @param destination the link destination as written in the page
 */
@JsonClass(generateAdapter = true)
data class ReservationDocumentModel(
    val id: String,
    val actorId: String,
    val path: String,
    val destination: String,
)

/** one result per item, in the order of the request */
@JsonClass(generateAdapter = true)
data class ReservationResponseModel(
    val results: List<ReservationResultModel> = emptyList(),
)

/**
 * @param state `registered`, `done` or `rejected`, see [ReservationState]
 * @param path the final path, final until a move changes it
 * @param id the final id
 * @param renamed whether the server changed the name, because the requested one was taken
 * @param received files in state `registered`: the bytes the server already has
 * @param resource files in state `done`: the file on the server
 * @param epoch pages in state `done`: the lineage the server started for the page
 * @param heads pages in state `done`: the heads (hex) of the state the server adopted
 * @param reason why the item was rejected, see [ReservationReason]
 * @param field with the reason [ReservationReason.INVALID]: the field of the item that is wrong (`size`, `path`,
 * `documents[2].actorId`, ...)
 * @param keptBoth a replace of a file that had changed: the new version went to [path], next to this one
 * @param recreated a replace of a file that had been deleted: the new version brings it back at [path]
 */
@JsonClass(generateAdapter = true)
data class ReservationResultModel(
    val reservationId: String,
    val state: String,
    val path: String? = null,
    val id: String? = null,
    val renamed: Boolean = false,
    val received: Long? = null,
    val resource: ResourceModel? = null,
    val epoch: String? = null,
    val heads: List<String>? = null,
    val reason: String? = null,
    val message: String? = null,
    val field: String? = null,
    val keptBoth: KeptBothModel? = null,
    val recreated: Boolean = false,
)

/**
 * A file registration as `GET /reservations/` lists it: unfinished ones, and those finished in the last 24 hours
 *
 * @param state `registered`, `receiving`, `rejected`, `done`, `expired` or `cancelled`
 */
@JsonClass(generateAdapter = true)
data class ReservationModel(
    val reservationId: String,
    val type: String? = null,
    val path: String? = null,
    val id: String? = null,
    val state: String,
    val size: Long? = null,
    val received: Long? = null,
    val mimeType: String? = null,
    val uploader: ReservationUploaderModel? = null,
    /** plain text, at most 64 characters, shown escaped */
    val device: String? = null,
    val reason: String? = null,
)

@JsonClass(generateAdapter = true)
data class ReservationUploaderModel(
    val accountId: String? = null,
    val displayName: String? = null,
    val color: String? = null,
)

/** the values of [ReservationResultModel.state] and [ReservationModel.state] */
object ReservationState {
    const val REGISTERED = "registered"
    const val RECEIVING = "receiving"
    const val DONE = "done"
    const val REJECTED = "rejected"
    const val EXPIRED = "expired"
    const val CANCELLED = "cancelled"
}

/** the values of [ReservationResultModel.reason], see docs/offline-resources.md section 13 */
object ReservationReason {
    const val FORBIDDEN = "forbidden"

    /**
     * a malformed item, [ReservationResultModel.field] names the wrong field. Nothing is stored, and the same item
     * gets the same answer again: a bug of this app
     */
    const val INVALID = "invalid"

    const val TOO_LARGE = "too-large"
    const val QUOTA = "quota"
    const val INVALID_NAME = "invalid-name"
    const val BLOCKED = "blocked"
    const val PAGE_DELETED = "page-deleted"
    const val PARENT_IS_FILE = "parent-is-file"
    const val PAGE_REJECTED = "page-rejected"
    const val FOREIGN_ACTOR = "foreign-actor"

    /** a page whose document the server can't take, or a link from a page whose id is none */
    const val INVALID_DOCUMENT = "invalid-document"
    const val HASH_MISMATCH = "hash-mismatch"

    /** the reservation id is the id of another item the server has or had. The file needs a new reservation id */
    const val ID_EXISTS = "id-exists"

    /** the server could not read or save a file. Nothing is stored; register again */
    const val INTERNAL = "internal"

    /** `409` to a chunk: the registration was rejected, expired or cancelled; register again with the same id */
    const val STATE = "state"

    /**
     * a rejected registration result: the reservation has bytes of another file or is done with another file (its
     * `received` are those bytes); the stored reservation stays as it was. As a `409` to a chunk: the registration
     * changed during the upload, register again
     */
    const val CHANGED = "changed"

    /** `409` to a chunk: another total than registered, or more bytes; register again */
    const val SIZE = "size"

    /**
     * a rejected registration result, or the `details.reason` of a `403` to a chunk: the reservation id belongs to
     * another account. The file needs a new reservation id
     */
    const val FOREIGN_RESERVATION = "foreign-reservation"
}

/** How the server took a chunk of a file, see `PUT /reservations/{reservationId}/content/` */
sealed interface ReservationContentAnswer {
    /** the chunk arrived (`204`), the server has [received] bytes now */
    data class Received(val received: Long) : ReservationContentAnswer

    /**
     * the file is complete on the server (`201`, or `200` for a file that was done before). [resource] is null when the
     * file left the tree meanwhile (deleted or moved); the server answers with the reservation's result then. [created]
     * with a `201`: [resource] has the bytes of this file right now
     */
    data class Done(
        val resource: ResourceModel?,
        val result: ReservationResultModel? = null,
        val created: Boolean = false,
    ) : ReservationContentAnswer

    /** the chunk did not start where the server is (`409`, reason `offset`): go on from [received] */
    data class WrongOffset(val received: Long) : ReservationContentAnswer

    /** the whole file did not match its sha256 (`422`); the server dropped what it had */
    data object HashMismatch : ReservationContentAnswer

    /**
     * Any other answer of the server that is not a temporary problem: the reservation is unknown (`404`), the account
     * may not write (`403`), a conflict with [reason] `state`, `changed`, `size`, `parent-is-file`, `blocked` or
     * `invalid-name` (`409`), ...
     */
    data class Refused(val statusCode: Int, val code: String?, val reason: String?, val message: String?) :
        ReservationContentAnswer
}
