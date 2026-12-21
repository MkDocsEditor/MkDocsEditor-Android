package de.markusressel.mkdocseditor.feature.uploads.domain

import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUploadStore
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocsrestclient.reservation.ReservationApi
import de.markusressel.mkdocsrestclient.reservation.ReservationContentAnswer
import de.markusressel.mkdocsrestclient.reservation.ReservationReason

/**
 * Sends the bytes of the registered files of one server and account, in chunks that resume where the server is: one
 * file at a time, images first, then oldest first (section 10 of docs/offline-resources.md in the backend). Registers
 * the staged files through the gate first.
 *
 * A run stops after [maxRunMs], so it fits into the time Android gives a worker without a foreground service; the next
 * run goes on where this one stopped.
 */
internal class SendStagedFiles(
    private val store: StagedUploadStore,
    private val api: ReservationApi,
    private val registrations: PendingRegistrations,
    private val completion: UploadCompletion,
    private val clock: () -> Long = System::currentTimeMillis,
    private val chunkBytes: Long = CHUNK_BYTES,
    private val maxRunMs: Long = MAX_RUN_MS,
) {
    enum class Result { Finished, TryAgainLater, SignedOut }

    private enum class Sent { Done, Unreachable, SignedOut, OutOfTime }

    /**
     * @param onProgress the file that is sent, the bytes the server has of it, and its size
     */
    suspend operator fun invoke(
        owner: UploadOwner,
        onProgress: (upload: StagedUpload, doneBytes: Long, totalBytes: Long) -> Unit = { _, _, _ -> },
    ): Result {
        val deadline = clock() + maxRunMs
        // the server had no room for these at the last try; the answer to this registration says whether it has now
        store.ofOwner(owner).filter { it.retriesLater }.forEach { upload -> store.update(upload.reservationId) { it.restaged() } }
        // a page that got a new actor, or a reservation the server lost, needs another registration in between
        repeat(MAX_REGISTRATIONS_PER_RUN) {
            val attempted = mutableSetOf<String>()
            when (val registration = registrations.registerNow(owner)) {
                RegistrationOutcome.SignedOut -> return Result.SignedOut
                is RegistrationOutcome.Failed -> {
                    Timber.w(registration.error) { "Could not register the staged files" }
                    return Result.TryAgainLater
                }
                RegistrationOutcome.Registered -> Unit
            }
            while (true) {
                val next = store.ofOwner(owner)
                    .filter { it.state == StagedState.Registered && it.reservationId !in attempted }
                    .sortedWith(compareBy<StagedUpload> { !it.isImage }.thenBy { it.createdAt })
                    .firstOrNull() ?: break
                attempted += next.reservationId
                when (send(next, deadline, onProgress)) {
                    Sent.Done -> Unit
                    Sent.SignedOut -> return Result.SignedOut
                    // the next files would only wait for the same server
                    Sent.Unreachable, Sent.OutOfTime -> return Result.TryAgainLater
                }
            }
            val left = store.ofOwner(owner)
            if (left.none { it.state == StagedState.Staged }) {
                return if (left.any { it.retriesLater }) Result.TryAgainLater else Result.Finished
            }
        }
        return Result.TryAgainLater
    }

    private suspend fun send(
        upload: StagedUpload,
        deadline: Long,
        onProgress: (upload: StagedUpload, doneBytes: Long, totalBytes: Long) -> Unit,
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
            val length = minOf(chunkBytes, upload.size - offset)
            onProgress(upload, offset, upload.size)
            val answer = api.sendReservationContent(upload.reservationId, file, offset, length, upload.size) { done, _ ->
                onProgress(upload, offset + done, upload.size)
            }
            val result = answer.fold(success = { it }, failure = { error ->
                Timber.w(error) { "Could not send a chunk of ${upload.reservationId}" }
                return if (error.response.statusCode == 401) Sent.SignedOut else Sent.Unreachable
            })
            when (result) {
                is ReservationContentAnswer.Done -> {
                    completion.complete(store.get(upload.reservationId) ?: upload, result.resource)
                    return Sent.Done
                }

                is ReservationContentAnswer.Received -> {
                    // the last chunk is answered with the file; a server that waits for more is wrong about the size
                    if (result.received >= upload.size || result.received <= offset) {
                        Timber.e { "The server has ${result.received} of ${upload.size} bytes after a chunk up to ${offset + length}" }
                        return Sent.Unreachable
                    }
                    offset = result.received
                    wrongOffsets = 0
                    store.update(upload.reservationId) { it.copy(received = offset) }
                }

                is ReservationContentAnswer.WrongOffset -> {
                    if (++wrongOffsets > MAX_WRONG_OFFSETS) return Sent.Unreachable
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

    private fun reject(upload: StagedUpload, reason: String, message: String?) {
        store.update(upload.reservationId) { it.copy(state = StagedState.Rejected, reason = reason, message = message) }
    }

    private fun reasonOf(statusCode: Int) = when (statusCode) {
        403 -> ReservationReason.FORBIDDEN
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
