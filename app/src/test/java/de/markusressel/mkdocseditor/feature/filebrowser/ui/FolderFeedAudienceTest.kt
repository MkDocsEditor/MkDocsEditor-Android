package de.markusressel.mkdocseditor.feature.filebrowser.ui

import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedAudience
import de.markusressel.mkdocseditor.feature.filebrowser.data.DocumentData
import de.markusressel.mkdocseditor.feature.filebrowser.data.SectionData
import de.markusressel.mkdocseditor.feature.filebrowser.data.SectionItem
import de.markusressel.mkdocsrestclient.dashboard.FeedAudienceModel
import de.markusressel.mkdocsrestclient.dashboard.FeedAudiencesModel
import de.markusressel.mkdocsrestclient.dashboard.FeedDocumentAudienceModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FolderFeedAudienceTest {

    private val audiences = FeedAudiencesModel(
        audiences = listOf(
            FeedAudienceModel("s-orga", "Orga", accountIds = listOf("a1")),
            FeedAudienceModel("s-public", "Orga/Team/Public", everyone = true),
        ),
        documents = listOf(
            FeedDocumentAudienceModel("d-open", "Orga/Open.md", everyone = true),
            FeedDocumentAudienceModel("d-plan", "Orga/Team/Plan.md", accountIds = listOf("a2")),
        ),
    )

    private fun inFolder(vararg names: String) = UiState(
        feedAudiences = audiences,
        currentSectionPath = listOf(SectionItem("root", "root")) + names.map { SectionItem("s-${it.lowercase()}", it) },
    )

    private fun section(name: String) = SectionData(0, "s-${name.lowercase()}", name, emptyList(), emptyList(), emptyList())

    @Test
    fun `only a folder with a setting of its own is marked, not one that inherits it`() {
        assertEquals(FeedAudience.Only(listOf("a1")), inFolder("Orga").openFolderFeedAudience("s-orga"))
        assertNull(inFolder("Orga", "Team").openFolderFeedAudience("s-team"))
        assertEquals(FeedAudience.Everyone, inFolder("Orga", "Team", "Public").openFolderFeedAudience("s-public"))
        assertNull(inFolder().openFolderFeedAudience("root"))
    }

    @Test
    fun `the content of the folder that was open before is not marked`() {
        // while the next folder loads, the list still shows the last one
        assertNull(inFolder("Orga", "Team").openFolderFeedAudience("s-orga"))
    }

    @Test
    fun `only the subfolders with a setting of their own are marked`() {
        assertEquals(FeedAudience.Only(listOf("a1")), inFolder().ownFeedAudience(section("Orga")))
        assertNull(inFolder("Orga").ownFeedAudience(section("Team")))
        assertEquals(FeedAudience.Everyone, inFolder("Orga", "Team").ownFeedAudience(section("Public")))
        assertNull(inFolder().ownFeedAudience(section("Garten")))
    }

    private fun page(name: String) = DocumentData(0, "d-${name.lowercase()}", name, 0, java.util.Date(0), "", null, false)

    @Test
    fun `only the pages with a setting of their own are marked, also one for everyone`() {
        assertEquals(FeedAudience.Everyone, inFolder("Orga").ownFeedAudience(page("Open")))
        assertEquals(FeedAudience.Only(listOf("a2")), inFolder("Orga", "Team").ownFeedAudience(page("Plan")))
        // inherits from Orga
        assertNull(inFolder("Orga").ownFeedAudience(page("Notes")))
        // same name, other folder
        assertNull(inFolder().ownFeedAudience(page("Open")))
    }
}
