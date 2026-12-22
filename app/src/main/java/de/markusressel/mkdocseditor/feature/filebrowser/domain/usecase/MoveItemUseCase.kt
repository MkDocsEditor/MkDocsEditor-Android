package de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase

import androidx.annotation.StringRes
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.common.ui.userMessage
import com.github.kittinunf.fuel.core.FuelError
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWiki
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocsrestclient.BackendNotConfiguredException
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
    /** the wiki of the item, null without one */
    private val wiki: suspend () -> Wiki?,
) {
    /** One server and the local copies of its pages: an answer never re-keys the copies of another one */
    class Wiki(val client: IMkDocsRestClient, val documents: LocalDocumentStore) {
        constructor(wiki: BoundWiki) : this(wiki.client, wiki.documents)
    }

    @Inject
    constructor(wikis: BoundWikis) : this(wiki = { wikis.current()?.let { Wiki(it) } })

    /**
     * @param parentId the target section, null to rename in place
     * @param name the new name (documents without `.md`), null to keep it
     */
    suspend operator fun invoke(item: WikiItem, parentId: String?, name: String?, dryRun: Boolean): MoveOutcome {
        val target = wiki() ?: return failure(FuelError.wrap(BackendNotConfiguredException()))
        val request = MoveRequestModel(
            type = item.type,
            id = item.id,
            parent = parentId,
            name = name,
            dryRun = dryRun,
        )
        return target.client.move(request).fold(
            success = { result ->
                if (!result.dryRun) target.followWithLocalCopies(result)
                MoveOutcome.Done(result)
            },
            failure = { error -> failure(error) },
        )
    }

    /**
     * Renames with the PUT endpoints of older backends, which do not update the links to the item
     *
     * @return the failure, null if it worked
     */
    suspend fun renameWithoutPreview(item: WikiItem, name: String): MoveOutcome.Failed? {
        val client = (wiki() ?: return failure(FuelError.wrap(BackendNotConfiguredException()))).client
        val error = when (item) {
            is WikiItem.Document -> client.renameDocument(item.id, name).component2()
            is WikiItem.Section -> client.renameSection(item.id, name).component2()
            is WikiItem.Resource -> client.renameResource(item.id, name).component2()
        }
        return error?.let(::failure)
    }

    private suspend fun Wiki.followWithLocalCopies(result: MoveResultModel) = withContext(Dispatchers.IO) {
        result.moved.filter { it.type == ItemType.DOCUMENT && it.oldId != it.newId }.forEach {
            try {
                documents.move(it.oldId, it.newId)
            } catch (e: Exception) {
                // the copy stays under the old id; the redirect lookups find it later
                Timber.e(e, "Could not re-key the local copy of ${it.oldId}")
            }
        }
    }

    companion object {
        /** @param wiki the wiki of the item, for a screen that stays with its wiki when another one is selected */
        fun of(wiki: suspend () -> BoundWiki?) = MoveItemUseCase(wiki = { wiki()?.let { Wiki(it) } })

        /** the backend's error (status, `details.reason`, message) */
        fun failure(error: FuelError): MoveOutcome.Failed {
            val status = error.response.statusCode.takeIf { it > 0 }
            val body = ApiErrorModel.parse(error.response.data)
            val reason = body?.details?.reason?.takeIf { it.isNotEmpty() }
            return MoveOutcome.Failed(
                status = status,
                reason = when {
                    error.isUnsupportedEndpoint() -> MoveOutcome.Failed.UNSUPPORTED
                    // the backend tells a path a pending file holds from one an item takes
                    reason == MoveOutcome.Failed.EXISTS && body?.details?.reserved == true -> MoveOutcome.Failed.RESERVED
                    else -> reason
                },
                message = body?.message.orEmpty(),
                fallback = error.userMessage(),
                path = body?.details?.path?.takeIf { it.isNotEmpty() },
            )
        }
    }
}

/** the type of an item as the backend names it */
val WikiItem.type: String
    get() = when (this) {
        is WikiItem.Section -> ItemType.SECTION
        is WikiItem.Document -> ItemType.DOCUMENT
        is WikiItem.Resource -> ItemType.RESOURCE
    }
