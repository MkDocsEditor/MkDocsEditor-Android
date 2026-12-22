package de.markusressel.mkdocseditor.feature.dashboard.domain

import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWiki
import de.markusressel.mkdocsrestclient.dashboard.FeedPageModel
import de.markusressel.mkdocsrestclient.dashboard.PinsModel
import de.markusressel.mkdocsrestclient.reference.isUnsupportedEndpoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/**
 * What the server has for the dashboard
 *
 * @param pins null when the server has no pins yet
 * @param feed null when the server has no feed yet
 * @param feedFiltered the server took the filters, see [FeedFilters]
 */
internal data class DashboardContent(
    val pins: PinsModel?,
    val feed: FeedPageModel?,
    val feedFiltered: Boolean = false,
)

/**
 * Loads the pins and the newest page of the feed. Pinned pages are kept offline, so their text is stored too.
 */
internal class LoadDashboardUseCase @Inject constructor(
    private val loadFeedUseCase: LoadFeedUseCase,
) {
    /** @throws Exception when the server could not be reached */
    suspend operator fun invoke(wiki: BoundWiki, filters: FeedFilters): DashboardContent = coroutineScope {
        val pins = async { wiki.client.getPins().orNullIfUnsupported() }
        val feed = async { loadFeedUseCase.newest(wiki.client, wiki.backend, filters) }
        val (page, filtered) = feed.await()
        DashboardContent(pins = pins.await(), feed = page, feedFiltered = filtered)
    }

    /**
     * Stores the text of pinned pages that have no local copy yet. A failure stays quiet: the background sync stores
     * them later.
     *
     * @param wiki the one the pins are from
     */
    suspend fun keepOffline(wiki: BoundWiki, pins: PinsModel, hasCopy: (documentId: String) -> Boolean) {
        (pins.family + pins.personal).map { it.documentId }.distinct().filterNot(hasCopy).forEach { documentId ->
            try {
                val text = wiki.client.getDocumentContent(documentId).get()
                withContext(Dispatchers.IO) { wiki.localPages.storeServerText(documentId, text) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Could not store a pinned page offline")
            }
        }
    }

    /** see [LoadFeedUseCase.older] */
    suspend fun olderFeed(wiki: BoundWiki, before: String, filters: FeedFilters, filtered: Boolean): FeedPageModel =
        loadFeedUseCase.older(wiki.client, before, filters, filtered)
}

/** an older server without the endpoint answers null */
internal fun <T : Any> Result<T, com.github.kittinunf.fuel.core.FuelError>.orNullIfUnsupported(): T? = when (this) {
    is Result.Success -> value
    is Result.Failure -> if (error.isUnsupportedEndpoint()) null else throw error
}
