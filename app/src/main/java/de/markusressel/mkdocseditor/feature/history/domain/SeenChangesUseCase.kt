package de.markusressel.mkdocseditor.feature.history.domain

import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.auth.api.ServerFeature
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.BackendConfig
import de.markusressel.mkdocseditor.feature.common.data.ServerFeatures
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWiki
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.history.ChangeAuthorModel
import de.markusressel.mkdocsrestclient.history.DocumentChangesModel
import de.markusressel.mkdocsrestclient.reference.isUnsupportedEndpoint
import timber.log.Timber
import javax.inject.Inject

/**
 * What changed in a page since the account last looked at it (`GET /document/{id}/changes/`), and marking it as seen.
 * The server keeps the mark, so all devices and the web client agree. A server without `changes` is not asked.
 */
internal class SeenChangesUseCase @Inject constructor(
    private val features: ServerFeatures,
) {
    /**
     * The server and account a page is open in: only they are asked and told, also after another wiki was selected,
     * where the same id is another page
     */
    class Reader(val client: IMkDocsRestClient, val backend: BackendConfig, val username: String?) {
        constructor(wiki: BoundWiki) : this(wiki.client, wiki.backend, wiki.owner.account.takeIf { it.isNotEmpty() })
    }

    /**
     * The changes to tell about when the page opens. The page counts as seen as soon as they are shown, with the token
     * of this answer, so an edit that arrives while reading stays news.
     *
     * @return the changes with only the authors that are news, null if there is nothing to tell: the page was never
     * seen, nothing changed, only the account itself changed it, or the server can't say
     */
    suspend fun open(reader: Reader, documentId: String): DocumentChangesModel? {
        if (!features.has(ServerFeature.CHANGES, reader.backend)) return null
        val changes = reader.changes(documentId) ?: return null
        reader.markSeen(documentId, changes.seenToken)
        if (changes.since == null || changes.hunks.isEmpty()) return null
        val own = reader.username
        val others = changes.authors.filter { it.isNewsFor(own) }
        return if (others.isEmpty()) null else changes.copy(authors = others)
    }

    /** The page as it is now counts as seen, when the account leaves it: its own edits are no news later. */
    suspend fun leave(reader: Reader, documentId: String) {
        if (!features.has(ServerFeature.CHANGES, reader.backend)) return
        reader.changes(documentId)?.let { reader.markSeen(documentId, it.seenToken) }
    }

    private suspend fun Reader.changes(documentId: String): DocumentChangesModel? =
        when (val result = client.getDocumentChanges(documentId)) {
            is Result.Success -> result.value
            is Result.Failure -> {
                if (!result.error.isUnsupportedEndpoint()) Timber.w(result.error, "changes of %s", documentId)
                null
            }
        }

    /** a token the document lost in the meantime (409) needs no retry: the next visit asks again */
    private suspend fun Reader.markSeen(documentId: String, seenToken: String) {
        val result = client.putDocumentSeen(documentId, seenToken)
        if (result is Result.Failure && !result.error.isUnsupportedEndpoint()) {
            Timber.w(result.error, "seen of %s", documentId)
        }
    }
}

/** someone else changed the page, or an agent of the account itself did */
internal fun ChangeAuthorModel.isNewsFor(ownUsername: String?): Boolean =
    agents.isNotEmpty() || ownUsername == null || username != ownUsername
