package de.markusressel.mkdocsrestclient.searchhistory

import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.fuel.core.Method
import com.github.kittinunf.result.Result
import com.squareup.moshi.JsonClass
import de.markusressel.mkdocsrestclient.RequestKind
import de.markusressel.mkdocsrestclient.RequestManager
import java.util.Date

/**
 * The search history of the account, kept by the server for all of its devices (feature `search-history`, see
 * docs/search-history.md of the backend)
 */
interface SearchHistoryApi {

    suspend fun getSearchHistory(): Result<SearchHistoryModel, FuelError>

    /** sends the changes of this device; sending them again changes nothing */
    suspend fun syncSearchHistory(changes: SearchHistorySyncModel): Result<SearchHistoryModel, FuelError>
}

/** @param usedAt from the clock of the device that searched */
@JsonClass(generateAdapter = true)
data class SearchHistoryEntryModel(
    val term: String,
    val usedAt: Date,
)

@JsonClass(generateAdapter = true)
data class SearchHistoryDeletionModel(
    val term: String,
    val deletedAt: Date,
)

/** the changes of a device since its last sync */
@JsonClass(generateAdapter = true)
data class SearchHistorySyncModel(
    val entries: List<SearchHistoryEntryModel> = emptyList(),
    val deleted: List<SearchHistoryDeletionModel> = emptyList(),
    val clearedAt: Date? = null,
)

/** @param entries the last used term first, at most 50 */
@JsonClass(generateAdapter = true)
data class SearchHistoryModel(
    val entries: List<SearchHistoryEntryModel> = emptyList(),
)

class SearchHistoryApiImpl(
    private val requestManager: RequestManager,
) : SearchHistoryApi {

    override suspend fun getSearchHistory(): Result<SearchHistoryModel, FuelError> =
        requestManager.doRequest(url = "/search-history/", method = Method.GET)

    override suspend fun syncSearchHistory(changes: SearchHistorySyncModel): Result<SearchHistoryModel, FuelError> =
        requestManager.doJsonRequest(url = "/search-history/sync/", method = Method.POST, jsonData = changes, kind = RequestKind.Quick)
}
