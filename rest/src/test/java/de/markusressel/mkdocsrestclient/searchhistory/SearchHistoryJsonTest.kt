package de.markusressel.mkdocsrestclient.searchhistory

import de.markusressel.mkdocsrestclient.moshi
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals

class SearchHistoryJsonTest {

    @Test
    fun `a sync sends RFC 3339 times and leaves out a clear it does not have`() {
        val json = moshi.adapter(SearchHistorySyncModel::class.java).toJson(
            SearchHistorySyncModel(entries = listOf(SearchHistoryEntryModel("ugreen", Date(1_764_939_600_000))))
        )
        assertEquals("""{"entries":[{"term":"ugreen","usedAt":"2025-12-05T13:00:00.000Z"}],"deleted":[]}""", json)
    }

    @Test
    fun `the answer is read with its times`() {
        val answer = moshi.adapter(SearchHistoryModel::class.java)
            .fromJson("""{"entries":[{"term":"monitor's back","usedAt":"2026-12-05T14:08:55.123Z"}]}""")!!
        assertEquals("monitor's back", answer.entries.single().term)
        assertEquals(1_796_479_735_123, answer.entries.single().usedAt.time)
    }
}
