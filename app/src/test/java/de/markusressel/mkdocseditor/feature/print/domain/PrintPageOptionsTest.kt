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

    private val links = PrintLinks(
        "https://wiki.example.com/",
        mapOf("kitchen/cake.md" to PrintLinkTarget("document", "d2"), "kitchen/pie.jpg" to PrintLinkTarget("resource", "r1")),
    )

    private fun page(changed: String? = "2026-12-20T10:00:00Z", links: PrintLinks = this.links) =
        PrintPage(
            documentId = "d1",
            text = "# Pie",
            sectionPath = "kitchen",
            title = "Apple \"pie\"",
            fileName = "pie",
            pagePath = "kitchen/pie.md",
            changed = changed,
            links = links,
            resourceLoader = PreviewResourceLoader { null },
            resources = AutoCloseable { closed = true },
        )

    @Test
    fun `the options carry the header, the web client with the link targets and the path that relative links start from`() {
        val options = JSONObject(page().optionsJson())

        val header = options.getJSONObject("header")
        assertEquals("Apple \"pie\"", header.getString("title"))
        assertEquals("kitchen/pie.md", header.getString("path"))
        assertEquals("2026-12-20T10:00:00Z", header.getString("changed"))
        // the header links to <web client>/document/d1
        assertEquals("d1", header.getString("id"))
        assertEquals("kitchen/pie.md", options.getString("pagePath"))
        assertEquals("https://wiki.example.com/", options.getString("webClientUrl"))
        val targets = options.getJSONObject("linkTargets")
        assertEquals("document", targets.getJSONObject("kitchen/cake.md").getString("type"))
        assertEquals("r1", targets.getJSONObject("kitchen/pie.jpg").getString("id"))
    }

    @Test
    fun `what is not known is left out`() {
        val options = JSONObject(page(changed = null, links = PrintLinks.NONE).optionsJson())

        assertFalse(options.getJSONObject("header").has("changed"))
        // without a web client, the header and links to other pages keep their text and lose their link
        assertFalse(options.has("webClientUrl"))
        assertFalse(options.has("linkTargets"))
    }

    @Test
    fun `closing the page closes what loads its images`() {
        page().close()

        assertTrue(closed)
    }
}
