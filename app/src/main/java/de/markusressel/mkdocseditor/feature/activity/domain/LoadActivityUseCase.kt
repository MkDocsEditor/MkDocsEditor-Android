package de.markusressel.mkdocseditor.feature.activity.domain

import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.dashboard.FeedPageModel
import javax.inject.Inject

/** A page of the whole feed, without filters */
internal class LoadActivityUseCase @Inject constructor(
    private val restClient: IMkDocsRestClient,
) {
    /**
     * @param before the cursor of [FeedPageModel.next], null for the newest page
     * @throws Exception when the server could not be reached
     */
    suspend operator fun invoke(before: String?): FeedPageModel = restClient.getFeed(before = before, limit = PAGE_SIZE).get()

    private companion object {
        const val PAGE_SIZE = 50
    }
}
