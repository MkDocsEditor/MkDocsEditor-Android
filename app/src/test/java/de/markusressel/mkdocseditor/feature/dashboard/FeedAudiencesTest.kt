package de.markusressel.mkdocseditor.feature.dashboard

import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedAudience
import de.markusressel.mkdocseditor.feature.dashboard.domain.FolderAudience
import de.markusressel.mkdocseditor.feature.dashboard.domain.audienceOf
import de.markusressel.mkdocseditor.feature.dashboard.domain.audienceOfItem
import de.markusressel.mkdocseditor.feature.dashboard.domain.pageBarAudience
import de.markusressel.mkdocsrestclient.dashboard.FeedAudienceModel
import de.markusressel.mkdocsrestclient.dashboard.FeedAudiencesModel
import de.markusressel.mkdocsrestclient.dashboard.FeedAuthorModel
import de.markusressel.mkdocsrestclient.dashboard.FeedDocumentAudienceModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FeedAudiencesTest {

    private val settings = listOf(
        FeedAudienceModel("s-orga", "Orga", accountIds = listOf("a1", "a2")),
        FeedAudienceModel("s-public", "Orga/Team/Public", everyone = true),
    )

    @Test
    fun `a folder without settings above it is seen by everyone`() {
        assertEquals(FolderAudience(own = null, inherited = FeedAudience.Everyone, inheritedFrom = null), settings.audienceOf("Garten"))
        assertFalse(settings.audienceOf("").narrowed)
    }

    @Test
    fun `a folder has its own setting, and its subfolders inherit it`() {
        val orga = settings.audienceOf("Orga")
        assertEquals(FeedAudience.Only(listOf("a1", "a2")), orga.own)
        assertEquals(FeedAudience.Everyone, orga.inherited)

        val team = settings.audienceOf("Orga/Team")
        assertEquals(null, team.own)
        assertEquals(FeedAudience.Only(listOf("a1", "a2")), team.effective)
        assertEquals("Orga", team.inheritedFrom)
        assertTrue(team.narrowed)
    }

    @Test
    fun `the nearest setting wins, so everyone below a narrowed folder opens it up again`() {
        val public = settings.audienceOf("Orga/Team/Public")
        assertEquals(FeedAudience.Everyone, public.own)
        assertFalse(public.narrowed)

        val below = settings.audienceOf("Orga/Team/Public/Fotos")
        assertEquals("Orga/Team/Public", below.inheritedFrom)
        assertFalse(below.narrowed)
    }

    @Test
    fun `only whole folder names match, not the start of a name`() {
        assertFalse(settings.audienceOf("Organisation").narrowed)
    }

    @Test
    fun `an audience of only accounts that are gone counts as everyone, as on the server`() {
        assertTrue(settings.audienceOf("Orga/Team", active = setOf("a2", "a3")).narrowed)
        assertFalse(settings.audienceOf("Orga/Team", active = setOf("a3")).narrowed)
        // a reader gets no accounts, and so can not tell
        assertTrue(settings.audienceOf("Orga/Team", active = null).narrowed)
    }

    @Test
    fun `an empty audience is nobody, and stays nobody for a subfolder`() {
        val nobody = listOf(FeedAudienceModel("s-secret", "Secret", accountIds = emptyList()))
        assertEquals(FeedAudience.Only(emptyList()), nobody.audienceOf("Secret", active = setOf("a1")).own)
        assertEquals(FeedAudience.Only(emptyList()), nobody.audienceOf("Secret/Inner", active = setOf("a1")).effective)
    }

    private val withPages = FeedAudiencesModel(
        audiences = settings,
        accounts = listOf("a1", "a2", "a3").map { FeedAuthorModel(accountId = it, username = it, displayName = it, color = "#1971c2") },
        documents = listOf(
            FeedDocumentAudienceModel("d-plan", "Orga/Plan.md", accountIds = listOf("a3")),
            FeedDocumentAudienceModel("d-open", "Orga/Team/Open.md", everyone = true),
            FeedDocumentAudienceModel("d-secret", "Secret.md", accountIds = emptyList()),
        ),
    )

    @Test
    fun `the own setting of a page comes before the one of its folder`() {
        val plan = withPages.audienceOfItem("Orga/Plan.md", page = true)
        assertEquals(FeedAudience.Only(listOf("a3")), plan.own)
        assertEquals(FeedAudience.Only(listOf("a1", "a2")), plan.inherited)
        assertEquals("Orga", plan.inheritedFrom)
        assertEquals(FeedAudience.Only(listOf("a3")), plan.effective)
    }

    @Test
    fun `a page without a setting follows the nearest folder, and names it`() {
        val notes = withPages.audienceOfItem("Orga/Team/Notes.md", page = true)
        assertEquals(null, notes.own)
        assertEquals(FeedAudience.Only(listOf("a1", "a2")), notes.effective)
        assertEquals("Orga", notes.inheritedFrom)
        assertTrue(notes.narrowed)

        val top = withPages.audienceOfItem("Garten.md", page = true)
        assertEquals(FolderAudience(own = null, inherited = FeedAudience.Everyone, inheritedFrom = null), top)
    }

    @Test
    fun `a page of its own for everyone is its own setting, even below a narrowed folder`() {
        val open = withPages.audienceOfItem("Orga/Team/Open.md", page = true)
        assertEquals(FeedAudience.Everyone, open.own)
        assertFalse(open.narrowed)
    }

    @Test
    fun `an empty page setting is nobody, not everyone`() {
        assertEquals(FeedAudience.Only(emptyList()), withPages.audienceOfItem("Secret.md", page = true).own)
    }

    @Test
    fun `a folder does not take the setting of a page with the same path`() {
        val docs = withPages.copy(documents = listOf(FeedDocumentAudienceModel("d-x", "Garten", accountIds = listOf("a1"))))
        assertEquals(null, docs.audienceOfItem("Garten", page = false).own)
    }

    @Test
    fun `a setting of the root is inherited from the empty path, by folders and pages`() {
        val root = withPages.copy(audiences = listOf(FeedAudienceModel("root", "", accountIds = listOf("a1"))))
        assertEquals("", root.audienceOfItem("Garten", page = false).inheritedFrom)
        assertEquals("", root.audienceOfItem("Garten/Beet.md", page = true).inheritedFrom)
        assertEquals("", root.audienceOfItem("Notes.md", page = true).inheritedFrom)
    }

    @Test
    fun `the bar of a page shows its own setting, also one for everyone`() {
        val own = withPages.audienceOfItem("Orga/Team/Open.md", page = true)
        assertEquals(FeedAudience.Everyone, pageBarAudience(own, pagesSupported = true, sheetOpen = false))
    }

    @Test
    fun `the bar of a page shows a restriction it inherits`() {
        val notes = withPages.audienceOfItem("Orga/Team/Notes.md", page = true)
        assertEquals(FeedAudience.Only(listOf("a1", "a2")), pageBarAudience(notes, pagesSupported = true, sheetOpen = false))
    }

    @Test
    fun `the bar of a plain page shows nothing, except while its sheet is open`() {
        val plain = withPages.audienceOfItem("Garten.md", page = true)
        assertEquals(null, pageBarAudience(plain, pagesSupported = true, sheetOpen = false))
        assertEquals(FeedAudience.Everyone, pageBarAudience(plain, pagesSupported = true, sheetOpen = true))
    }

    @Test
    fun `the bar shows nothing on a server without page settings, even below a restricted folder`() {
        val notes = withPages.audienceOfItem("Orga/Team/Notes.md", page = true)
        assertEquals(null, pageBarAudience(notes, pagesSupported = false, sheetOpen = false))
        assertEquals(null, pageBarAudience(null, pagesSupported = true, sheetOpen = true))
    }
}
