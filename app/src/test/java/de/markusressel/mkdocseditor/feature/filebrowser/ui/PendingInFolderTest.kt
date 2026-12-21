package de.markusressel.mkdocseditor.feature.filebrowser.ui

import de.markusressel.mkdocseditor.feature.editor.resourceData
import de.markusressel.mkdocseditor.feature.filebrowser.data.FolderContent
import de.markusressel.mkdocseditor.feature.filebrowser.data.SectionItem
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFile
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingState
import kotlin.test.Test
import kotlin.test.assertEquals

class PendingInFolderTest {

    private fun pending(path: String) = PendingFile(
        reservationId = path, path = path, own = false, state = PendingState.Waiting, size = 1, received = 0, mimeType = null,
    )

    private val state = UiState(
        currentSectionPath = listOf(SectionItem("root", "docs"), SectionItem("g", "garten")),
        pendingFiles = listOf(pending("top.jpg"), pending("garten/rose.jpg"), pending("garten/beet.jpg"), pending("garten/alt/x.jpg")),
    )

    @Test
    fun `the open folder lists the files on their way into it, not those it has already`() {
        val folder = FolderContent(sectionId = "g", resources = listOf(resourceData("b", "beet.jpg")))

        assertEquals(listOf("garten/rose.jpg"), state.pendingIn(folder).map { it.path })
    }

    @Test
    fun `the folder above, shown during the back gesture, lists its own`() {
        assertEquals(listOf("top.jpg"), state.pendingIn(FolderContent(sectionId = "root")).map { it.path })
    }

    @Test
    fun `a folder not on the path lists nothing`() {
        assertEquals(emptyList(), state.pendingIn(FolderContent(sectionId = "other")))
    }
}
