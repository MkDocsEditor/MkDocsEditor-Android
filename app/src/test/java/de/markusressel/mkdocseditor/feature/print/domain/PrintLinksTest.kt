package de.markusressel.mkdocseditor.feature.print.domain

import de.markusressel.mkdocseditor.feature.editor.documentData
import de.markusressel.mkdocseditor.feature.editor.resourceData
import de.markusressel.mkdocseditor.feature.editor.sectionData
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import de.markusressel.mkdocseditor.feature.filebrowser.data.withPending
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFile
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingState
import kotlin.test.Test
import kotlin.test.assertEquals

class PrintLinksTest {

    private val tree = WikiTree(
        sectionData(
            "root",
            documents = listOf(documentData("d-index", "index")),
            subsections = listOf(
                sectionData(
                    "s-kitchen",
                    name = "Kitchen",
                    documents = listOf(documentData("d-pie", "Apple pie")),
                    resources = listOf(resourceData("r-pie", "pie.jpg")),
                ),
            ),
        )
    )

    @Test
    fun `pages and files link by their id, under the path the renderer asks for`() {
        val links = PrintLinks.of("https://wiki.example.com/", tree)

        assertEquals(
            mapOf(
                "index.md" to PrintLinkTarget("document", "d-index"),
                "Kitchen/Apple pie.md" to PrintLinkTarget("document", "d-pie"),
                "Kitchen/pie.jpg" to PrintLinkTarget("resource", "r-pie"),
            ),
            links.targets,
        )
    }

    @Test
    fun `a file on its way to the server has no page in the web client yet`() {
        val pending = PendingFile(
            reservationId = "x1", path = "Kitchen/new.jpg", own = true, state = PendingState.Waiting, size = 1, received = 0,
            mimeType = "image/jpeg",
        )

        val links = PrintLinks.of("https://wiki.example.com/", tree.withPending(listOf(pending)))

        assertEquals(null, links.targets["Kitchen/new.jpg"])
        assertEquals(3, links.targets.size)
    }

    @Test
    fun `without a web client nothing links`() {
        assertEquals(PrintLinks.NONE, PrintLinks.of(null, tree))
        assertEquals(PrintLinks.NONE, PrintLinks.of(" ", tree))
    }
}
