package de.markusressel.mkdocseditor.feature.search

import de.markusressel.mkdocseditor.feature.search.data.RecentSearchStore
import de.markusressel.mkdocseditor.feature.search.data.SearchHistoryAccount
import de.markusressel.mkdocseditor.feature.search.data.SearchHistoryRepository
import de.markusressel.mkdocseditor.feature.search.data.SearchHistoryServer
import de.markusressel.mkdocseditor.feature.search.data.SearchHistoryStore
import de.markusressel.mkdocseditor.feature.search.domain.SearchHistoryEntries
import de.markusressel.mkdocseditor.feature.search.domain.SearchHistoryEntry
import de.markusressel.mkdocseditor.feature.search.domain.SearchHistoryOutbox
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SearchHistoryRepositoryTest {

    private val anna = SearchHistoryAccount(1, "anna")
    private val ben = SearchHistoryAccount(1, "ben")

    /** a server that merges like the backend: the newest use, deletion or clear of a term wins */
    private class FakeServer : SearchHistoryServer {
        val history = mutableMapOf<SearchHistoryAccount, List<SearchHistoryEntry>>()
        private val deletedAt = mutableMapOf<Pair<SearchHistoryAccount, String>, Long>()
        private val clearedAt = mutableMapOf<SearchHistoryAccount, Long>()
        val requests = mutableListOf<Pair<SearchHistoryAccount, SearchHistoryOutbox>>()
        var signedIn: () -> SearchHistoryAccount? = { null }
        var offline = false
        var whileSending: suspend () -> Unit = {}

        override suspend fun sync(changes: SearchHistoryOutbox): List<SearchHistoryEntry> {
            if (offline) throw IOException("offline")
            val account = signedIn()!!
            requests += account to changes
            whileSending()
            changes.deleted.forEach { deletion ->
                val key = account to deletion.term.lowercase()
                deletedAt[key] = maxOf(deletedAt[key] ?: 0, deletion.deletedAt)
            }
            changes.clearedAt?.let { clearedAt[account] = maxOf(clearedAt[account] ?: 0, it) }
            return SearchHistoryEntries.merged(changes.entries, history[account].orEmpty())
                .filter { it.usedAt > (clearedAt[account] ?: 0) && it.usedAt > (deletedAt[account to it.term.lowercase()] ?: 0) }
                .take(SearchHistoryEntries.LIMIT)
                .also { history[account] = it }
        }
    }

    private val server = FakeServer()
    private val deviceHistory = RecentSearchStore(InMemoryKeyValues())
    private var account: SearchHistoryAccount? = anna
    private var serverHasHistory = true
    private var syncRequests = 0
    private var now = 1_000L

    private val repository = SearchHistoryRepository(
        store = SearchHistoryStore(InMemoryKeyValues()),
        deviceHistory = deviceHistory,
        account = { account },
        serverHasHistory = { serverHasHistory },
        server = server.also { it.signedIn = { account } },
        requestSync = { syncRequests++ },
        now = { now++ },
    )

    private suspend fun terms() = repository.terms.first()

    @Test
    fun `the first sync moves the history of the device to the account, once`() = runTest {
        deviceHistory.remember("older")
        deviceHistory.remember("newer")
        server.history[anna] = listOf(SearchHistoryEntry("from the laptop", 10))

        assertTrue(repository.sync())
        assertEquals(listOf("newer", "older"), server.requests.single().second.entries.map { it.term })
        assertEquals(listOf("newer", "older", "from the laptop"), terms())

        account = ben
        assertTrue(repository.sync())
        assertEquals(SearchHistoryOutbox(), server.requests.last().second)
        assertEquals(emptyList(), terms())
    }

    @Test
    fun `a search shows at once, offline too, and is sent when the server can be reached`() = runTest {
        repository.sync()
        server.offline = true

        repository.remember("  vesa   mount ")
        assertEquals(listOf("vesa mount"), terms())
        assertEquals(1, syncRequests)
        assertFalse(repository.sync())

        server.offline = false
        assertTrue(repository.sync())
        assertEquals(listOf("vesa mount"), server.history[anna]!!.map { it.term })
        // nothing left to send
        repository.sync()
        assertEquals(SearchHistoryOutbox(), server.requests.last().second)
    }

    @Test
    fun `a search made while the sync runs stays in the outbox`() = runTest {
        repository.sync()
        repository.remember("first")
        server.whileSending = {
            server.whileSending = {}
            repository.remember("second")
        }
        repository.sync()

        assertEquals(listOf("second", "first"), terms())
        repository.sync()
        assertEquals(listOf("second"), server.requests.last().second.entries.map { it.term })
    }

    @Test
    fun `searches of one account are never sent under another`() = runTest {
        repository.sync()
        server.offline = true
        repository.remember("annas term")

        account = ben
        server.offline = false
        repository.sync()
        assertEquals(emptyList(), server.history[ben])
        assertEquals(emptyList(), terms())

        account = anna
        repository.sync()
        assertEquals(listOf("annas term"), server.history[anna]!!.map { it.term })
    }

    @Test
    fun `without the feature, or signed out, the history stays on the device`() = runTest {
        serverHasHistory = false
        repository.remember("local")
        assertTrue(repository.sync())
        assertEquals(emptyList(), server.requests)
        assertEquals(listOf("local"), terms())

        account = null
        serverHasHistory = true
        repository.remember("signed out")
        assertTrue(repository.sync())
        assertEquals(listOf("signed out", "local"), terms())
    }

    @Test
    fun `a removed term leaves at once and on the server, also when the clock of this device is behind`() = runTest {
        server.history[anna] = listOf(SearchHistoryEntry("vesa", 5_000), SearchHistoryEntry("ugreen", 4_000))
        repository.sync()
        // the laptop's clock was ahead
        now = 2_000

        repository.forget("VESA")
        assertEquals(listOf("ugreen"), terms())
        repository.sync()
        assertEquals(5_001, server.requests.last().second.deleted.single().deletedAt)
        assertEquals(listOf("ugreen"), server.history[anna]!!.map { it.term })
        assertEquals(listOf("ugreen"), terms())

        // a newer use brings it back
        now = 6_000
        repository.remember("vesa")
        assertEquals(listOf("vesa", "ugreen"), terms())
    }

    @Test
    fun `clearing removes every term, and only the newest clear is sent`() = runTest {
        server.history[anna] = listOf(SearchHistoryEntry("vesa", 5_000))
        repository.sync()
        server.offline = true
        now = 2_000

        repository.clear()
        assertEquals(emptyList(), terms())
        now = 7_000
        repository.remember("after")
        repository.clear()
        assertEquals(emptyList(), terms())

        server.offline = false
        repository.sync()
        assertEquals(7_001, server.requests.last().second.clearedAt)
        assertEquals(emptyList(), server.history[anna])
    }

    @Test
    fun `on the device alone, removing and clearing change its own history`() = runTest {
        account = null
        repository.remember("a")
        repository.remember("b")
        repository.forget("A")
        assertEquals(listOf("b"), terms())
        repository.clear()
        assertEquals(emptyList(), terms())
    }

    @Test
    fun `terms that differ in case, spaces or the composition of an accent are one`() {
        val composed = "Café"
        val decomposed = "café"
        assertEquals(
            listOf(composed),
            SearchHistoryEntries.shown(
                server = listOf(SearchHistoryEntry(decomposed, 1)),
                outbox = SearchHistoryOutbox(entries = listOf(SearchHistoryEntry(" $composed ", 2))),
            ).map { SearchHistoryEntries.cleaned(it.term) },
        )
    }
}
