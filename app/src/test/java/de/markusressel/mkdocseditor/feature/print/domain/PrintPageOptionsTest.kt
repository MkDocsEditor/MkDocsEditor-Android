package de.markusressel.mkdocseditor.feature.print.domain

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocseditor.feature.editor.ui.compose.preview.PreviewResourceLoader
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
class PrintPageOptionsTest {

    private var closed = false

    private fun page(changed: String? = "2026-12-20T10:00:00Z", url: String? = "https://wiki.example.com/kitchen/pie/", wikiUrl: String? = "https://wiki.example.com/") =
        PrintPage(
            documentId = "d1",
            text = "# Pie",
            sectionPath = "kitchen",
            title = "Apple \"pie\"",
            fileName = "pie",
            pagePath = "kitchen/pie.md",
            changed = changed,
            url = url,
            wikiUrl = wikiUrl,
            resourceLoader = PreviewResourceLoader { null },
            resources = AutoCloseable { closed = true },
        )

    @Test
    fun `the options carry the header, the wiki address and the path that relative links start from`() {
        val options = JSONObject(page().optionsJson())

        val header = options.getJSONObject("header")
        assertEquals("Apple \"pie\"", header.getString("title"))
        assertEquals("kitchen/pie.md", header.getString("path"))
        assertEquals("2026-12-20T10:00:00Z", header.getString("changed"))
        assertEquals("https://wiki.example.com/kitchen/pie/", header.getString("url"))
        assertEquals("kitchen/pie.md", options.getString("pagePath"))
        assertEquals("https://wiki.example.com/", options.getString("wikiUrl"))
    }

    @Test
    fun `what is not known is left out`() {
        val options = JSONObject(page(changed = null, url = null, wikiUrl = null).optionsJson())

        assertFalse(options.getJSONObject("header").has("changed"))
        assertFalse(options.getJSONObject("header").has("url"))
        // without it, links to other pages keep their text and lose their link
        assertFalse(options.has("wikiUrl"))
    }

    @Test
    fun `closing the page closes what loads its images`() {
        page().close()

        assertTrue(closed)
    }
}
