package de.markusressel.mkdocseditor.feature.uploads.domain

import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.AppScope
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.ServerEvents
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUploadStore
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.reservation.ReservationModel
import de.markusressel.mkdocsrestclient.reservation.ReservationState
import de.markusressel.mkdocsrestclient.sync.events.ServerEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.mapNotNull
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
 * is read again on connect, on `reservations-changed` and on `tree-changed` (section 11), while someone watches.
 */
@Singleton
internal class PendingFiles(
    own: Flow<List<StagedUpload>>,
    bytesOf: (StagedUpload) -> File,
    /** a new list from the server is due */
    refreshes: Flow<Unit>,
    listReservations: suspend () -> List<ReservationModel>?,
    scope: CoroutineScope,
) {
    @Inject
    constructor(
        ownFiles: OwnStagedFiles,
        store: StagedUploadStore,
        serverEvents: ServerEvents,
        restClient: IMkDocsRestClient,
        @AppScope scope: CoroutineScope,
    ) : this(
        own = ownFiles.files,
        bytesOf = store::bytesOf,
        refreshes = serverEvents.resyncOn(ServerEvent.ReservationsChanged::class, ServerEvent.TreeChanged::class),
        listReservations = {
            restClient.listReservations().fold(
                success = { it },
                failure = { error ->
                    Timber.w(error) { "Could not read the files others upload" }
                    null
                },
            )
        },
        scope = scope,
    )

    /** the registrations of the server, the last list that could be read */
    private val reservations: StateFlow<List<ReservationModel>> = refreshes
        .onStart { emit(Unit) }
        .conflate()
        .mapNotNull { listReservations() }
        .stateIn(scope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())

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
