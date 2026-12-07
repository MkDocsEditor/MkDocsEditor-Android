package de.markusressel.mkdocsrestclient.dashboard

import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.fuel.core.Method
import com.github.kittinunf.result.Result
import com.squareup.moshi.JsonClass
import de.markusressel.mkdocsrestclient.RequestKind
import de.markusressel.mkdocsrestclient.RequestManager

/**
 * Who sees the changes of a folder in the feed (feature `feed-audience` of the backend). This is not access control:
 * the pages stay readable and searchable for everyone, only their feed entries are hidden.
 */
interface FeedAudienceApi {

    /** every account may read the settings */
    suspend fun getFeedAudiences(): Result<FeedAudiencesModel, FuelError>

    /**
     * Sets the audience of a folder and its subfolders, editors and admins only, otherwise 403
     *
     * @param accountIds null for everyone, which also opens up a subfolder of a narrowed folder; empty for nobody
     */
    suspend fun setFeedAudience(sectionId: String, accountIds: List<String>?): Result<FeedAudiencesModel, FuelError>

    /** removes the setting of the folder, so it has the one of the folder above again; editors and admins only */
    suspend fun removeFeedAudience(sectionId: String): Result<FeedAudiencesModel, FuelError>

    /**
     * Sets the audience of one page (feature `feed-audience-documents`), which goes before the one of its folders;
     * editors and admins only, otherwise 403
     *
     * @param accountIds null for everyone, empty for nobody
     */
    suspend fun setDocumentFeedAudience(documentId: String, accountIds: List<String>?): Result<FeedAudiencesModel, FuelError>

    /** removes the setting of the page, so it follows its folders again; editors and admins only */
    suspend fun removeDocumentFeedAudience(documentId: String): Result<FeedAudiencesModel, FuelError>
}

/**
 * The setting of one folder. A subfolder without its own setting has the one of the nearest folder above it.
 *
 * @param sectionId the current id, the setting follows moves and renames
 * @param accountIds who sees the changes, unless [everyone]; empty for nobody
 */
@JsonClass(generateAdapter = true)
data class FeedAudienceModel(
    val sectionId: String,
    val path: String,
    val everyone: Boolean = false,
    val accountIds: List<String> = emptyList(),
)

/**
 * The setting of one page, which goes before the one of its folders
 *
 * @param path of the page file below the docs, like `a/b.md`
 * @param accountIds who sees the changes, unless [everyone]; empty for nobody
 */
@JsonClass(generateAdapter = true)
data class FeedDocumentAudienceModel(
    val documentId: String,
    val path: String,
    val everyone: Boolean = false,
    val accountIds: List<String> = emptyList(),
)

/**
 * @param audiences only the folders with a setting of their own
 * @param accounts the active accounts to choose from, empty for a reader
 * @param documents only the pages with a setting of their own, empty on a server without `feed-audience-documents`
 */
@JsonClass(generateAdapter = true)
data class FeedAudiencesModel(
    val audiences: List<FeedAudienceModel> = emptyList(),
    val accounts: List<FeedAuthorModel> = emptyList(),
    val documents: List<FeedDocumentAudienceModel> = emptyList(),
)

/** either [everyone] or [accountIds]; Moshi leaves out the null one */
@JsonClass(generateAdapter = true)
internal data class FeedAudienceUpdateModel(
    val everyone: Boolean? = null,
    val accountIds: List<String>? = null,
)

class FeedAudienceApiImpl(
    private val requestManager: RequestManager,
) : FeedAudienceApi {

    override suspend fun getFeedAudiences(): Result<FeedAudiencesModel, FuelError> =
        requestManager.doRequest(url = "/feed/audiences/", method = Method.GET)

    override suspend fun setFeedAudience(sectionId: String, accountIds: List<String>?): Result<FeedAudiencesModel, FuelError> =
        requestManager.doJsonRequest(
            url = "/section/$sectionId/feed-audience/",
            method = Method.PUT,
            jsonData = if (accountIds == null) FeedAudienceUpdateModel(everyone = true) else FeedAudienceUpdateModel(accountIds = accountIds),
            kind = RequestKind.Quick,
        )

    override suspend fun removeFeedAudience(sectionId: String): Result<FeedAudiencesModel, FuelError> =
        requestManager.doRequest(url = "/section/$sectionId/feed-audience/", method = Method.DELETE)

    override suspend fun setDocumentFeedAudience(documentId: String, accountIds: List<String>?): Result<FeedAudiencesModel, FuelError> =
        requestManager.doJsonRequest(
            url = "/document/$documentId/feed-audience/",
            method = Method.PUT,
            jsonData = if (accountIds == null) FeedAudienceUpdateModel(everyone = true) else FeedAudienceUpdateModel(accountIds = accountIds),
            kind = RequestKind.Quick,
        )

    override suspend fun removeDocumentFeedAudience(documentId: String): Result<FeedAudiencesModel, FuelError> =
        requestManager.doRequest(url = "/document/$documentId/feed-audience/", method = Method.DELETE)
}
