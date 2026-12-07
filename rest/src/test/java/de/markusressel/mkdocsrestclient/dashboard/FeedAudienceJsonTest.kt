package de.markusressel.mkdocsrestclient.dashboard

import de.markusressel.mkdocsrestclient.moshi
import de.markusressel.mkdocsrestclient.toEntity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FeedAudienceJsonTest {

    @Test
    fun `a change sends either everyone or the accounts, never both`() {
        val adapter = moshi.adapter(FeedAudienceUpdateModel::class.java)
        assertEquals("""{"everyone":true}""", adapter.toJson(FeedAudienceUpdateModel(everyone = true)))
        assertEquals("""{"accountIds":["a1","a2"]}""", adapter.toJson(FeedAudienceUpdateModel(accountIds = listOf("a1", "a2"))))
        // nobody
        assertEquals("""{"accountIds":[]}""", adapter.toJson(FeedAudienceUpdateModel(accountIds = emptyList())))
    }

    @Test
    fun `the settings are read with the accounts to choose from`() {
        val model = """
            {"audiences": [
              {"sectionId": "s1", "path": "Orga", "everyone": false, "accountIds": ["a1"]},
              {"sectionId": "s2", "path": "Orga/Public", "everyone": true, "accountIds": []}
            ], "accounts": [{"accountId": "a1", "username": "anna", "displayName": "Anna", "color": "#1971c2", "avatar": null}]}
        """.trimIndent().toEntity<FeedAudiencesModel>()

        assertEquals(listOf(FeedAudienceModel("s1", "Orga", false, listOf("a1")), FeedAudienceModel("s2", "Orga/Public", true)), model.audiences)
        assertEquals("Anna", model.accounts.single().displayName)
    }

    @Test
    fun `an entry hidden from the account is marked, others are not`() {
        val page = """
            {"entries": [
              {"id": "e1", "time": "2026-12-06T10:00:00Z", "kind": "edited", "itemType": "document", "path": "Orga/a.md", "hidden": true},
              {"id": "e2", "time": "2026-12-06T10:00:00Z", "kind": "edited", "itemType": "document", "path": "b.md"}
            ]}
        """.trimIndent().toEntity<FeedPageModel>()

        assertTrue(page.entries[0].hidden)
        assertFalse(page.entries[1].hidden)
    }

    @Test
    fun `the hidden entries are asked for with hidden=include`() {
        assertEquals(listOf("hidden" to "include"), FeedFilter(includeHidden = true).parameters())
    }
}
