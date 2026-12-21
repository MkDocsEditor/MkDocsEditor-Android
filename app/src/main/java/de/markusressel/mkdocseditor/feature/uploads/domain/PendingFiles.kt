package de.markusressel.mkdocseditor.feature.uploads.domain

import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.AppScope
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.GetCurrentBackendConfigFlowUseCase
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.scan
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUploadStore
import de.markusressel.mkdocsrestclient.reservation.ReservationModel
import de.markusressel.mkdocsrestclient.reservation.ReservationState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** how a file on its way to the server stands, as every client shows it (section 11 of docs/offline-resources.md) */
enum class PendingState {
    /** registered, its bytes are on their way; for an own file also: not registered yet */
    Waiting,

    /** rejected, see [PendingFile.reason] */
    Failed,

    /** the uploader did not send it for too long, the server let it go */
    Expired,
}

/**
 * A file the tree does not have yet: one of this device, or one someone else registered
 *
 * @param path where it is going, relative to the docs folder
 * @param own staged on this device by the current account
 * @param uploader the display name of who uploads it, null for an own file or when the server does not say
 * @param device the device it comes from, as its uploader named it
 * @param received the bytes the server has
 * @param file the staged bytes of an own file
 * @param requestedPath where an own file was staged for, when the server put it at [path] instead
 * @param replaces the id of the file this own one is a new version of: it shows in the place of that file
 */
data class PendingFile(
    val reservationId: String,
    val path: String,
    val own: Boolean,
    val state: PendingState,
    val size: Long,
    val received: Long,
    val mimeType: String?,
    val uploader: String? = null,
    val device: String? = null,
    val reason: String? = null,
    val file: File? = null,
    val requestedPath: String? = null,
    val replaces: String? = null,
) {
    val name: String get() = path.substringAfterLast('/')

    /** how far the upload is, null before any byte arrived */
    val progress: Float? get() = if (received > 0 && size > 0) (received.toFloat() / size).coerceIn(0f, 1f) else null
}

/** an own staged file as every screen shows it */
internal fun StagedUpload.toPendingFile(bytes: File?) = PendingFile(
    reservationId = reservationId,
    path = finalPath ?: path,
    own = true,
    state = if (needsUser) PendingState.Failed else PendingState.Waiting,
    size = size,
    received = if (state == StagedState.Registered) received else 0,
    mimeType = mimeType,
    reason = reason.takeIf { needsUser },
    file = bytes,
    // at the path of a version kept next to another one, the pages show that other one
    requestedPath = path.takeIf { finalPath != null && finalPath != path && (replace == null || recreated) },
    replaces = replace?.id?.takeIf { replacesInPlace },
)

/**
 * A registration in the server's list as other clients show it; null for one that is finished (`done`, `cancelled`) or
 * is no file
 */
internal fun ReservationModel.toPendingFile(): PendingFile? {
    if (type != null && type != "resource") return null
    val state = when (state) {
        ReservationState.REGISTERED, ReservationState.RECEIVING -> PendingState.Waiting
        ReservationState.REJECTED -> PendingState.Failed
        ReservationState.EXPIRED -> PendingState.Expired
        else -> return null
    }
    return PendingFile(
        reservationId = reservationId,
        path = path ?: return null,
        own = false,
        state = state,
        size = size ?: 0,
        received = received ?: 0,
        mimeType = mimeType,
        uploader = uploader?.displayName?.takeIf { it.isNotBlank() },
        device = device?.takeIf { it.isNotBlank() },
        reason = reason,
    )
}

/**
 * The files on their way to the selected server: the own staged ones and those others registered. The server's list
 * is read again on connect, on `reservations-changed` and on `tree-changed` (section 11), while someone watches. It
 * belongs to one server and account: another one starts without it, and a failed read keeps the last list only for
 * the same one.
 */
@Singleton
internal class PendingFiles(
    own: Flow<List<StagedUpload>>,
    bytesOf: (StagedUpload) -> File,
    /** the selected server and account */
    owners: Flow<UploadOwner?>,
    /** a new list from the server is due */
    refreshes: Flow<Unit>,
    read: suspend () -> ReservationsRead,
    scope: CoroutineScope,
) {
    @Inject
    constructor(
        ownFiles: OwnStagedFiles,
        store: StagedUploadStore,
        reservations: ServerReservations,
        owners: UploadOwners,
        selectedBackend: GetCurrentBackendConfigFlowUseCase,
        authRepository: AuthRepository,
        @AppScope scope: CoroutineScope,
    ) : this(
        own = ownFiles.files,
        bytesOf = store::bytesOf,
        owners = merge(flow { emitAll(selectedBackend()) }.map { }, authRepository.sessionChanges.map { })
            .onStart { emit(Unit) }
            .map { owners.current()?.owner },
        refreshes = reservations.changes,
        read = reservations::read,
        scope = scope,
    )

    /** the last list and whom it was read for: a screen that comes back starts with it, the placeholders don't flicker */
    @Volatile
    private var lastListed: Pair<UploadOwner?, List<ReservationModel>>? = null

    /** the registrations of the server, for the selected server and account only */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val reservations: Flow<List<ReservationModel>> = owners.distinctUntilChanged().flatMapLatest { owner ->
        val seed = lastListed?.takeIf { (listedFor) -> listedFor == owner }?.second.orEmpty()
        refreshes
            .onStart { emit(Unit) }
            .conflate()
            .map { read() }
            // a list read while the selection changed belongs to the other one
            .filter { it.owner == owner }
            .scan(seed) { last, read ->
                read.result.fold(
                    success = { it },
                    failure = { error ->
                        Timber.w(error) { "Could not read the files others upload" }
                        last
                    },
                )
            }
            .onEach { lastListed = owner to it }
    }

    /** own files first, then those of others; an own file the server lists too is shown once, as the own one */
    val files: StateFlow<List<PendingFile>> = combine(own, reservations) { staged, listed ->
        val ownIds = staged.mapTo(HashSet()) { it.reservationId }
        staged.map { it.toPendingFile(bytesOf(it)) } +
            listed.filter { it.reservationId !in ownIds }.mapNotNull { it.toPendingFile() }
    }.stateIn(scope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
