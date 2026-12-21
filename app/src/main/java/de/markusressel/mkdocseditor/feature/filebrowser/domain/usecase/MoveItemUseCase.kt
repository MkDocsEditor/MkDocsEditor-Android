package de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase

import de.markusressel.mkdocsrestclient.reservation.ReservationState
import androidx.annotation.StringRes
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.common.ui.userMessage
import com.github.kittinunf.fuel.core.FuelError
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.reference.ApiErrorModel
import de.markusressel.mkdocsrestclient.reference.ItemType
import de.markusressel.mkdocsrestclient.reference.isUnsupportedEndpoint
import de.markusressel.mkdocsrestclient.reference.MoveRequestModel
import de.markusressel.mkdocsrestclient.reference.MoveResultModel
import de.markusressel.mkdocsrestclient.sync.automerge.LocalDocumentStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The result of a move or its preview
 */
sealed interface MoveOutcome {
    data class Done(val result: MoveResultModel) : MoveOutcome

    /**
     * @param reason `details.reason` of the backend: `exists`, `invalid-name`, `blacklisted`,
     * `into-itself`, `root`, `no-change`; [UNSUPPORTED] when the backend is too old for
     * `POST /move/`; [RESERVED] when a file on its way to the server takes the path; null for other errors
     */
    data class Failed(
        val status: Int?,
        val reason: String?,
        val message: String,
        /** shows when the backend sent no message */
        @param:StringRes val fallback: Int = R.string.unknown_error,
        /** `details.path` of the backend: the path that is taken */
        val path: String? = null,
    ) : MoveOutcome {
        companion object {
            const val EXISTS = "exists"
            const val UNSUPPORTED = "unsupported"
            const val FOLDERS_UNAVAILABLE = "folders-unavailable"
            /** an `exists` for a path a pending upload holds, see docs/offline-resources.md section 9 */
            const val RESERVED = "reserved"
        }
    }
}

/**
 * Moves or renames an item with `POST /move/`, which updates every reference to it, or
 * previews that (`dryRun`). After a real move, the local copies of moved documents follow
 * right away (docs/references.md section 7 of the backend).
 */
@Singleton
internal class MoveItemUseCase(
    private val restClient: IMkDocsRestClient,
    private val localDocumentStore: LocalDocumentStore,
    /** whether the wiki has an item at a path; null when that is not known */
    private val treeHas: suspend (path: String) -> Boolean? = { null },
) {
    @Inject
    constructor(restClient: IMkDocsRestClient, localDocumentStore: LocalDocumentStore, loadWikiTree: LoadWikiTreeUseCase) :
        this(restClient, localDocumentStore, { path -> loadWikiTree()?.let { it.itemAt(path) != null } })

    /**
     * @param parentId the target section, null to rename in place
     * @param name the new name (documents without `.md`), null to keep it
     */
    suspend operator fun invoke(item: WikiItem, parentId: String?, name: String?, dryRun: Boolean): MoveOutcome {
        val request = MoveRequestModel(
            type = item.type,
            id = item.id,
            parent = parentId,
            name = name,
            dryRun = dryRun,
        )
        return restClient.move(request).fold(
            success = { result ->
                if (!result.dryRun) followWithLocalCopies(result)
                MoveOutcome.Done(result)
            },
            failure = { error -> reservedOrTaken(failure(error)) },
        )
    }

    /**
     * The backend answers `exists` both for a path that is taken and for one a file on its way holds (or the folder
     * such a file needs). Its list of reservations tells them apart, so the user learns why the path is not free.
     */
    private suspend fun reservedOrTaken(failed: MoveOutcome.Failed): MoveOutcome.Failed {
        val path = failed.path?.takeIf { failed.reason == MoveOutcome.Failed.EXISTS } ?: return failed
        // the backend checks for an item on disk first: a folder that is there and holds a pending file is taken
        // TODO use `details.reserved` of the backend once B3 is deployed, and drop this guess and the request below
        if (treeHas(path) == true) return failed
        val reservations = restClient.listReservations().fold(
            success = { it },
            failure = { error ->
                Timber.w(error, "Could not read the reservations to explain a taken path")
                return failed
            },
        )
        val reserved = reservations.any { reservation ->
            val reservedPath = reservation.path
            reservation.state in PENDING_STATES && reservedPath != null &&
                (reservedPath == path || reservedPath.startsWith("$path/"))
        }
        return if (reserved) failed.copy(reason = MoveOutcome.Failed.RESERVED) else failed
    }

    /**
     * Renames with the PUT endpoints of older backends, which do not update the links to the item
     *
     * @return the failure, null if it worked
     */
    suspend fun renameWithoutPreview(item: WikiItem, name: String): MoveOutcome.Failed? {
        val error = when (item) {
            is WikiItem.Document -> restClient.renameDocument(item.id, name).component2()
            is WikiItem.Section -> restClient.renameSection(item.id, name).component2()
            is WikiItem.Resource -> restClient.renameResource(item.id, name).component2()
        }
        return error?.let(::failure)
    }

    private suspend fun followWithLocalCopies(result: MoveResultModel) = withContext(Dispatchers.IO) {
        result.moved.filter { it.type == ItemType.DOCUMENT && it.oldId != it.newId }.forEach {
            try {
                localDocumentStore.move(it.oldId, it.newId)
            } catch (e: Exception) {
                // the copy stays under the old id; the redirect lookups find it later
                Timber.e(e, "Could not re-key the local copy of ${it.oldId}")
            }
        }
    }

    companion object {
        /** the backend's error (status, `details.reason`, message) */
        fun failure(error: FuelError): MoveOutcome.Failed {
            val status = error.response.statusCode.takeIf { it > 0 }
            val body = ApiErrorModel.parse(error.response.data)
            return MoveOutcome.Failed(
                status = status,
                reason = if (error.isUnsupportedEndpoint()) MoveOutcome.Failed.UNSUPPORTED else body?.details?.reason?.takeIf { it.isNotEmpty() },
                message = body?.message.orEmpty(),
                fallback = error.userMessage(),
                path = body?.details?.path?.takeIf { it.isNotEmpty() },
            )
        }

        /** the states in which a reservation holds its path on the server */
        private val PENDING_STATES = setOf(ReservationState.REGISTERED, ReservationState.RECEIVING)
    }
}

/** the type of an item as the backend names it */
val WikiItem.type: String
    get() = when (this) {
        is WikiItem.Section -> ItemType.SECTION
        is WikiItem.Document -> ItemType.DOCUMENT
        is WikiItem.Resource -> ItemType.RESOURCE
    }
