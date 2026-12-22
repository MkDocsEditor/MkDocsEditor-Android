package de.markusressel.mkdocseditor.feature.uploads.domain

import com.github.ajalt.timberkt.Timber
import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.feature.uploads.data.KeptVersion
import de.markusressel.mkdocseditor.feature.uploads.data.SentItem
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPage
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.LinkingPage
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.data.withinLimit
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
        // reads the copies of pages, which can't be interrupted: so it goes on by itself when it takes too long
        val check = scope.async { hasStaged(target) }
        var started: Deferred<RegistrationOutcome>? = null
        val outcome = withTimeoutOrNull(timeoutMs) {
            if (!check.await()) return@withTimeoutOrNull RegistrationOutcome.Registered
            mutex.withLock { if (owner in openAfterFailure) null else start(target) }.also { started = it }?.await()
                // stays open after a failure
                ?: RegistrationOutcome.Registered
        }
        val registration = started
        if (registration == null) {
            if (outcome == null) Timber.w { "Connecting before the staged files were looked at: that takes too long" }
            return
        }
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

    private suspend fun hasStaged(target: UploadTarget) =
        withContext(io) { target.pages?.also { it.addMissingActors() }?.let { it.due().isNotEmpty() || it.dueSent().isNotEmpty() || it.needsRepair() } == true || dueOf(target).isNotEmpty() }

    /** files waiting for a registration; those the server answered with an error wait for their time */
    private fun dueOf(target: UploadTarget): List<StagedUpload> {
        val now = clock()
        return target.store.ofOwner(target.owner).filter { it.state == StagedState.Staged && it.isDue(now) && !target.waitsForPage(it) }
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
        // a file names the pages it is linked from, and lies in a folder: the server has to know both first
        val pages = target.pages?.let { registerPages(it, target) } ?: RegistrationOutcome.Registered
        if (pages !is RegistrationOutcome.Registered) return pages
        // files that are staged while this runs wait for the next registration
        val staged = withContext(io) { itemsOf(dueOf(target), target.pages) }
        val files = RegistrationBatches<StagedUpload>(
            send = target.api::registerReservations,
            device = device,
            apply = { upload, result -> target.applyResult(upload, result) },
            failed = { upload -> target.store.update(upload.reservationId) { if (it.revision != upload.revision) it else it.failed(clock()) } },
            refuse = { upload, error -> target.refuse(upload, error) },
            refusedCall = REFUSED_CALL,
        ).registerAll(staged.chunked(ReservationApi.MAX_ITEMS_PER_REGISTRATION))
        if (files !is RegistrationOutcome.Registered) return files
        return target.pages?.let { registerSent(it, target.api) } ?: RegistrationOutcome.Registered
    }

    /** the files with only the links of the actors who wrote one that is still there, see [LocalPages.LinkWriters] */
    private fun itemsOf(files: List<StagedUpload>, pages: LocalPages?): List<RegistrationEntry<StagedUpload>> {
        if (pages == null || files.isEmpty()) return files.map { RegistrationEntry(it, it.toItem()) }
        return pages.LinkWriters().use { writers ->
            files.map { file -> file.copy(documents = writers.only(file.documents)).let { RegistrationEntry(it, it.toItem()) } }
        }
    }

    /** what the server has, for links to it that belong to another actor now, see [LocalPages.onLineageChanged] */
    private suspend fun registerSent(pages: LocalPages, api: ReservationApi): RegistrationOutcome = withContext(io) {
        val due = pages.LinkWriters().use { writers ->
            pages.dueSent().mapNotNull { pages.prepareSent(it, writers) }.map { (item, model) -> RegistrationEntry(item, model) }
        }
        RegistrationBatches<SentItem>(
            send = api::registerReservations,
            device = device,
            // taken for a new one, the server would wait for its bytes and keep its name
            apply = { item, result -> if (!pages.applySent(item, result)) api.tryCancel(item.reservationId) },
            failed = pages::failedSent,
            refuse = { item, error ->
                Timber.e(error) { "The server refused the links to ${item.path}" }
                pages.dropSent(item)
            },
            refusedCall = REFUSED_CALL,
        ).registerAll(due.chunked(ReservationApi.MAX_ITEMS_PER_REGISTRATION))
    }

    /** the pages and folders created on this device, folders first; their text goes with the registration */
    private suspend fun registerPages(pages: LocalPages, target: UploadTarget): RegistrationOutcome = withContext(io) {
        pages.repair()
        // one at a time in memory: the states of a hundred pages can be large
        val prepared = mutableMapOf<String, StagedPage>()
        val writers = pages.LinkWriters()
        val batches = pages.due().asSequence()
            .mapNotNull { page -> pages.prepare(page, writers)?.let { RegistrationEntry(page, it) }?.also { prepared[page.id] = page } }
            .batched(ReservationApi.MAX_ITEMS_PER_REGISTRATION, MAX_BODY_BYTES) { it.item.documentState?.length ?: 0 }
        // what may be on the server, also when this ends before the answer
        val sent = mutableSetOf<String>()
        val registration = RegistrationBatches<StagedPage>(
            send = { request ->
                val new = request.items.map { it.reservationId } - sent
                sent += new
                // the user can type while this waits for the answer
                writers.clear()
                target.api.registerReservations(request).also { result ->
                    if (result.component2()?.provesNothingWasSent() == true) sent -= new.toSet()
                }
            },
            device = device,
            apply = { page, result -> pages.apply(page, result, writers) },
            failed = { pages.failed(it.id) },
            refuse = { page, error ->
                val body = ApiErrorModel.parse(error.response.data)
                val forbidden = error.response.statusCode == 403
                pages.reject(
                    page.id,
                    reason = body?.details?.reason ?: if (forbidden) ReservationReason.FORBIDDEN else REASON_REFUSED,
                    message = body?.message ?: error.message,
                )
            },
            // a reader can't create pages: that stays so until someone changes the account, and the user has to know
            refusedCall = REFUSED_CALL + 403,
        )
        try {
            registration.registerAll(batches.asIterable())
        } finally {
            writers.close()
            prepared.values.filter { it.id !in sent }.forEach(pages::notSent)
            if (pages.rereadsSoon()) scope.launch {
                delay(LocalPages.READ_AGAIN_MS)
                try {
                    registerNow(target)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // the next run reads the copy again
                    Timber.e(e) { "Could not register the page with the damaged copy again" }
                }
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
                // staged says that something changed since the server was asked
                val known = if (current.revision == sent.revision) current.copy(state = StagedState.Registered) else current
                if (!completion.complete(known.withReplaceOutcome(result), result.resource, justCreated = false)) {
                    store.update(sent.reservationId) { it.failed(clock()) }
                }
            }

            ReservationState.REGISTERED -> store.update(sent.reservationId) { current ->
                val placed = current.withReplaceOutcome(result)
                    .named(result.path, result.id, clock())
                // a change since the request (a new actor of a page) needs another registration
                if (current.revision != sent.revision) placed
                // each session with edits adds an actor: those without a link do not pile up
                else placed.recovered().copy(documents = sent.documents.withPagesOf(current.documents), state = StagedState.Registered, received = result.received ?: 0, reason = null, message = null)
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

    /**
     * @return these links, with the last one of each page that is only in [noted]: the link can be cut there now and pasted
     * again later, and only the new actors of noted pages are added
     */
    private fun List<LinkingPage>.withPagesOf(noted: List<LinkingPage>): List<LinkingPage> =
        this + noted.groupBy { it.id }.filterKeys { id -> none { it.id == id } }.values.map { it.last() }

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

        /** the server reads at most 16 MiB per call */
        private const val MAX_BODY_BYTES = 15 * 1024 * 1024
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

/** Lists of at most [maxItems] elements that are at most [maxSize] large together; a larger one gets a list of its own */
internal fun <T> Sequence<T>.batched(maxItems: Int, maxSize: Int, sizeOf: (T) -> Int): Sequence<List<T>> = sequence {
    var batch = mutableListOf<T>()
    var size = 0
    for (element in this@batched) {
        val elementSize = sizeOf(element)
        if (batch.isNotEmpty() && (batch.size == maxItems || size + elementSize > maxSize)) {
            yield(batch)
            batch = mutableListOf()
            size = 0
        }
        batch += element
        size += elementSize
    }
    if (batch.isNotEmpty()) yield(batch)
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
    documents = if (replace != null) null else documents.withinLimit().map {
        ReservationDocumentModel(id = it.id, actorId = it.actorId, path = it.path, destination = it.destination)
    },
)
