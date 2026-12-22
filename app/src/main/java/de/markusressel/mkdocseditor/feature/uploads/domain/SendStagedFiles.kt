package de.markusressel.mkdocseditor.feature.uploads.domain

import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocsrestclient.reservation.ReservationContentAnswer
import de.markusressel.mkdocsrestclient.reservation.ReservationReason
import java.util.UUID

/**
 * Sends the bytes of the registered files of one server and account, in chunks that resume where the server is: one
 * file at a time, images first, then oldest first (section 10 of docs/offline-resources.md in the backend). Registers
 * the staged files through the gate first.
 *
 * A run stops after [maxRunMs], so it fits into the time Android gives a worker without a foreground service; the next
 * run goes on where this one stopped.
 */
internal class SendStagedFiles(
    private val registrations: PendingRegistrations,
    private val clock: () -> Long = System::currentTimeMillis,
    private val chunkBytes: Long = CHUNK_BYTES,
    private val maxRunMs: Long = MAX_RUN_MS,
    private val newReservationId: () -> String = { UUID.randomUUID().toString() },
) {
    enum class Result {
        Finished,

        /** files wait for the server; WorkManager tries again with its growing delay */
        TryAgainLater,

        SignedOut,

        /**
         * the run ran out of time while files went to the server, or another wiki was selected, whose files should not
         * wait for the rest: the next one starts right away
         */
        GoOn,
    }

    private enum class Sent {
        /** sent, rejected for good, or registers again */
        Done,

        /** the server answered with an error for this file: it waits behind the others, the next file goes */
        Failed,

        /** no answer: the next files would wait for the same server */
        Unreachable,

        /** the server does not let this account send right now (`403`): no file is rejected for it */
        Paused,

        SignedOut,
        OutOfTime,

        /** another wiki was selected: the server goes on from the same byte once this one is selected again */
        Deselected,
    }

    /**
     * @param target the staged files of one server and account, the run stays with them
     * @param onProgress the file that is sent, the bytes the server has of it, and its size
     */
    suspend operator fun invoke(
        target: UploadTarget,
        onProgress: (upload: StagedUpload, doneBytes: Long, totalBytes: Long) -> Unit = { _, _, _ -> },
    ): Result = target.run(onProgress)

    private suspend fun UploadTarget.run(onProgress: (upload: StagedUpload, doneBytes: Long, totalBytes: Long) -> Unit): Result {
        val deadline = clock() + maxRunMs
        var progressed = false
        val onSent = { progressed = true }
        // the server had no room for these at the last try; the answer to this registration says whether it has now
        store.ofOwner(owner).filter { it.retriesLater }.forEach { upload -> store.update(upload.reservationId) { it.restaged() } }
        // a page that got a new actor, or a reservation the server lost, needs another registration in between
        repeat(MAX_REGISTRATIONS_PER_RUN) {
            val attempted = mutableSetOf<String>()
            // the files this registration is for: once it went through, the server took them from this account
            val staged = store.ofOwner(owner).filter { it.state == StagedState.Staged }.mapTo(HashSet()) { it.reservationId }
            val registration = registrations.registerNow(this)
            when (registration) {
                RegistrationOutcome.SignedOut -> return Result.SignedOut
                is RegistrationOutcome.Failed -> {
                    Timber.w(registration.error) { "Could not register the staged files" }
                    // without an answer the registered files would only wait for the same server; with one, a file
                    // that makes the registration fail must not keep the registered ones from going
                    if (!registration.answered) return Result.TryAgainLater
                }
                RegistrationOutcome.Registered -> Unit
            }
            while (true) {
                val now = clock()
                val next = store.ofOwner(owner)
                    .filter { it.state == StagedState.Registered && it.reservationId !in attempted && it.isDue(now) }
                    // a file the server answered with an error goes behind the others
                    .sortedWith(compareBy<StagedUpload> { it.failures }.thenBy { !it.isImage }.thenBy { it.createdAt })
                    .firstOrNull() ?: break
                attempted += next.reservationId
                val registeredNow = registration is RegistrationOutcome.Registered && next.reservationId in staged
                when (send(next, deadline, registeredNow, onProgress, onSent)) {
                    Sent.Done, Sent.Failed -> Unit
                    Sent.SignedOut -> return Result.SignedOut
                    Sent.Unreachable, Sent.Paused -> return Result.TryAgainLater
                    Sent.Deselected -> return Result.GoOn
                    Sent.OutOfTime -> return if (progressed) Result.GoOn else Result.TryAgainLater
                }
            }
            if (registration is RegistrationOutcome.Failed) return Result.TryAgainLater
            val left = store.ofOwner(owner)
            val now = clock()
            val registered = left.none { it.state == StagedState.Staged && it.isDue(now) && !waitsForPage(it) } &&
                pages?.due().orEmpty().isEmpty() &&
                // the links of other pages to a file that is done only now
                pages?.dueSent().orEmpty().isEmpty()
            if (registered) {
                // files that failed or wait for their time, and those the server had no room for, come at the next try.
                // One that waits for a refused page only goes on once the user does something about that page
                val waiting = left.any { it.waitsForServer && !waitsForPage(it) } || pages?.hasWaiting() == true
                return if (waiting) Result.TryAgainLater else Result.Finished
            }
        }
        return Result.TryAgainLater
    }

    /**
     * @param registeredNow the server registered [upload] for this account in this run: it may write, so a `403` is
     * about the file
     */
    private suspend fun UploadTarget.send(
        upload: StagedUpload,
        deadline: Long,
        registeredNow: Boolean,
        onProgress: (upload: StagedUpload, doneBytes: Long, totalBytes: Long) -> Unit,
        onSent: () -> Unit,
    ): Sent {
        val file = store.bytesOf(upload)
        if (!file.isFile || file.length() != upload.size) {
            // should not happen: the bytes stay as long as a file needs them
            Timber.e { "The staged bytes of ${upload.reservationId} are missing" }
            reject(upload, REASON_MISSING, null)
            return Sent.Done
        }
        var offset = upload.received.coerceIn(0, upload.size)
        var wrongOffsets = 0
        while (true) {
            if (clock() >= deadline) return Sent.OutOfTime
            if (!isSelected()) return Sent.Deselected
            // cancelled or discarded while a chunk was on its way: its bytes may be gone, and the server must not get
            // the rest of it. Staged again meanwhile, maybe with other bytes under the same id: it registers first
            val current = store.get(upload.reservationId)
            if (current == null || current.sha256 != upload.sha256 || current.state != StagedState.Registered) return Sent.Done
            // the server has all bytes but did not finish the file (a completion that failed): it finishes it with any
            // chunk, and a chunk needs at least one byte
            if (offset >= upload.size) offset = upload.size - 1
            val length = minOf(chunkBytes, upload.size - offset)
            onProgress(upload, offset, upload.size)
            val answer = api.sendReservationContent(upload.reservationId, file, offset, length, upload.size) { done, _ ->
                onProgress(upload, offset + done, upload.size)
            }
            val result = answer.fold(success = { it }, failure = { error ->
                val status = error.response.statusCode
                Timber.w(error) { "Could not send a chunk of ${upload.reservationId}: $status" }
                return when {
                    status == 401 -> Sent.SignedOut
                    // no answer, or one about the server: the next files would only meet the same
                    status <= 0 || status in PendingRegistrations.SERVER_UNAVAILABLE -> Sent.Unreachable
                    // a problem of the server with this file, or a busy server
                    else -> failed(upload)
                }
            })
            when (result) {
                is ReservationContentAnswer.Done -> {
                    onSent()
                    val current = store.get(upload.reservationId)
                    // staged again with other bytes meanwhile: those still have to go, the answer is about the old ones
                    if (current != null && current.sha256 != upload.sha256) {
                        Timber.w { "${upload.reservationId} is done with bytes it no longer has" }
                        return Sent.Done
                    }
                    // the server has the bytes: the next try's chunk is answered with the file again
                    return if (completion.complete(current ?: upload, result.resource, result.created)) Sent.Done else failed(upload)
                }

                is ReservationContentAnswer.Received -> {
                    // the last chunk is answered with the file; a server that waits for more is wrong about the size
                    if (result.received >= upload.size || result.received <= offset) {
                        Timber.e { "The server has ${result.received} of ${upload.size} bytes after a chunk up to ${offset + length}" }
                        return failed(upload)
                    }
                    onSent()
                    offset = result.received
                    wrongOffsets = 0
                    store.update(upload.reservationId) { it.recovered().copy(received = offset) }
                }

                is ReservationContentAnswer.WrongOffset -> {
                    if (++wrongOffsets > MAX_WRONG_OFFSETS) return failed(upload)
                    offset = result.received.coerceIn(0, upload.size)
                    store.update(upload.reservationId) { it.copy(received = offset) }
                }

                ReservationContentAnswer.HashMismatch -> {
                    val mismatches = (store.get(upload.reservationId)?.hashMismatches ?: upload.hashMismatches) + 1
                    if (mismatches > MAX_HASH_RETRIES) {
                        reject(upload, ReservationReason.HASH_MISMATCH, null)
                        return Sent.Done
                    }
                    // the server dropped what it had
                    offset = 0
                    store.update(upload.reservationId) { it.copy(received = 0, hashMismatches = mismatches) }
                }

                is ReservationContentAnswer.Refused -> {
                    Timber.w { "The server refused ${upload.reservationId}: ${result.statusCode} ${result.code} ${result.reason}" }
                    when {
                        // the reservation belongs to another account (registered before a sign-in, or by an account
                        // of the same name that was deleted): it registers again under a new id
                        result.statusCode == 403 && result.reason == ReservationReason.FOREIGN_RESERVATION ->
                            store.update(upload.reservationId) { it.withNewReservation(newReservationId()) }
                        // the account just registered this file, so it may write: the refusal is about the file
                        result.statusCode == 403 && registeredNow -> return failed(upload)
                        // like a registration: the account is a reader now, or the token may only read. That is about
                        // the account, not the file, and may change again
                        result.statusCode == 403 -> return Sent.Paused
                        // the server does not know the reservation (never registered, or long gone), or it was
                        // rejected, expired or changed: register it again with the same id, the server decides the path
                        // anew and its answer says where it stands
                        result.statusCode == 404 || (result.statusCode == 409 && result.reason in REGISTER_AGAIN) ->
                            store.update(upload.reservationId) { it.restaged() }
                        else -> reject(upload, result.reason ?: reasonOf(result.statusCode), result.message)
                    }
                    return Sent.Done
                }
            }
        }
    }

    /** the server answered with an error for this file: it waits, the other files go first */
    private fun UploadTarget.failed(upload: StagedUpload): Sent {
        store.update(upload.reservationId) { it.failed(clock()) }
        return Sent.Failed
    }

    private fun UploadTarget.reject(upload: StagedUpload, reason: String, message: String?) {
        store.update(upload.reservationId) { it.copy(state = StagedState.Rejected, reason = reason, message = message) }
    }

    private fun reasonOf(statusCode: Int) = when (statusCode) {
        413 -> ReservationReason.TOO_LARGE
        else -> PendingRegistrations.REASON_REFUSED
    }

    companion object {
        /** the server reads at most 8 MiB per request */
        const val CHUNK_BYTES = 4L * 1024 * 1024

        /** Android stops a worker after 10 minutes */
        const val MAX_RUN_MS = 8 * 60_000L

        /** a file whose whole bytes did not match is sent again from the start this often */
        const val MAX_HASH_RETRIES = 3

        /** set by this client: the staged bytes are gone */
        const val REASON_MISSING = "missing"

        private const val MAX_WRONG_OFFSETS = 3

        /** `409` reasons that register again; the others (`parent-is-file`, `blocked`, `invalid-name`) need the user */
        private val REGISTER_AGAIN = setOf(ReservationReason.STATE, ReservationReason.CHANGED, ReservationReason.SIZE)
        private const val MAX_REGISTRATIONS_PER_RUN = 3
    }
}
