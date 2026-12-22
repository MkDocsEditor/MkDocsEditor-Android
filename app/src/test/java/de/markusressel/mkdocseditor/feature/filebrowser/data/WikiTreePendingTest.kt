package de.markusressel.mkdocseditor.feature.filebrowser.data

import de.markusressel.mkdocseditor.feature.editor.domain.imageGenerationOf
import de.markusressel.mkdocseditor.feature.editor.resourceData
import de.markusressel.mkdocseditor.feature.editor.sectionData
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFile
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

class WikiTreePendingTest {

    private val tree = WikiTree(
        sectionData("root", resources = listOf(resourceData("logo", "logo.png")), subsections = listOf(
            sectionData("garten", resources = listOf(resourceData("beet", "Beet.jpg"))),
        ))
    )

    private fun pending(path: String, id: String = path, own: Boolean = false) = PendingFile(
        reservationId = id, path = path, own = own, state = PendingState.Waiting, size = 10, received = 0, mimeType = "image/jpeg",
    )

    @Test
    fun `a file on its way shows in its folder and resolves like one the server has`() {
        val merged = tree.withPending(listOf(pending("garten/rose.jpg", id = "r1")))

        val item = merged.resolve(merged.root, "garten/rose.jpg") as? WikiItem.Resource
        assertNotNull(item)
        assertEquals("pending:r1", item.resource.id)
        assertEquals("r1", item.resource.pending?.reservationId)
        assertEquals(listOf("Beet.jpg", "rose.jpg"), merged.root.subsections.single().resources.map { it.name })
    }

    @Test
    fun `a file the tree has already, or whose folder is missing, is left out`() {
        val pending = listOf(pending("logo.png"), pending("garten/beet.jpg"), pending("keller/kiste.jpg"))

        val merged = tree.withPending(pending)

        assertEquals(listOf("logo.png"), merged.root.resources.map { it.name })
        assertEquals(listOf("Beet.jpg"), merged.root.subsections.single().resources.map { it.name })
        assertNull(merged.resolve(merged.root, "keller/kiste.jpg"))
    }

    @Test
    fun `an own file the server put elsewhere shows at both paths, where the tree has nothing`() {
        val renamed = pending("garten/rose-1.jpg", id = "r1", own = true).copy(requestedPath = "garten/rose.jpg")
        val merged = tree.withPending(listOf(renamed))

        assertEquals("r1", (merged.resolve(merged.root, "garten/rose.jpg") as WikiItem.Resource).resource.pending?.reservationId)
        assertEquals("r1", (merged.resolve(merged.root, "garten/rose-1.jpg") as WikiItem.Resource).resource.pending?.reservationId)

        // the tree wins at the requested path
        val taken = tree.withPending(listOf(renamed.copy(requestedPath = "garten/Beet.jpg")))
        assertNull((taken.resolve(taken.root, "garten/Beet.jpg") as WikiItem.Resource).resource.pending)
    }

    @Test
    fun `without files on their way the tree stays as it is`() {
        assertSame(tree, tree.withPending(emptyList()))
    }

    @Test
    fun `files on their way don't load the other images of the preview again`() = runTest {
        val plain = imageGenerationOf(flowOf(tree)).first()
        val merged = imageGenerationOf(flowOf(tree.withPending(listOf(pending("garten/rose.jpg"))))).first()

        assertEquals(plain, merged)
    }

    @Test
    fun `a new version of a file does not show next to it, also when the file moved meanwhile`() {
        val replace = pending("garten/Beet.jpg", own = true).copy(replaces = "beet")

        assertEquals(listOf("Beet.jpg"), tree.withPending(listOf(replace)).root.subsections.single().resources.map { it.name })
        assertEquals(
            listOf("Beet.jpg"),
            tree.withPending(listOf(replace.copy(path = "garten/alt.jpg"))).root.subsections.single().resources.map { it.name },
        )
    }
}
