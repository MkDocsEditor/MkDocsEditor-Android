package de.markusressel.mkdocseditor.feature.uploads.domain

import com.github.ajalt.timberkt.Timber
import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.feature.uploads.data.KeptVersion
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocsrestclient.reference.ApiErrorModel
import de.markusressel.mkdocsrestclient.reservation.ReservationApi
import de.markusressel.mkdocsrestclient.reservation.ReservationBaseModel
import de.markusressel.mkdocsrestclient.reservation.ReservationDocumentModel
import de.markusressel.mkdocsrestclient.reservation.ReservationItemModel
import de.markusressel.mkdocsrestclient.reservation.ReservationReason
import de.markusressel.mkdocsrestclient.reservation.ReservationRequestModel
import de.markusressel.mkdocsrestclient.reservation.ReservationResultModel
import de.markusressel.mkdocsrestclient.reservation.ReservationState
import de.markusressel.mkdocsrestclient.resource.ResourceModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** how a registration ended */
internal sealed interface RegistrationOutcome {
    /** every file that waited for it got an answer (registered, done or rejected) */
    data object Registered : RegistrationOutcome

    /** the server refused the session; nothing is sent until the next sign-in */
    data object SignedOut : RegistrationOutcome

    /**
     * no answer, or an error a later try can get past
     *
     * @param answered the server answered (with an error): it can be reached, so files registered before can be sent
     */
    data class Failed(val error: Throwable, val answered: Boolean = false) : RegistrationOutcome
}

/** what happens to a file the server has: its bytes go into the caches under the final id, then it is dropped */
internal fun interface UploadCompletion {
    /**
     * @param justCreated the server created [resource] with these bytes right now; otherwise it was there before, and may
     * be another version by now
     * @return false when it could not be finished now: the file stays, and is completed at a later try
     */
    suspend fun complete(upload: StagedUpload, resource: ResourceModel?, justCreated: Boolean): Boolean
}

/**
 * The gate of section 10 in docs/offline-resources.md (backend): registers the staged files of a server and account
 * with one `POST /reservations/`, before any document websocket connects. Whoever comes first runs it (a document
 * session, the text upload, the file upload); the others wait for the same result.
 *
 * It opens at once when nothing is staged, which is the normal case. Otherwise it opens after the answer, after
 * [timeoutMs] or after an error. After a failure or a timeout it stays open until the next successful registration,
 * a network or session change, or new staging ([reset]), so text sync never depends on files. The registration
 * itself goes on after a timeout, and its answer is applied when it comes. It stays with its server and account, also
 * when the user selects another wiki meanwhile, see [BoundWiki].
 */
internal class PendingRegistrations(
    /** the staged files of a server and account, null when it is not the selected one */
    private val targetOf: suspend (UploadOwner) -> UploadTarget?,
    private val scope: CoroutineScope,
    /** sent with each registration, shown to others while the files are on their way */
    private val device: () -> String?,
    private val timeoutMs: Long = GATE_TIMEOUT_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    /** reads the database, never on the main thread a document session connects from */
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutex = Mutex()
    private val running = mutableMapOf<UploadOwner, Deferred<RegistrationOutcome>>()

    /** owners whose gate stays open after a failure, see [reset] */
    private val openAfterFailure = mutableSetOf<UploadOwner>()

    /** Waits until the staged files of [owner] are registered, at most [timeoutMs]; opens at once with none */
    suspend fun awaitRegistered(owner: UploadOwner) {
        val target = targetOf(owner) ?: return
        if (!hasStaged(target)) return
        val registration = mutex.withLock {
            if (owner in openAfterFailure) return
            start(target)
        }
        val outcome = withTimeoutOrNull(timeoutMs) { registration.await() }
        if (outcome !is RegistrationOutcome.Registered) {
            Timber.w { "Connecting without the registration of the staged files: ${outcome ?: "no answer in time"}" }
            mutex.withLock {
                // an answer that came after the timeout opened the gate the regular way
                if (!registration.isCompleted || registration.await() !is RegistrationOutcome.Registered) openAfterFailure += owner
            }
        }
    }

    /** Registers the staged files of [target] and waits for the answer, however long it takes (the file upload) */
    suspend fun registerNow(target: UploadTarget): RegistrationOutcome {
        if (!hasStaged(target)) return RegistrationOutcome.Registered
        return mutex.withLock { start(target) }.await()
    }

    /** A network or session change, or new staging: the gate waits for the next registration again */
    suspend fun reset() {
        mutex.withLock { openAfterFailure.clear() }
    }

    private suspend fun hasStaged(target: UploadTarget) = withContext(io) { dueOf(target).isNotEmpty() }

    /** files waiting for a registration; those the server answered with an error wait for their time */
    private fun dueOf(target: UploadTarget): List<StagedUpload> {
        val now = clock()
        return target.store.ofOwner(target.owner).filter { it.state == StagedState.Staged && it.isDue(now) }
    }

    /** call with [mutex] held: joins a registration that runs, or starts one */
    private fun start(target: UploadTarget): Deferred<RegistrationOutcome> {
        val owner = target.owner
        return running[owner]?.takeIf { it.isActive } ?: scope.async {
            val outcome = try {
                register(target)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e) { "The registration of the staged files failed" }
                RegistrationOutcome.Failed(e, answered = false)
            }
            if (outcome is RegistrationOutcome.Registered) mutex.withLock { openAfterFailure -= owner }
            outcome
        }.also { running[owner] = it }
    }

    private suspend fun register(target: UploadTarget): RegistrationOutcome {
        // files that are staged while this runs wait for the next registration
        val staged = withContext(io) { dueOf(target) }
        for (batch in staged.chunked(ReservationApi.MAX_ITEMS_PER_REGISTRATION)) {
            val outcome = target.registerBatch(batch)
            if (outcome !is RegistrationOutcome.Registered) return outcome
        }
        return RegistrationOutcome.Registered
    }

    private suspend fun UploadTarget.registerBatch(batch: List<StagedUpload>): RegistrationOutcome {
        when (val answer = send(batch)) {
            is Result.Success -> apply(batch, answer.value)
            is Result.Failure -> {
                val status = answer.error.response.statusCode
                if (status == 401) return RegistrationOutcome.SignedOut
                if (status >= 500 && status !in SERVER_UNAVAILABLE) {
                    // an error of the server with these files: one of them may cause it, so it must not keep the others
                    // from the server. Halves until a single file is left, which waits like after any other error
                    Timber.e(answer.error) { "The server failed the registration of ${batch.size} files: $status" }
                    if (batch.size == 1) {
                        val failed = batch.single()
                        store.update(failed.reservationId) { if (it.revision != failed.revision) it else it.failed(clock()) }
                    } else {
                        batch.chunked((batch.size + 1) / 2).forEach { half ->
                            val outcome = registerBatch(half)
                            if (outcome !is RegistrationOutcome.Registered) return outcome
                        }
                    }
                    return RegistrationOutcome.Registered
                }
                if (status !in REFUSED_CALL) {
                    // without an answer, or with a server that is down or busy: nothing is about a single file
                    return RegistrationOutcome.Failed(answer.error, answered = status > 0 && status !in SERVER_UNAVAILABLE)
                }
                // a malformed item or a body above the limit refuses the whole call: registered one by one, a bad
                // file only rejects itself and never keeps the others from the server
                Timber.e(answer.error) { "The server refused a registration of ${batch.size} files" }
                if (batch.size == 1) {
                    refuse(batch.single(), answer.error)
                } else {
                    batch.forEach { upload ->
                        val outcome = registerBatch(listOf(upload))
                        if (outcome !is RegistrationOutcome.Registered) return outcome
                    }
                }
            }
        }
        return RegistrationOutcome.Registered
    }

    private suspend fun UploadTarget.send(batch: List<StagedUpload>): Result<List<ReservationResultModel>, FuelError> =
        api.registerReservations(ReservationRequestModel(device(), batch.map { it.toItem() })).fold(
            success = { Result.success(it.results) },
            failure = { Result.error(it) },
        )

    /** the results are in the order of the items: one about a malformed item may not even carry its reservation id */
    private suspend fun UploadTarget.apply(batch: List<StagedUpload>, results: List<ReservationResultModel>) {
        if (results.size != batch.size) Timber.w { "${batch.size} files registered, ${results.size} results" }
        batch.zip(results).forEach { (upload, result) ->
            if (result.reservationId != upload.reservationId) {
                Timber.w { "The result for ${upload.reservationId} names ${result.reservationId}" }
            }
            applyResult(upload, result)
        }
        // a file without a result would be registered again at every connect: it waits like after an error
        batch.drop(results.size).forEach { missing ->
            Timber.e { "The server gave no result for ${missing.reservationId}" }
            store.update(missing.reservationId) { current ->
                if (current.revision != missing.revision) current else current.failed(clock())
            }
        }
    }

    private suspend fun UploadTarget.applyResult(sent: StagedUpload, result: ReservationResultModel) {
        when (result.state) {
            // the server has the file with this sha256: it never has to be sent
            ReservationState.DONE -> {
                val current = store.get(sent.reservationId) ?: return
                // staged again with other bytes meanwhile: this answer is about the old ones
                if (current.sha256 != sent.sha256) {
                    Timber.w { "${sent.reservationId} is done with bytes it no longer has" }
                    return
                }
                if (!completion.complete(current.withReplaceOutcome(result), result.resource, justCreated = false)) {
                    store.update(sent.reservationId) { it.failed(clock()) }
                }
            }

            ReservationState.REGISTERED -> store.update(sent.reservationId) { current ->
                val placed = current.withReplaceOutcome(result)
                    .copy(finalPath = result.path ?: current.finalPath, finalId = result.id ?: current.finalId)
                // a change since the request (a new actor of a page) needs another registration
                if (current.revision != sent.revision) placed
                else placed.recovered().copy(state = StagedState.Registered, received = result.received ?: 0, reason = null, message = null)
            }

            ReservationState.REJECTED -> store.update(sent.reservationId) { current ->
                when {
                    current.revision != sent.revision -> current
                    // it registers again with the page
                    result.reason == ReservationReason.PAGE_REJECTED -> current
                    // the server could not read or save a file and stored nothing: it registers again later
                    result.reason == ReservationReason.INTERNAL -> {
                        Timber.w { "The server could not register ${sent.reservationId}: ${result.message}" }
                        current.failed(clock())
                    }
                    // a bug of this app: the same item would get the same answer again
                    result.reason == ReservationReason.INVALID -> {
                        Timber.e { "The server found ${sent.reservationId} malformed, field ${result.field}: ${result.message}" }
                        // the field is what the user can report, see rejectionText; the server's text is in the log
                        current.copy(state = StagedState.Rejected, reason = result.reason, message = result.field)
                    }
                    else -> current.copy(state = StagedState.Rejected, reason = result.reason, message = result.message)
                }
            }

            else -> Timber.w { "Unknown state of a registered file: ${result.state}" }
        }
    }

    /** the server refused the registration of this one file; it stays until the user acts */
    private fun UploadTarget.refuse(upload: StagedUpload, error: FuelError) {
        val body = ApiErrorModel.parse(error.response.data)
        store.update(upload.reservationId) { current ->
            if (current.revision != upload.revision) current
            else current.copy(
                state = StagedState.Rejected,
                reason = body?.details?.reason ?: REASON_REFUSED,
                message = body?.message ?: error.message,
            )
        }
    }

    companion object {
        /**
         * answers about the server, not about a file (a restart, a proxy without its backend, too many requests): like
         * no answer, they end a run and cost no file a failure
         */
        val SERVER_UNAVAILABLE = setOf(408, 429, 502, 503, 504)

        /** the gate opens after this long without an answer */
        const val GATE_TIMEOUT_MS = 10_000L

        /** set by this client: the server refused the registration of a single file as a whole (`400` or `413`) */
        const val REASON_REFUSED = "refused"

        /**
         * a malformed request (400) or a body above the limit (413) refuses the whole call, nothing was changed. Every
         * problem of a single file (`foreign-reservation`, `changed`, `quota`, ...) is a `rejected` result, and `403`
         * is about the account (a reader, a read-only token): a failure to try again later, no file is rejected.
         */
        private val REFUSED_CALL = setOf(400, 413)
    }
}

/** what the server did with a replace instead of replacing the file, see [StagedUpload.keptBoth] */
internal fun StagedUpload.withReplaceOutcome(result: ReservationResultModel): StagedUpload {
    if (replace == null) return this
    val kept = result.keptBoth?.let {
        KeptVersion(it.id, it.path, it.sha256, it.size, it.modtime.time, it.changedBy?.let { author -> author.displayName ?: author.name })
    }
    return copy(keptBoth = kept, recreated = result.recreated)
}

internal fun StagedUpload.toItem() = ReservationItemModel(
    reservationId = reservationId,
    type = ReservationItemModel.TYPE_RESOURCE,
    path = path,
    sha256 = sha256,
    size = size,
    mimeType = mimeType,
    mode = if (replace != null) ReservationItemModel.MODE_REPLACE else ReservationItemModel.MODE_CREATE,
    base = replace?.let { ReservationBaseModel(it.baseSha256) },
    // a replace takes no pages: the links stay as they are
    documents = if (replace != null) null else documents.map {
        ReservationDocumentModel(id = it.id, epoch = it.epoch, actorId = it.actorId, path = it.path, destination = it.destination)
    },
)
