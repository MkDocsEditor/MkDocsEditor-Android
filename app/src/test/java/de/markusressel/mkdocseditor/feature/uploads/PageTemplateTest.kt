package de.markusressel.mkdocseditor.feature.uploads

import com.squareup.moshi.Moshi
import de.markusressel.mkdocseditor.feature.uploads.domain.LinkDestinations
import de.markusressel.mkdocseditor.feature.uploads.domain.PageTemplate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PageTemplateTest {

    @Test
    fun `new pages start with the text the server would give them`() {
        val json = assertNotNull(javaClass.classLoader?.getResource("page-template.json")).readText()
        val fixture = Moshi.Builder().build().adapter(Any::class.java).fromJson(json) as Map<*, *>
        val cases = (fixture["cases"] as List<*>).map { it as Map<*, *> }

        assertTrue(cases.size > 10)
        cases.forEach { assertEquals(it["text"], PageTemplate.textOf(it["path"] as String), "${it["path"]}") }
    }

    @Test
    fun `the title is read back from the front matter`() {
        listOf("Rezept: Käse # 1.md", "it's.md", "true.md", "Waschmaschine.md").forEach { path ->
            assertEquals(path.removeSuffix(".md"), PageTemplate.titleIn(PageTemplate.textOf(path)))
        }
        assertNull(PageTemplate.titleIn("# No front matter\n"))
        assertNull(PageTemplate.titleIn("---\ntags: [a]\n---\ntitle: in the text\n"))
    }

    @Test
    fun `links to a path are found however they are written`() {
        val text = """
            [a](../garten/neue%20seite.md) and [b](<../garten/neue seite.md>), ![c](neu.png)
            [again](../garten/neue%20seite.md#oben) [other](neue%20seite.md)

            [ref]: ../garten/neue%20seite.md
        """.trimIndent()

        assertEquals(
            setOf("../garten/neue%20seite.md", "../garten/neue seite.md"),
            LinkDestinations.byTarget(listOf("haus/index.md"), text)["garten/neue seite.md"]!!.map { it.destination.substringBefore('#') }.toSet(),
        )
    }
}
