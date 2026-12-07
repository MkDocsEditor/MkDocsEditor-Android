package de.markusressel.mkdocseditor.feature.dashboard

import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedAudience
import de.markusressel.mkdocseditor.feature.dashboard.domain.FolderAudience
import de.markusressel.mkdocseditor.feature.dashboard.domain.audienceOf
import de.markusressel.mkdocsrestclient.dashboard.FeedAudienceModel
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
}
