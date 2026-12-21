package de.markusressel.mkdocseditor.feature.print.domain

import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PrintImagesTest {

    private fun resource(name: String, filesize: Long = 5_000_000, thumbnail: Boolean? = true) =
        ResourceData(entityId = 1, id = "r1", name = name, filesize = filesize, modtime = Date(0), isOfflineAvailable = false, thumbnail = thumbnail)

    @Test
    fun `a large photo with a thumbnail prints as the thumbnail`() {
        assertTrue(printsAsThumbnail(resource("garden.jpg")))
        assertTrue(printsAsThumbnail(resource("garden.WEBP")))
    }

    @Test
    fun `a small photo prints as it is`() {
        assertFalse(printsAsThumbnail(resource("garden.jpg", filesize = 800_000)))
    }

    @Test
    fun `line art prints as it is, it would be illegible at 1024 px`() {
        assertFalse(printsAsThumbnail(resource("floor-plan.png")))
        assertFalse(printsAsThumbnail(resource("animation.gif")))
        assertFalse(printsAsThumbnail(resource("diagram.svg", thumbnail = null)))
    }

    @Test
    fun `a file without a thumbnail prints as it is`() {
        assertFalse(printsAsThumbnail(resource("garden.jpg", thumbnail = false)))
    }

    @Test
    fun `before the tree says which files have a thumbnail, photos are told by their extension`() {
        assertTrue(printsAsThumbnail(resource("garden.jpeg", thumbnail = null)))
        assertTrue(printsAsThumbnail(resource("garden.webp", thumbnail = null)))
        assertFalse(printsAsThumbnail(resource("scan.tiff", thumbnail = null)))
        // the backend makes no thumbnails of HEIC
        assertFalse(printsAsThumbnail(resource("garden.heic", thumbnail = null)))
    }

    @Test
    fun `a folder print takes the thumbnail of photos of any size, still not of line art`() {
        assertTrue(printsAsThumbnail(resource("garden.jpg", filesize = 800_000), PrintKind.FOLDER))
        assertFalse(printsAsThumbnail(resource("floor-plan.png", filesize = 800_000), PrintKind.FOLDER))
    }
}
