package de.markusressel.mkdocseditor.feature.print.domain

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.markusressel.mkdocseditor.feature.editor.ui.compose.preview.PreviewResourceLoader
import de.markusressel.mkdocseditor.feature.filebrowser.data.DocumentData
import de.markusressel.mkdocseditor.feature.filebrowser.data.SectionData
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.Date
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Robolectric for org.json */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [36])
class FolderPrintTest {

    private fun doc(id: String, name: String = id, title: String? = null) =
        DocumentData(0, id, name, 0, Date(0), null, false, title = title)

    private fun section(id: String, name: String, documents: List<DocumentData> = emptyList(), subsections: List<SectionData> = emptyList()) =
        SectionData(0, id, name, subsections, documents, emptyList())

    private val kitchen = section(
        "s-kitchen", "Kitchen",
        documents = listOf(doc("d-soup", title = "Soup"), doc("d-kindex", "index"), doc("d-apple", title = "Apple pie")),
        subsections = listOf(
            section("s-tools", "tools", listOf(doc("d-knives", title = "Knives"))),
            section("s-baking", "Baking", listOf(doc("d-bread", title = "Bread"), doc("d-breadme", "README"))),
        ),
    )
    private val tree = WikiTree(section("root", "", subsections = listOf(kitchen)))

    @Test
    fun `the index page comes first, then the subfolders by name, then the pages by title`() {
        assertEquals(
            listOf("d-kindex", "d-breadme", "d-bread", "d-knives", "d-apple", "d-soup"),
            folderDocuments(tree, kitchen, recursive = true).map { it.id },
        )
    }

    @Test
    fun `without subfolders only the pages directly in the folder print`() {
        assertEquals(listOf("d-kindex", "d-apple", "d-soup"), folderDocuments(tree, kitchen, recursive = false).map { it.id })
    }

    private fun page(id: String, firstLevel: Boolean = true) =
        FolderPrintPage(doc(id), "# $id", PrintHeader(id, "Kitchen/$id.md"), firstLevel)

    private fun print(
        pages: List<FolderPrintPage>,
        unavailable: List<UnavailablePage> = emptyList(),
        allPages: Int = pages.size + unavailable.size,
        subfolders: Boolean = pages.any { !it.firstLevel },
        overPages: Boolean = allPages > FOLDER_PRINT_MAX_PAGES,
    ) = FolderPrint(
        sectionId = "s-kitchen",
        title = "Kitchen",
        folder = PrintHeader("Kitchen", "Kitchen", id = "s-kitchen"),
        pages = pages,
        unavailable = unavailable,
        allPages = allPages,
        subfolders = subfolders,
        overPages = overPages,
        links = PrintLinks("https://wiki.example/", mapOf("Garden/Beans.md" to PrintLinkTarget("document", "d-beans"))),
        resourceLoader = PreviewResourceLoader { null },
        resources = AutoCloseable {},
    )

    @Test
    fun `a folder within the limits prints whole`() {
        val plan = planFolderPrint(print(listOf(page("a"), page("b", firstLevel = false))), listOf(3, 4))

        assertEquals(listOf(0, 1), plan.printed)
        assertEquals(7, plan.images)
        assertNull(plan.limit)
    }

    @Test
    fun `over the page limit with subfolders only the first level was got, and it says how many there are`() {
        val plan = planFolderPrint(print(listOf(page("a"), page("b")), allPages = 80, subfolders = true), listOf(1, 1))

        assertEquals(listOf(0, 1), plan.printed)
        assertEquals(FolderPrintLimit.FirstLevel(pages = 80, images = null), plan.limit)
    }

    @Test
    fun `over the image limit with subfolders only the first level prints, and only its missing pages are listed`() {
        val pages = listOf(page("a"), page("b", firstLevel = false), page("c"))
        val unavailable = listOf(
            UnavailablePage("Top", UnavailableReason.OFFLINE, firstLevel = true),
            UnavailablePage("Deep", UnavailableReason.OFFLINE, firstLevel = false),
        )

        val plan = planFolderPrint(print(pages, unavailable), listOf(10, 200, 5))

        assertEquals(listOf(0, 2), plan.printed)
        assertEquals(15, plan.images)
        assertEquals(listOf("Top"), plan.unavailable.map { it.title })
        assertEquals(FolderPrintLimit.FirstLevel(pages = 5, images = 215), plan.limit)
    }

    @Test
    fun `a first level over the page limit by itself also warns that it is large`() {
        val pages = List(52) { page("p$it") }

        val plan = planFolderPrint(print(pages, allPages = 90, subfolders = true), List(52) { 0 })

        assertEquals(FolderPrintLimit.FirstLevel(pages = 90, images = null, large = FolderPrintLimit.Large(52, 0)), plan.limit)
    }

    @Test
    fun `a first level over the image limit by itself also warns that it is large`() {
        val pages = listOf(page("a"), page("b"))

        val plan = planFolderPrint(print(pages, allPages = 80, subfolders = true), listOf(160, 10))

        assertEquals(FolderPrintLimit.FirstLevel(pages = 80, images = null, large = FolderPrintLimit.Large(2, 170)), plan.limit)
    }

    @Test
    fun `a first level still over the image limit after leaving out the subfolders warns that it is large`() {
        val plan = planFolderPrint(print(listOf(page("a"), page("b", firstLevel = false))), listOf(151, 10))

        assertEquals(listOf(0), plan.printed)
        assertEquals(FolderPrintLimit.FirstLevel(pages = 2, images = 161, large = FolderPrintLimit.Large(1, 151)), plan.limit)
    }

    @Test
    fun `a folder without subfolders above a limit prints whole, with a warning`() {
        val plan = planFolderPrint(print(listOf(page("a"), page("b"))), listOf(100, 51))

        assertEquals(listOf(0, 1), plan.printed)
        assertEquals(FolderPrintLimit.Large(pages = 2, images = 151), plan.limit)
    }

    @Test
    fun `the options name the printed pages by their place, with their header`() {
        val options = JSONObject(print(listOf(page("a"), page("b"), page("c"))).optionsJson(listOf(0, 2)))

        assertEquals("Kitchen", options.getJSONObject("folder").getString("title"))
        assertEquals("s-kitchen", options.getJSONObject("folder").getString("id"))
        assertEquals("https://wiki.example/", options.getString("webClientUrl"))
        assertEquals("d-beans", options.getJSONObject("linkTargets").getJSONObject("Garden/Beans.md").getString("id"))
        val pages = options.getJSONArray("pages")
        assertEquals(2, pages.length())
        assertEquals(2, pages.getJSONObject(1).getInt("index"))
        assertEquals("Kitchen/c.md", pages.getJSONObject(1).getJSONObject("header").getString("path"))
    }

    @Test
    fun `the job is named after the folder`() {
        assertEquals("Kitchen", print(listOf(page("a"))).jobName)
    }
}
