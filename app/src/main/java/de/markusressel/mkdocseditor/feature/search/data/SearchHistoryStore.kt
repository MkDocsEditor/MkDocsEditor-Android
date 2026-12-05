package de.markusressel.mkdocseditor.feature.search.data

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import de.markusressel.mkdocseditor.auth.token.KeyValueStore
import de.markusressel.mkdocseditor.auth.token.SharedPreferencesKeyValueStore
import de.markusressel.mkdocseditor.feature.search.domain.SearchHistoryDeletion
import de.markusressel.mkdocseditor.feature.search.domain.SearchHistoryEntries
import de.markusressel.mkdocseditor.feature.search.domain.SearchHistoryEntry
import de.markusressel.mkdocseditor.feature.search.domain.SearchHistoryOutbox
import javax.inject.Inject
import javax.inject.Singleton

/** the account on a server that a search history belongs to */
internal data class SearchHistoryAccount(val backendId: Long, val username: String) {
    val key: String get() = "$backendId/$username"
}

/**
 * The search history of each account on this device: the last answer of the server, and the outbox of the changes not
 * sent yet. Both stay when the user signs out, and are only sent again under the same account.
 */
@Singleton
internal class SearchHistoryStore(
    private val store: KeyValueStore,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        SharedPreferencesKeyValueStore(context.getSharedPreferences("search_history", Context.MODE_PRIVATE))
    )

    /** whether the account keeps its history on the server, and this device has moved its own history there */
    fun isSynced(account: SearchHistoryAccount): Boolean = store.get("${account.key}/synced") != null

    fun markSynced(account: SearchHistoryAccount) = store.put("${account.key}/synced", "1")

    fun server(account: SearchHistoryAccount): List<SearchHistoryEntry> = entries("${account.key}/server")

    fun setServer(account: SearchHistoryAccount, entries: List<SearchHistoryEntry>) =
        setEntries("${account.key}/server", entries)

    fun outbox(account: SearchHistoryAccount) = SearchHistoryOutbox(
        entries = entries("${account.key}/outbox"),
        deleted = entries("${account.key}/deleted").map { SearchHistoryDeletion(it.term, it.usedAt) },
        clearedAt = store.get("${account.key}/cleared")?.toLongOrNull(),
    )

    fun setOutbox(account: SearchHistoryAccount, outbox: SearchHistoryOutbox) {
        setEntries("${account.key}/outbox", outbox.entries)
        setEntries("${account.key}/deleted", outbox.deleted.map { SearchHistoryEntry(it.term, it.deletedAt) })
        outbox.clearedAt?.let { store.put("${account.key}/cleared", it.toString()) } ?: store.remove("${account.key}/cleared")
    }

    /** the history of this device from before the server kept one goes to the first account only */
    var deviceHistoryMoved: Boolean
        get() = store.get(DEVICE_HISTORY_MOVED) != null
        set(value) = if (value) store.put(DEVICE_HISTORY_MOVED, "1") else store.remove(DEVICE_HISTORY_MOVED)

    // a cleaned term has no tab and no line break
    private fun entries(key: String): List<SearchHistoryEntry> = store.get(key)?.lines().orEmpty().mapNotNull { line ->
        val usedAt = line.substringBefore('\t').toLongOrNull() ?: return@mapNotNull null
        SearchHistoryEntry(line.substringAfter('\t'), usedAt)
    }

    private fun setEntries(key: String, entries: List<SearchHistoryEntry>) = store.put(
        key,
        entries.joinToString("\n") { "${it.usedAt}\t${SearchHistoryEntries.cleaned(it.term)}" },
    )

    private companion object {
        const val DEVICE_HISTORY_MOVED = "device-history-moved"
    }
}
