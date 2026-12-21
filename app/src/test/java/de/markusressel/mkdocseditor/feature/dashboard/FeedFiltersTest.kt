package de.markusressel.mkdocseditor.feature.dashboard

import com.github.kittinunf.fuel.core.FuelError
import com.github.kittinunf.result.Result
import de.markusressel.mkdocseditor.auth.FakeAuthApi
import de.markusressel.mkdocseditor.auth.InMemoryTokenStore
import de.markusressel.mkdocseditor.auth.api.ServerFeature
import de.markusressel.mkdocseditor.auth.api.ServerInfo
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.auth.token.AuthSession
import de.markusressel.mkdocseditor.feature.auth.FakeAuthBackends
import de.markusressel.mkdocseditor.feature.auth.backendConfig
import de.markusressel.mkdocseditor.feature.common.data.ServerFeatures
import de.markusressel.mkdocseditor.feature.dashboard.data.FeedFilterStore
import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedFilters
import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedWho
import de.markusressel.mkdocseditor.feature.dashboard.domain.LoadFeedUseCase
import de.markusressel.mkdocseditor.feature.search.InMemoryKeyValues
import de.markusressel.mkdocsrestclient.DummyMkDocsRestClient
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.dashboard.FeedAuthorClass
import de.markusressel.mkdocsrestclient.dashboard.FeedEntryModel
import de.markusressel.mkdocsrestclient.dashboard.FeedFilter
import de.markusressel.mkdocsrestclient.dashboard.FeedKind
import de.markusressel.mkdocsrestclient.dashboard.FeedPageModel
import kotlinx.coroutines.test.runTest
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FeedFiltersTest {

    @Test
    fun `the dashboard asks only for pages that are still there, and all authors by default`() {
        val request = FeedFilters().toRequest()
        assertEquals(setOf(FeedKind.CREATED, FeedKind.MOVED, FeedKind.EDITED), request.kinds)
        assertEquals("document", request.itemType)
        assertTrue(request.exists)
        assertEquals(emptySet(), request.authors)
    }

    @Test
    fun `my or the others' changes leave out external ones unless they are asked for`() {
        assertEquals(setOf(FeedAuthorClass.ME), FeedFilters(who = FeedWho.Me).toRequest().authors)
        assertEquals(setOf(FeedAuthorClass.OTHERS), FeedFilters(who = FeedWho.Others).toRequest().authors)
        assertEquals(setOf(FeedAuthorClass.ME, FeedAuthorClass.EXTERNAL), FeedFilters(who = FeedWho.Me, external = true).toRequest().authors)
        // everyone's has the external changes anyway
        assertEquals(emptySet(), FeedFilters(who = FeedWho.All, external = true).toRequest().authors)
    }

    @Test
    fun `the last kind can not be turned off`() {
        val onlyEdits = FeedFilters().toggleKind(FeedKind.CREATED).toggleKind(FeedKind.MOVED)
        assertEquals(setOf(FeedKind.EDITED), onlyEdits.kinds)
        assertEquals(onlyEdits, onlyEdits.toggleKind(FeedKind.EDITED))
        assertEquals(setOf(FeedKind.EDITED, FeedKind.MOVED), onlyEdits.toggleKind(FeedKind.MOVED).kinds)
    }

    @Test
    fun `the filters are kept, and stored values a later version does not know fall back to the defaults`() {
        val values = InMemoryKeyValues()
        val store = FeedFilterStore(values)
        assertEquals(FeedFilters(), store.load())

        val chosen = FeedFilters(who = FeedWho.Others, external = true, kinds = setOf(FeedKind.MOVED))
        store.save(chosen)
        assertEquals(chosen, FeedFilterStore(values).load())

        values.put("who", "Nobody")
        values.put("kinds", "deleted")
        assertEquals(FeedFilters(external = true), store.load())
    }

    private fun entry(id: String, documentId: String?) =
        FeedEntryModel(id = id, time = Date(0), kind = FeedKind.CREATED, itemType = "document", documentId = documentId, path = "$id.md")

    private val requests = mutableListOf<Pair<String?, FeedFilter?>>()
    private val client = object : IMkDocsRestClient by DummyMkDocsRestClient() {
        override suspend fun getFeed(before: String?, limit: Int, filter: FeedFilter?): Result<FeedPageModel, FuelError> {
            requests += before to filter
            return Result.success(FeedPageModel(entries = listOf(entry("there", "d1"), entry("gone", null)), next = "c1"))
        }
    }

    private fun useCase(features: List<String>): LoadFeedUseCase {
        val backends = FakeAuthBackends().apply {
            configs += backendConfig(1)
            selectedId = 1
        }
        val authRepository = AuthRepository(
            InMemoryTokenStore().apply { put(1, AuthSession("t", null, "carol")) },
            { FakeAuthApi().apply { onServerInfo = { ServerInfo(name = "Wiki", features = features) } } },
            deviceName = "Pixel 8",
        )
        return LoadFeedUseCase(ServerFeatures(backends, authRepository))
    }

    @Test
    fun `a server with filters gets them for every page and its answer is shown as it is`() = runTest {
        val filters = FeedFilters(who = FeedWho.Me)
        val useCase = useCase(listOf(ServerFeature.FEED_FILTERS))

        val (newest, filtered) = useCase.newest(client, backendConfig(1), filters)
        val older = useCase.older(client, "c1", filters, filtered)

        assertTrue(filtered)
        assertEquals(listOf<Pair<String?, FeedFilter?>>(null to filters.toRequest(), "c1" to filters.toRequest()), requests)
        // the server filters before it cuts a page, so nothing is taken out of it here
        assertEquals(listOf("there", "gone"), newest?.entries?.map { it.id })
        assertEquals(listOf("there", "gone"), older.entries.map { it.id })
    }

    @Test
    fun `a server without filters is asked as before, and the changes of pages that are gone are left out`() = runTest {
        val useCase = useCase(emptyList())

        val (newest, filtered) = useCase.newest(client, backendConfig(1), FeedFilters(who = FeedWho.Me))
        val older = useCase.older(client, "c1", FeedFilters(), filtered)

        assertFalse(filtered)
        assertEquals(listOf<Pair<String?, FeedFilter?>>(null to null, "c1" to null), requests)
        assertEquals(listOf("there"), newest?.entries?.map { it.id })
        assertEquals(listOf("there"), older.entries.map { it.id })
        assertNull(requests.first().second)
    }
}
