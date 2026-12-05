package de.markusressel.mkdocseditor.feature.search.domain

import java.text.Normalizer

private val whitespace = Regex("\\s+")

/** a search term and when it was used, in milliseconds since the epoch */
internal data class SearchHistoryEntry(val term: String, val usedAt: Long)

/**
 * The rules of the search history that the server and this device share: terms that differ only in case and white space
 * are the same term, and its newest use counts.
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
    fun shown(server: List<SearchHistoryEntry>, outbox: List<SearchHistoryEntry>): List<String> =
        merged(outbox, server).take(LIMIT).map { it.term }

    /** an older use of the same term is replaced, the server only keeps the newest one anyway */
    fun added(outbox: List<SearchHistoryEntry>, entry: SearchHistoryEntry): List<SearchHistoryEntry> =
        merged(listOf(entry), outbox).take(OUTBOX_LIMIT)

    /**
     * the terms of the history this device kept before the server had one, the last used first, as uses just before
     * [now] in the same order
     */
    fun fromDevice(terms: List<String>, now: Long): List<SearchHistoryEntry> =
        terms.mapIndexed { index, term -> SearchHistoryEntry(cleaned(term), now - index) }
}
