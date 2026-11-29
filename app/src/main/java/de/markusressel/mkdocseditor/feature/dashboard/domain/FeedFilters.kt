package de.markusressel.mkdocseditor.feature.dashboard.domain

import de.markusressel.mkdocsrestclient.dashboard.FeedAuthorClass
import de.markusressel.mkdocsrestclient.dashboard.FeedFilter
import de.markusressel.mkdocsrestclient.dashboard.FeedKind

/** whose changes the dashboard shows */
internal enum class FeedWho { All, Me, Others }

/** the kinds of changes the user can choose for the dashboard; deleted pages are never on it */
internal val DASHBOARD_FEED_KINDS = listOf(FeedKind.CREATED, FeedKind.MOVED, FeedKind.EDITED)

/**
 * What the user chose to see in the changes of the dashboard. The web client has the same choices.
 *
 * @param external also the changes on disk and by the server, while [who] is not [FeedWho.All], which has them anyway
 * @param kinds of [DASHBOARD_FEED_KINDS], never empty
 */
internal data class FeedFilters(
    val who: FeedWho = FeedWho.All,
    val external: Boolean = false,
    val kinds: Set<String> = DASHBOARD_FEED_KINDS.toSet(),
) {
    /** the last kind stays on, so the list is never empty because of it */
    fun toggleKind(kind: String): FeedFilters =
        if (kind in kinds) copy(kinds = (kinds - kind).ifEmpty { kinds }) else copy(kinds = kinds + kind)

    /** only changes of pages that are still there, as the dashboard leads back into them */
    fun toRequest(): FeedFilter = FeedFilter(
        kinds = kinds,
        itemType = ITEM_TYPE_DOCUMENT,
        exists = true,
        authors = when (who) {
            FeedWho.All -> emptySet()
            FeedWho.Me -> setOfNotNull(FeedAuthorClass.ME, FeedAuthorClass.EXTERNAL.takeIf { external })
            FeedWho.Others -> setOfNotNull(FeedAuthorClass.OTHERS, FeedAuthorClass.EXTERNAL.takeIf { external })
        },
    )

    private companion object {
        const val ITEM_TYPE_DOCUMENT = "document"
    }
}
