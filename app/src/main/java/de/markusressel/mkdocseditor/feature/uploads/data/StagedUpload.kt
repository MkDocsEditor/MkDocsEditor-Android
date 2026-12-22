package de.markusressel.mkdocseditor.feature.uploads.data

import com.squareup.moshi.JsonClass
import de.markusressel.mkdocsrestclient.reservation.ReservationReason

/**
 * The server and account a staged file belongs to. Only that account on that server registers and sends it, other
 * accounts only see that it waits (docs/offline-resources.md section 16 in the backend).
 *
 * @param origin the server, as `host:port` like the local copies of documents
 * @param account the username, empty on a server without accounts
 */
@JsonClass(generateAdapter = true)
internal data class UploadOwner(val origin: String, val account: String) {
    /** what was made before the first sign-in, or on a server without accounts */
    val isNobody: Boolean get() = account.isEmpty()
}

internal enum class StagedState(val value: String) {
    /** not registered yet, or changed since */
    Staged("staged"),

    /** the server reserved the path, the bytes are on their way */
    Registered("registered"),

    /** the server refused it, see [StagedUpload.reason]; it stays until the user acts */
    Rejected("rejected");

    companion object {
        fun of(value: String): StagedState = entries.firstOrNull { it.value == value } ?: Staged
    }
}

/**
 * A page that links to a staged file. The server rewrites only the links this copy inserted, when the file lands on
 * another path than requested.
 *
 * @param id the id of the page
 * @param actorId the actor of the copy that inserted the link
 * @param path the page's path relative to the docs folder
 * @param destination the link destination as written in the page
 */
@JsonClass(generateAdapter = true)
internal data class LinkingPage(
    val id: String,
    val actorId: String,
    val path: String,
    val destination: String,
)

/** the server takes no more pages per item */
private const val MAX_LINKS = 100

/** The server takes the first link of each page and actor, and looks for the others itself */
internal fun List<LinkingPage>.withinLimit(): List<LinkingPage> =
    (distinctBy { it.id to it.actorId } + this).distinct().take(MAX_LINKS)

/**
 * A replace: a new version of an existing file (docs/offline-resources.md section 14 in the backend)
 *
 * @param id the id of the file
 * @param baseSha256 the hash of the version the user replaced, lowercase hex
 */
internal data class ReplaceTarget(val id: String, val baseSha256: String)

/**
 * A version of a file on the server a replace did not overwrite, because it had changed
 *
 * @param changedBy the name of who changed it last, null when not known
 */
@JsonClass(generateAdapter = true)
internal data class KeptVersion(
    val id: String,
    val path: String,
    val sha256: String,
    val size: Long,
    val modtime: Long,
    val changedBy: String? = null,
)

/**
 * A file that goes once a replace replaced its file: the copy an earlier replace kept next to it ("Use mine in the
 * pages", docs/offline-resources.md section 12 in the backend). It is deleted with the hash of the version the user saw,
 * and only while no other pages link to it than [confirmedPages].
 *
 * @param decidedAt when the user chose it: what the user did with the copy since counts more
 */
@JsonClass(generateAdapter = true)
internal data class Superseded(
    val id: String,
    val path: String,
    val name: String,
    val sha256: String,
    val size: Long,
    val modtime: Long,
    val confirmedPages: List<String> = emptyList(),
    val decidedAt: Long,
)

/**
 * A file this device added that the server does not have yet, see docs/offline-resources.md section 4 in the backend
 *
 * @param path the intended path relative to the docs folder
 * @param sha256 of the bytes as they are sent, lowercase hex
 * @param documents the pages it was staged with: the server refuses the file when one of them is gone
 * @param addedLinks links to it that other pages have since they got a new actor. They never keep the file from the
 * server: it gets them once it has the file, see [SentItem.waiting].
 * @param finalPath where the server put it, final until a move changes it
 * @param namedAt when the server first said a [finalPath] other than [path], or last said that it is the same, in the time of
 * the device. Null when that is not known.
 * @param received the bytes the server has
 * @param failures how often in a row the server answered this file with an error
 * @param retryAt not registered or sent again before this time, after such an error
 * @param revision grows with each change that needs a new registration
 * @param replace set for a new version of an existing file
 * @param keptBoth with [replace], from the server: the file had changed, this version goes next to it
 * @param recreated with [replace], from the server: the file had been deleted, this version brings it back
 * @param supersedes with [replace]: deleted once this replaced its file
 */
internal data class StagedUpload(
    val reservationId: String,
    val owner: UploadOwner,
    val path: String,
    val sha256: String,
    val size: Long,
    val mimeType: String,
    val documents: List<LinkingPage> = emptyList(),
    val addedLinks: List<LinkingPage> = emptyList(),
    val state: StagedState = StagedState.Staged,
    val reason: String? = null,
    val message: String? = null,
    val finalPath: String? = null,
    val finalId: String? = null,
    val namedAt: Long? = null,
    val received: Long = 0,
    val hashMismatches: Int = 0,
    val failures: Int = 0,
    val retryAt: Long = 0,
    val revision: Long = 0,
    val createdAt: Long = 0,
    val replace: ReplaceTarget? = null,
    val keptBoth: KeptVersion? = null,
    val recreated: Boolean = false,
    val supersedes: Superseded? = null,
) {
    val name: String get() = (finalPath ?: path).substringAfterLast('/')

    /** goes in the place of the file it replaces, as far as known: the pages that show that file show this version */
    val replacesInPlace: Boolean get() = replace != null && keptBoth == null && !recreated

    val isImage: Boolean get() = mimeType.startsWith("image/")

    /** rejected because the server holds too many pending files right now: registers again later on its own */
    val retriesLater: Boolean get() = state == StagedState.Rejected && reason == ReservationReason.QUOTA

    /** rejected for good: the user has to act (try again, or discard it) */
    val needsUser: Boolean get() = state == StagedState.Rejected && !retriesLater

    /** waits for the server: staged, registered, or rejected for now (see [retriesLater]) */
    val waitsForServer: Boolean get() = !needsUser

    /** a registration or a chunk may go out now, see [retryAt] */
    fun isDue(now: Long): Boolean = retryAt <= now

    /** needs a new registration: the server learns about the change before the pages sync */
    fun restaged(): StagedUpload = copy(state = StagedState.Staged, revision = revision + 1)

    /**
     * registers again under [reservationId]: the server refuses the old one for good (another account's, or changed);
     * it decides the path anew
     */
    fun withNewReservation(reservationId: String): StagedUpload =
        restaged().copy(
            reservationId = reservationId, finalPath = null, finalId = null, namedAt = null, received = 0, keptBoth = null, recreated = false,
        )

    /** the server decided on the name of the file: a link to [path] that is typed later can mean another file */
    fun named(path: String?, id: String?, now: Long): StagedUpload = copy(
        finalPath = path ?: finalPath,
        finalId = id ?: finalId,
        // it had another name before already, from an older version of this app perhaps: then nobody knows since when
        namedAt = if (path == null || (finalPath != null && finalPath != this.path)) namedAt else now,
    )

    /**
     * Whether a link to [path] means this file, in a page the registration does not name
     *
     * @param lastEditAt the newest edit of that page the server does not have
     */
    fun isMeantBy(lastEditAt: Long?, now: Long): Boolean = finalPath == null || finalPath == path || isFromBefore(lastEditAt, namedAt, now)

    /** the user tries a rejected file again: it registers anew, without the waiting time of earlier errors */
    fun retried(): StagedUpload =
        restaged().copy(reason = null, message = null, failures = 0, retryAt = 0, hashMismatches = 0)

    /** the server answered with an error: the file waits longer each time, and the others go first meanwhile */
    fun failed(now: Long): StagedUpload {
        val count = failures + 1
        return copy(failures = count, retryAt = now + retryDelay(count))
    }

    /** the server took a part of it: earlier errors do not count any more */
    fun recovered(): StagedUpload = if (failures == 0 && retryAt == 0L) this else copy(failures = 0, retryAt = 0)

    companion object {
        /**
         * Whether an edit is older than the name an item got. A time in the future is from a clock that was set back since:
         * then nothing is sure, as without a time. A link that is left alone can be seen, one that leads to the wrong file can't.
         */
        fun isFromBefore(lastEditAt: Long?, namedAt: Long?, now: Long): Boolean =
            namedAt != null && namedAt <= now && lastEditAt != null && lastEditAt <= namedAt

        const val FIRST_RETRY_DELAY_MS = 60_000L
        const val MAX_RETRY_DELAY_MS = 60 * 60_000L

        /** how long something waits after this many errors in a row */
        fun retryDelay(failures: Int): Long = (FIRST_RETRY_DELAY_MS shl minOf(failures - 1, 6)).coerceAtMost(MAX_RETRY_DELAY_MS)
    }
}

/**
 * The staged replaces that go in the place of this file, also a rejected one: a delete or another replace builds on
 * their base. One the server keeps next to the file is on its way to a file of its own, and stays.
 */
internal fun List<StagedUpload>.replacesOf(resourceId: String): List<StagedUpload> =
    filter { it.replace?.id == resourceId && it.replacesInPlace }

/** the hash of the version these replaces build on, null without one */
internal fun List<StagedUpload>.base(): String? = firstNotNullOfOrNull { it.replace?.baseSha256 }
