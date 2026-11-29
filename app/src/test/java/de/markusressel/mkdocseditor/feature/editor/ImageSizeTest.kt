package de.markusressel.mkdocseditor.feature.editor

import de.markusressel.mkdocseditor.feature.editor.data.ImageSizeStore
import de.markusressel.mkdocseditor.feature.editor.domain.ImageSizePreset
import de.markusressel.mkdocseditor.feature.editor.domain.PickerMarkdown
import de.markusressel.mkdocseditor.feature.editor.domain.imageWidthAttribute
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiItem
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import de.markusressel.mkdocseditor.feature.search.InMemoryKeyValues
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ImageSizeTest {

    @Test
    fun `a width is written only for an image wider than the limit, or of unknown width`() {
        assertEquals("{ width=\"640\" }", imageWidthAttribute(maxWidth = 640, imageWidth = 1000))
        assertEquals("", imageWidthAttribute(maxWidth = 640, imageWidth = 640))
        assertEquals("", imageWidthAttribute(maxWidth = 640, imageWidth = 200))
        assertEquals("{ width=\"640\" }", imageWidthAttribute(maxWidth = 640, imageWidth = null))
        assertEquals("", imageWidthAttribute(maxWidth = null, imageWidth = 4000))
    }

    @Test
    fun `the sizes are those of the web client, and medium is the default`() {
        assertEquals(listOf(320, 640, 960, null), ImageSizePreset.entries.map { it.maxWidth })
        assertEquals(640, ImageSizePreset.DEFAULT.maxWidth)
        assertNull(ImageSizePreset.of(500))
    }

    private val images = sectionData("images", resources = listOf(resourceData("r-a", "a.png"), resourceData("r-pdf", "b.pdf")))
    private val page = documentData("page")
    private val tree = WikiTree(sectionData("root", subsections = listOf(images), documents = listOf(page)))

    @Test
    fun `the width follows the destination of an image, and never a link`() {
        val image = WikiItem.Resource(images.resources[0])
        val pdf = WikiItem.Resource(images.resources[1])

        assertEquals("![a](images/a.png){ width=\"320\" }", PickerMarkdown.markdownLink(tree, "page.md", image, maxWidth = 320, imageWidth = 1000))
        assertEquals("![a](images/a.png)", PickerMarkdown.markdownLink(tree, "page.md", image, maxWidth = 320, imageWidth = 300))
        assertEquals("[a.png](images/a.png)", PickerMarkdown.markdownLink(tree, "page.md", image, asLink = true, maxWidth = 320))
        assertEquals("[b.pdf](images/b.pdf)", PickerMarkdown.markdownLink(tree, "page.md", pdf, maxWidth = 320))
    }

    @Test
    fun `an image from the web always gets the limit, its width is not known`() {
        assertEquals("![cat.png](https://example.com/cat.png){ width=\"640\" }", PickerMarkdown.webImage("https://example.com/cat.png", "", 640))
        assertEquals("![cat.png](https://example.com/cat.png)", PickerMarkdown.webImage("https://example.com/cat.png", "", null))
    }

    @Test
    fun `the device remembers the last size, medium at first`() {
        val values = InMemoryKeyValues()
        assertEquals(640, ImageSizeStore(values).load())

        ImageSizeStore(values).save(null)
        assertNull(ImageSizeStore(values).load())

        ImageSizeStore(values).save(500)
        assertEquals(500, ImageSizeStore(values).load())

        values.put("max_width", "nonsense")
        assertEquals(640, ImageSizeStore(values).load())
    }
}
