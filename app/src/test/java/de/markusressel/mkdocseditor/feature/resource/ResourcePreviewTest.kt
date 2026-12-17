package de.markusressel.mkdocseditor.feature.resource

import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTreeTest.Companion.res
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTreeTest.Companion.section
import de.markusressel.mkdocseditor.feature.resource.domain.PreviewKind
import de.markusressel.mkdocseditor.feature.resource.domain.ResourceLookup
import de.markusressel.mkdocseditor.feature.resource.domain.lookUpResource
import de.markusressel.mkdocseditor.feature.resource.domain.previewKindOf
import de.markusressel.mkdocseditor.feature.resource.domain.textPreviewOf
import de.markusressel.mkdocseditor.feature.resource.domain.version
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ResourcePreviewTest {

    @Test
    fun `each kind of file has its preview, video and audio have none`() {
        assertEquals(PreviewKind.Image, previewKindOf("Strand.JPG"))
        assertEquals(PreviewKind.Image, previewKindOf("dance.gif"))
        assertEquals(PreviewKind.Svg, previewKindOf("plan.svg"))
        assertEquals(PreviewKind.Pdf, previewKindOf("manual.pdf"))
        assertEquals(PreviewKind.Text, previewKindOf("data.csv"))
        assertEquals(PreviewKind.Model, previewKindOf("Halter.stl"))
        assertEquals(PreviewKind.Model, previewKindOf("halter.scad"))
        assertEquals(PreviewKind.None, previewKindOf("holiday.mp4"))
        assertEquals(PreviewKind.None, previewKindOf("song.mp3"))
        assertEquals(PreviewKind.None, previewKindOf("backup.zip"))
        assertEquals(PreviewKind.None, previewKindOf("README"))
    }

    @Test
    fun `a short text file is shown whole`() {
        val preview = textPreviewOf("Tomaten gießen\n".toByteArray())
        assertEquals("Tomaten gießen\n", preview.text)
        assertFalse(preview.truncated)
    }

    @Test
    fun `a long text file is cut at the limit, and never inside a character`() {
        // ß is two bytes, € three, 🌱 four: the limit falls into each of them
        for (character in listOf("ß", "€", "🌱")) {
            val bytes = ("ab$character").toByteArray()
            for (limit in 3 until bytes.size) {
                val preview = textPreviewOf(bytes + "rest".toByteArray(), maxBytes = limit)
                assertEquals("ab", preview.text, "$character cut after $limit bytes")
                assertTrue(preview.truncated)
            }
            assertEquals("ab$character", textPreviewOf(bytes + "rest".toByteArray(), maxBytes = bytes.size).text)
        }
    }

    @Test
    fun `bytes that are not UTF-8 show as replacement characters`() {
        val preview = textPreviewOf(byteArrayOf('a'.code.toByte(), 0xFF.toByte(), 'b'.code.toByte()))
        assertEquals("a�b", preview.text)
    }

    @Test
    fun `a replaced file has a new version, a renamed one keeps it`() {
        val file = res("r", "a.png").copy(filesize = 10, modtime = Date(1000))
        assertEquals(file.version(), file.copy(name = "b.png").version())
        assertNotEquals(file.version(), file.copy(filesize = 11).version())
        assertNotEquals(file.version(), file.copy(modtime = Date(2000)).version())
    }

    private val tree = WikiTree(
        section(
            "root", "root",
            subsections = listOf(section("s-u", "Urlaub", resources = listOf(res("r-strand", "Strand.png")))),
            resources = listOf(res("r-logo", "logo.png")),
        )
    )

    @Test
    fun `a file is found with its path and folder`() {
        val found = assertIs<ResourceLookup.Found>(lookUpResource(tree, "r-strand", fresh = false))
        assertEquals("Strand.png", found.resource.name)
        assertEquals("Urlaub/Strand.png", found.path)
        assertEquals("Urlaub", found.folder)
        assertEquals("", assertIs<ResourceLookup.Found>(lookUpResource(tree, "r-logo", fresh = false)).folder)
    }

    @Test
    fun `a file missing from a stored tree waits for the server, missing from its tree it moved or is gone`() {
        assertEquals(ResourceLookup.Pending, lookUpResource(null, "r-new", fresh = true))
        assertEquals(ResourceLookup.Pending, lookUpResource(tree, "r-new", fresh = false))
        assertEquals(ResourceLookup.Missing, lookUpResource(tree, "r-new", fresh = true))
    }
}
