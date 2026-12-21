package de.markusressel.mkdocseditor.feature.print.domain

import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import kotlinx.coroutines.test.runTest
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PrintPicturesTest {

    private val asked = mutableListOf<String>()
    private var thumbnails: Map<Int, ByteArray> = mapOf(1024 to JPEG)
    private var memory: ByteArray? = null
    private var originalBytes: ByteArray? = ORIGINAL
    private var previewStillBytes: ByteArray? = SMALL_STILL
    private var sameServer = true

    private val pictures = PrintPictures(
        thumbnail = { _, size -> asked += "thumbnail $size"; thumbnails[size] },
        inMemory = { memory },
        original = { asked += "original"; originalBytes },
        previewStill = { asked += "preview still"; previewStillBytes },
        sameServer = { sameServer },
    )

    private val folderPictures = PrintPictures(
        thumbnail = { _, size -> asked += "thumbnail $size"; thumbnails[size] },
        inMemory = { memory },
        original = { asked += "original"; originalBytes },
        previewStill = { asked += "preview still"; previewStillBytes },
        sameServer = { sameServer },
        kind = PrintKind.FOLDER,
    )

    @Test
    fun `a folder print takes the thumbnail of a small photo too, not the original the preview holds`() = runTest {
        memory = ORIGINAL

        val picture = folderPictures.image(resource("garden.jpg", filesize = 200_000))!!

        assertContentEquals(JPEG, picture.bytes)
        assertEquals(listOf("thumbnail 1024"), asked)
    }

    @Test
    fun `a folder print falls back to the original the preview holds without a thumbnail`() = runTest {
        memory = ORIGINAL
        thumbnails = emptyMap()

        assertContentEquals(ORIGINAL, folderPictures.image(resource("garden.jpg", filesize = 200_000))!!.bytes)
    }

    private fun resource(name: String, filesize: Long = 5_000_000, thumbnail: Boolean? = true) =
        ResourceData(entityId = 1, id = "r1", name = name, filesize = filesize, modtime = Date(0), isOfflineAvailable = false, thumbnail = thumbnail)

    @Test
    fun `a large photo prints as its 1024 px thumbnail, with the type of its bytes`() = runTest {
        val picture = pictures.image(resource("garden.jpg"))!!

        assertContentEquals(JPEG, picture.bytes)
        assertEquals("image/jpeg", picture.mimeType)
        assertEquals(listOf("thumbnail 1024"), asked)
    }

    @Test
    fun `a thumbnail with transparency is a PNG, whatever the file is called`() = runTest {
        thumbnails = mapOf(1024 to PNG)

        assertEquals("image/png", pictures.image(resource("garden.webp"))!!.mimeType)
    }

    @Test
    fun `the original the preview holds already wins, with no download and the best quality`() = runTest {
        memory = ORIGINAL

        assertContentEquals(ORIGINAL, pictures.image(resource("garden.jpg"))!!.bytes)
        assertEquals(emptyList(), asked)
    }

    @Test
    fun `without a thumbnail, offline, the original prints`() = runTest {
        thumbnails = emptyMap()

        val picture = pictures.image(resource("garden.jpg"))!!

        assertContentEquals(ORIGINAL, picture.bytes)
        // the type comes from the file name then
        assertNull(picture.mimeType)
        assertEquals(listOf("thumbnail 1024", "original"), asked)
    }

    @Test
    fun `line art and small photos print as they are`() = runTest {
        pictures.image(resource("floor-plan.png"))
        pictures.image(resource("small.jpg", filesize = 200_000))

        assertEquals(listOf("original", "original"), asked)
    }

    @Test
    fun `a 3D model prints as the 1024 px still, else the small one of the preview`() = runTest {
        thumbnails = mapOf(1024 to PNG)
        assertContentEquals(PNG, pictures.still(resource("part.stl")))

        thumbnails = emptyMap()
        assertContentEquals(SMALL_STILL, pictures.still(resource("part.stl")))
        assertEquals(listOf("thumbnail 1024", "thumbnail 1024", "preview still"), asked)
    }

    @Test
    fun `a model the server makes no still of is not asked for one`() = runTest {
        pictures.still(resource("part.scad", thumbnail = false))

        assertEquals(listOf("preview still"), asked)
    }

    @Test
    fun `after a switch of the server nothing loads`() = runTest {
        sameServer = false
        memory = ORIGINAL

        assertNull(pictures.image(resource("garden.jpg")))
        assertNull(pictures.still(resource("part.stl")))
        assertEquals(emptyList(), asked)
    }

    @Test
    fun `the type of a thumbnail comes from its first bytes`() {
        assertEquals("image/png", imageTypeOf(PNG))
        assertEquals("image/jpeg", imageTypeOf(JPEG))
        assertNull(imageTypeOf(byteArrayOf(1, 2, 3)))
        assertNull(imageTypeOf(ByteArray(0)))
    }

    private companion object {
        val JPEG = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2)
        val PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0)
        val ORIGINAL = byteArrayOf(9, 9, 9)
        val SMALL_STILL = byteArrayOf(7, 7)
    }
}
