package de.markusressel.mkdocseditor.feature.activity.domain

import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.dashboard.FeedFilter
import de.markusressel.mkdocsrestclient.dashboard.FeedPageModel
import javax.inject.Inject

/** A page of the whole feed, without filters but the folders hidden from the account */
internal class LoadActivityUseCase @Inject constructor(
    private val restClient: IMkDocsRestClient,
) {
    /**
     * @param before the cursor of [FeedPageModel.next], null for the newest page
     * @param includeHidden also the folders whose audience leaves the account out, only for a server with `feed-audience`
     * @throws Exception when the server could not be reached
     */
    suspend operator fun invoke(before: String?, includeHidden: Boolean = false): FeedPageModel =
        restClient.getFeed(before = before, limit = PAGE_SIZE, filter = FeedFilter(includeHidden = true).takeIf { includeHidden }).get()

    private companion object {
        const val PAGE_SIZE = 50
    }
}
