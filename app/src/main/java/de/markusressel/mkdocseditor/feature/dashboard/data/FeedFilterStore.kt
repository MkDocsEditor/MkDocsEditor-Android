package de.markusressel.mkdocseditor.feature.dashboard.data

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import de.markusressel.mkdocseditor.auth.token.KeyValueStore
import de.markusressel.mkdocseditor.auth.token.SharedPreferencesKeyValueStore
import de.markusressel.mkdocseditor.feature.dashboard.domain.DASHBOARD_FEED_KINDS
import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedFilters
import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedWho
import javax.inject.Inject
import javax.inject.Singleton

private const val KEY_WHO = "who"
private const val KEY_EXTERNAL = "external"
private const val KEY_KINDS = "kinds"

/** Keeps the filters of the changes on the dashboard on this device, the same for every server and account */
@Singleton
internal class FeedFilterStore(
    private val store: KeyValueStore,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        SharedPreferencesKeyValueStore(context.getSharedPreferences("dashboard_feed_filters", Context.MODE_PRIVATE))
    )

    fun load(): FeedFilters {
        val defaults = FeedFilters()
        // a kind a later version no longer offers is dropped, and none left means the defaults
        val kinds = store.get(KEY_KINDS)?.split(',')?.filter { it in DASHBOARD_FEED_KINDS }?.toSet()?.takeIf { it.isNotEmpty() }
        return FeedFilters(
            who = FeedWho.entries.firstOrNull { it.name == store.get(KEY_WHO) } ?: defaults.who,
            external = store.get(KEY_EXTERNAL)?.toBooleanStrictOrNull() ?: defaults.external,
            kinds = kinds ?: defaults.kinds,
        )
    }

    fun save(filters: FeedFilters) {
        store.put(KEY_WHO, filters.who.name)
        store.put(KEY_EXTERNAL, filters.external.toString())
        store.put(KEY_KINDS, filters.kinds.sorted().joinToString(","))
    }
}
