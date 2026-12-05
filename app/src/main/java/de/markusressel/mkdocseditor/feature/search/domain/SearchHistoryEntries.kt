package de.markusressel.mkdocseditor.feature.search.domain

import java.text.Normalizer

private val whitespace = Regex("\\s+")

/** a search term and when it was used, in milliseconds since the epoch */
internal data class SearchHistoryEntry(val term: String, val usedAt: Long)

/** a term the user removed from the history */
internal data class SearchHistoryDeletion(val term: String, val deletedAt: Long)

/**
 * The changes of this device that the server has not confirmed yet
 *
 * @param clearedAt when the user cleared the whole history, only the newest time
 */
internal data class SearchHistoryOutbox(
    val entries: List<SearchHistoryEntry> = emptyList(),
    val deleted: List<SearchHistoryDeletion> = emptyList(),
    val clearedAt: Long? = null,
) {
    /** without the changes of [sent], which the server confirmed; changes made meanwhile stay */
    fun without(sent: SearchHistoryOutbox) = SearchHistoryOutbox(
        entries = entries - sent.entries.toSet(),
        deleted = deleted - sent.deleted.toSet(),
        clearedAt = clearedAt.takeIf { it != sent.clearedAt },
    )
}

/**
 * The rules of the search history that the server and this device share, see docs/search-history.md of the backend:
 * terms that differ only in case and white space are the same term, and a term is in the history while its newest use
 * is later than its newest deletion and than the newest clear.
 */
internal object SearchHistoryEntries {

    /** as many as the server keeps */
    const val LIMIT = 50

    /** as many as the server takes in one sync */
    const val OUTBOX_LIMIT = 500

    /** composed like the server keeps it, so an accent typed in two ways is one term */
    fun cleaned(term: String): String = Normalizer.normalize(term, Normalizer.Form.NFC).trim().replace(whitespace, " ")

    private fun key(term: String) = cleaned(term).lowercase()

    /** the last used first, each term once, in the spelling of its newest use */
    fun merged(vararg lists: List<SearchHistoryEntry>): List<SearchHistoryEntry> =
        lists.flatMap { it }.sortedByDescending { it.usedAt }.distinctBy { key(it.term) }

    /** what this device shows: the last answer of the server with the changes it has not sent yet on top */
    fun shown(server: List<SearchHistoryEntry>, outbox: SearchHistoryOutbox): List<SearchHistoryEntry> {
        val deletedAt = outbox.deleted.groupBy { key(it.term) }.mapValues { (_, it) -> it.maxOf { it.deletedAt } }
        return merged(outbox.entries, server)
            .filter { entry -> outbox.clearedAt?.let { entry.usedAt > it } ?: true }
            .filter { entry -> deletedAt[key(entry.term)]?.let { entry.usedAt > it } ?: true }
            .take(LIMIT)
    }

    /** an older use of the same term is replaced, the server only keeps the newest one anyway */
    fun withUse(outbox: SearchHistoryOutbox, entry: SearchHistoryEntry): SearchHistoryOutbox =
        outbox.copy(entries = merged(listOf(entry), outbox.entries).take(OUTBOX_LIMIT))

    /** after the use of the term that is shown, so a device whose clock is behind still removes it */
    fun withDeletion(outbox: SearchHistoryOutbox, shown: List<SearchHistoryEntry>, term: String, now: Long): SearchHistoryOutbox {
        val usedAt = shown.filter { key(it.term) == key(term) }.maxOfOrNull { it.usedAt }
        val deletion = SearchHistoryDeletion(cleaned(term), maxOf(now, usedAt?.plus(1) ?: now))
        val deleted = (listOf(deletion) + outbox.deleted)
            .sortedByDescending { it.deletedAt }.distinctBy { key(it.term) }.take(OUTBOX_LIMIT)
        return outbox.copy(deleted = deleted)
    }

    /** after the newest use that is shown, for the same reason; only the newest clear is kept */
    fun withClear(outbox: SearchHistoryOutbox, shown: List<SearchHistoryEntry>, now: Long): SearchHistoryOutbox {
        val clearedAt = maxOf(now, shown.maxOfOrNull { it.usedAt + 1 } ?: now)
        return outbox.copy(clearedAt = maxOf(clearedAt, outbox.clearedAt ?: clearedAt))
    }

    /**
     * the terms of the history this device kept before the server had one, the last used first, as uses just before
     * [now] in the same order
     */
    fun fromDevice(terms: List<String>, now: Long): List<SearchHistoryEntry> =
        terms.mapIndexed { index, term -> SearchHistoryEntry(cleaned(term), now - index) }
}
