package de.markusressel.mkdocseditor.feature.search.data

import de.markusressel.mkdocseditor.feature.dashboard.domain.orNullIfUnsupported
import de.markusressel.mkdocseditor.feature.search.domain.SearchHistoryEntry
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.searchhistory.SearchHistoryEntryModel
import de.markusressel.mkdocsrestclient.searchhistory.SearchHistorySyncModel
import java.util.Date
import javax.inject.Inject

/** The search history on the selected server */
internal fun interface SearchHistoryServer {
    /**
     * sends the searches of this device
     *
     * @return the whole history, the last used first; null for a server without one
     * @throws Exception when the server did not answer
     */
    suspend fun sync(entries: List<SearchHistoryEntry>): List<SearchHistoryEntry>?
}

/** The REST client always talks to the selected server, with the session of the account signed in there */
internal class RestSearchHistoryServer @Inject constructor(
    private val restClient: IMkDocsRestClient,
) : SearchHistoryServer {

    override suspend fun sync(entries: List<SearchHistoryEntry>): List<SearchHistoryEntry>? =
        restClient.syncSearchHistory(
            SearchHistorySyncModel(entries = entries.map { SearchHistoryEntryModel(it.term, Date(it.usedAt)) })
        ).orNullIfUnsupported()?.entries?.map { SearchHistoryEntry(it.term, it.usedAt.time) }
}
