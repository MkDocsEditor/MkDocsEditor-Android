package de.markusressel.mkdocseditor.feature.filebrowser.ui

import de.markusressel.mkdocseditor.feature.dashboard.domain.FeedAudience
import de.markusressel.mkdocseditor.feature.filebrowser.data.SectionData
import de.markusressel.mkdocseditor.feature.filebrowser.data.SectionItem
import de.markusressel.mkdocsrestclient.dashboard.FeedAudienceModel
import de.markusressel.mkdocsrestclient.dashboard.FeedAudiencesModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FolderFeedAudienceTest {

    private val audiences = FeedAudiencesModel(
        audiences = listOf(
            FeedAudienceModel("s-orga", "Orga", accountIds = listOf("a1")),
            FeedAudienceModel("s-public", "Orga/Team/Public", everyone = true),
        ),
    )

    private fun inFolder(vararg names: String) = UiState(
        feedAudiences = audiences,
        currentSectionPath = listOf(SectionItem("root", "root")) + names.map { SectionItem("s-${it.lowercase()}", it) },
    )

    private fun section(name: String) = SectionData(0, "s-${name.lowercase()}", name, emptyList(), emptyList(), emptyList())

    @Test
    fun `the open folder is marked with its own audience and with an inherited one`() {
        assertEquals(FeedAudience.Only(listOf("a1")), inFolder("Orga").openFolderFeedAudience("s-orga"))
        assertEquals(FeedAudience.Only(listOf("a1")), inFolder("Orga", "Team").openFolderFeedAudience("s-team"))
        assertNull(inFolder("Orga", "Team", "Public").openFolderFeedAudience("s-public"))
        assertNull(inFolder().openFolderFeedAudience("root"))
    }

    @Test
    fun `the content of the folder that was open before is not marked`() {
        // while the next folder loads, the list still shows the last one
        assertNull(inFolder("Orga", "Team").openFolderFeedAudience("s-orga"))
    }

    @Test
    fun `the subfolders of the open folder are marked with what they inherit`() {
        assertEquals(FeedAudience.Only(listOf("a1")), inFolder("Orga").narrowedFeedAudience(section("Team")))
        assertNull(inFolder("Orga", "Team").narrowedFeedAudience(section("Public")))
        assertNull(inFolder().narrowedFeedAudience(section("Garten")))
    }
}
