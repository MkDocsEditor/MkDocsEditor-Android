package de.markusressel.mkdocseditor.feature.search.data

import de.markusressel.mkdocseditor.feature.dashboard.domain.orNullIfUnsupported
import de.markusressel.mkdocseditor.feature.search.domain.SearchHistoryEntry
import de.markusressel.mkdocseditor.feature.search.domain.SearchHistoryOutbox
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocsrestclient.searchhistory.SearchHistoryDeletionModel
import de.markusressel.mkdocsrestclient.searchhistory.SearchHistoryEntryModel
import de.markusressel.mkdocsrestclient.searchhistory.SearchHistorySyncModel
import java.io.IOException
import java.util.Date
import javax.inject.Inject

/** The search history on the server of an account */
internal fun interface SearchHistoryServer {
    /**
     * sends the changes of this device; an answer means all of them were applied
     *
     * @param account whose changes they are: they never go to another server or account
     * @return the whole history, the last used first; null for a server without one
     * @throws Exception when the server did not answer
     */
    suspend fun sync(account: SearchHistoryAccount, changes: SearchHistoryOutbox): List<SearchHistoryEntry>?
}

internal class RestSearchHistoryServer @Inject constructor(
    private val wikis: BoundWikis,
) : SearchHistoryServer {

    override suspend fun sync(account: SearchHistoryAccount, changes: SearchHistoryOutbox): List<SearchHistoryEntry>? {
        val wiki = wikis.current()?.takeIf { it.backendId == account.backendId && it.owner.account == account.username }
            ?: throw IOException("Another server or account was selected meanwhile")
        return wiki.client.syncSearchHistory(
            SearchHistorySyncModel(
                entries = changes.entries.map { SearchHistoryEntryModel(it.term, Date(it.usedAt)) },
                deleted = changes.deleted.map { SearchHistoryDeletionModel(it.term, Date(it.deletedAt)) },
                clearedAt = changes.clearedAt?.let(::Date),
            )
        ).orNullIfUnsupported()?.entries?.map { SearchHistoryEntry(it.term, it.usedAt.time) }
    }
}
