package de.markusressel.mkdocseditor.feature.dashboard.domain

import de.markusressel.mkdocseditor.auth.api.ServerFeature
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.BackendConfig
import de.markusressel.mkdocseditor.feature.common.data.ServerFeatures
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.dashboard.FeedPageModel
import javax.inject.Inject

/**
 * The changes on the dashboard, with the filters the user chose. The server filters before it cuts a page, so a
 * filtered page is never filtered again here. A server without filters sends the whole feed, and only the changes of
 * pages that are still there stay, as the dashboard leads back into them; the others are on the activity screen.
 */
internal class LoadFeedUseCase @Inject constructor(
    private val serverFeatures: ServerFeatures,
) {
    /**
     * @param client of [backend]
     * @return the newest page, null when the server has no feed yet, and whether the server took the filters
     * @throws Exception when the server could not be reached
     */
    suspend fun newest(client: IMkDocsRestClient, backend: BackendConfig, filters: FeedFilters): Pair<FeedPageModel?, Boolean> {
        val filtered = serverFeatures.has(ServerFeature.FEED_FILTERS, backend)
        return client.page(before = null, filters, filtered).orNullIfUnsupported()?.shown(filtered) to filtered
    }

    /**
     * @param filtered the answer of [newest], so all pages are filtered alike
     * @throws Exception when the server could not be reached
     */
    suspend fun older(client: IMkDocsRestClient, before: String, filters: FeedFilters, filtered: Boolean): FeedPageModel =
        client.page(before, filters, filtered).get().shown(filtered)

    private suspend fun IMkDocsRestClient.page(before: String?, filters: FeedFilters, filtered: Boolean) =
        getFeed(before = before, filter = if (filtered) filters.toRequest() else null)

    private fun FeedPageModel.shown(filtered: Boolean) = if (filtered) this else copy(entries = entries.filter { it.documentId != null })
}
