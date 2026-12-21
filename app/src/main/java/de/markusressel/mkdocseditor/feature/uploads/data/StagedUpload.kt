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
internal data class UploadOwner(val origin: String, val account: String)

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
 * @param id the id of the page when the link was inserted; the server follows moves of it
 * @param epoch the lineage of the copy, null if it has none yet
 * @param actorId the actor of the copy that inserted the link
 * @param path the page's path relative to the docs folder
 * @param destination the link destination as written in the page
 */
@JsonClass(generateAdapter = true)
internal data class LinkingPage(
    val id: String,
    val epoch: String?,
    val actorId: String,
    val path: String,
    val destination: String,
)

/**
 * A file this device added that the server does not have yet, see docs/offline-resources.md section 4 in the backend
 *
 * @param path the intended path relative to the docs folder
 * @param sha256 of the bytes as they are sent, lowercase hex
 * @param finalPath where the server put it, final until a move changes it
 * @param received the bytes the server has
 * @param failures how often in a row the server answered this file with an error
 * @param retryAt not registered or sent again before this time, after such an error
 * @param revision grows with each change that needs a new registration
 */
internal data class StagedUpload(
    val reservationId: String,
    val owner: UploadOwner,
    val path: String,
    val sha256: String,
    val size: Long,
    val mimeType: String,
    val documents: List<LinkingPage> = emptyList(),
    val state: StagedState = StagedState.Staged,
    val reason: String? = null,
    val message: String? = null,
    val finalPath: String? = null,
    val finalId: String? = null,
    val received: Long = 0,
    val hashMismatches: Int = 0,
    val failures: Int = 0,
    val retryAt: Long = 0,
    val revision: Long = 0,
    val createdAt: Long = 0,
) {
    val name: String get() = (finalPath ?: path).substringAfterLast('/')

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
        restaged().copy(reservationId = reservationId, finalPath = null, finalId = null, received = 0)

    /** the user tries a rejected file again: it registers anew, without the waiting time of earlier errors */
    fun retried(): StagedUpload =
        restaged().copy(reason = null, message = null, failures = 0, retryAt = 0, hashMismatches = 0)

    /** the server answered with an error: the file waits longer each time, and the others go first meanwhile */
    fun failed(now: Long): StagedUpload {
        val count = failures + 1
        val delay = (FIRST_RETRY_DELAY_MS shl minOf(count - 1, 6)).coerceAtMost(MAX_RETRY_DELAY_MS)
        return copy(failures = count, retryAt = now + delay)
    }

    /** the server took a part of it: earlier errors do not count any more */
    fun recovered(): StagedUpload = if (failures == 0 && retryAt == 0L) this else copy(failures = 0, retryAt = 0)

    companion object {
        const val FIRST_RETRY_DELAY_MS = 60_000L
        const val MAX_RETRY_DELAY_MS = 60 * 60_000L
    }
}
