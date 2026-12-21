package de.markusressel.mkdocseditor.feature.print.domain

import de.markusressel.mkdocseditor.feature.editor.ui.compose.preview.PreviewResourceLoader
import de.markusressel.mkdocseditor.feature.filebrowser.data.DocumentData
import de.markusressel.mkdocseditor.feature.filebrowser.data.SectionData
import de.markusressel.mkdocseditor.feature.filebrowser.data.WikiTree
import org.json.JSONArray
import org.json.JSONObject

/**
 * Above these, a folder print takes long and may fail: only the pages directly in the folder are offered then
 * (`docs/pdf.md` of the backend, section 7). Half of what the web client takes: the whole job lives in one WebView.
 */
internal const val FOLDER_PRINT_MAX_PAGES = 50
internal const val FOLDER_PRINT_MAX_IMAGES = 150

/**
 * The pages of a folder in the order they print: the folder's index page first, then as the file browser lists them
 * (subfolders by name, each the same way, then the pages by their title). Without [recursive], only the pages directly
 * in the folder.
 */
internal fun folderDocuments(tree: WikiTree, section: SectionData, recursive: Boolean): List<DocumentData> {
    val index = tree.indexOf(section)
    val others = section.documents.filter { it.id != index?.id }.sortedBy { it.shownTitle.lowercase() }
    val below = if (recursive) {
        section.subsections.sortedBy { it.name.lowercase() }.flatMap { folderDocuments(tree, it, recursive = true) }
    } else {
        emptyList()
    }
    return listOfNotNull(index) + below + others
}

/**
 * The header block above a printed page, or the head of the contents page of a folder (`PrintHeader` of the renderer)
 *
 * @param path the path in the wiki (`a/b/page.md`, `a/b` for a folder, empty for the whole wiki)
 * @param changed the last change, ISO 8601
 * @param id the page, or the folder for the head of the contents page: the header links to it in the web client
 */
internal data class PrintHeader(val title: String, val path: String, val changed: String? = null, val id: String? = null) {
    fun toJson(): JSONObject = JSONObject().put("title", title).put("path", path).apply {
        changed?.let { put("changed", it) }
        id?.let { put("id", it) }
    }
}

/**
 * A page of a folder print
 *
 * @param firstLevel whether it is directly in the folder, not in a subfolder
 */
internal class FolderPrintPage(val document: DocumentData, val text: String, val header: PrintHeader, val firstLevel: Boolean)

/** a page of a folder print there is no text of */
internal data class UnavailablePage(val title: String, val reason: UnavailableReason, val firstLevel: Boolean)

/**
 * A folder with the texts of its pages, ready to go into the print template (`docs/pdf.md` of the backend, section 7).
 * How many pictures the pages have is only known once the template rendered them ([planFolderPrint]).
 *
 * @param title the name of the folder, "Wiki" for the whole wiki
 * @param folder the head of the contents page
 * @param pages the pages with a text, in the order they print
 * @param unavailable the pages without one
 * @param allPages how many pages the folder has with its subfolders
 * @param subfolders whether some of them are in subfolders
 * @param overPages whether [allPages] is above [FOLDER_PRINT_MAX_PAGES]; with [subfolders], only the first level was
 * collected then
 * @param links where the headers and links to pages and files that are not printed go
 * @param resourceLoader the images and stills of 3D models of all pages, by their path from the top of the wiki
 * @param resources closed when the print has ended
 */
internal class FolderPrint(
    val sectionId: String,
    val title: String,
    val folder: PrintHeader,
    val pages: List<FolderPrintPage>,
    val unavailable: List<UnavailablePage>,
    val allPages: Int,
    val subfolders: Boolean,
    val overPages: Boolean,
    val links: PrintLinks,
    val resourceLoader: PreviewResourceLoader,
    private val resources: AutoCloseable,
) : AutoCloseable {
    /** the name of the print job, which "Save as PDF" proposes as the file name */
    val jobName: String get() = printJobName(title, folder.path.substringAfterLast('/'))

    /**
     * The options of `prepareFolderForPrint` for `print.js`: the folder, and the pages that are printed (by their place
     * in [pages]) with their header
     */
    fun optionsJson(printed: List<Int>): String {
        val list = JSONArray()
        printed.forEach { list.put(JSONObject().put("index", it).put("header", pages[it].header.toJson())) }
        val options = JSONObject()
            .put("folder", folder.toJson())
            .put("pages", list)
        links.putInto(options)
        return options.toString()
    }

    override fun toString() = "FolderPrint(${folder.path})"

    override fun close() = resources.close()
}

/** a print above the limits */
internal sealed interface FolderPrintLimit {
    /**
     * Only the pages directly in the folder print: with its subfolders it has [pages] pages, and [images] pictures if
     * they were counted (null when it was over the page limit, and the subfolders were not collected)
     *
     * @param large the first level alone is above a limit too
     */
    data class FirstLevel(val pages: Int, val images: Int?, val large: Large? = null) : FolderPrintLimit

    /** a folder without subfolders above a limit prints with a warning */
    data class Large(val pages: Int, val images: Int) : FolderPrintLimit
}

/**
 * What a folder print prints
 *
 * @param printed the pages, by their place in [FolderPrint.pages]
 * @param images how many pictures they have
 * @param unavailable the pages of the print there is no text of
 */
internal data class FolderPrintPlan(
    val printed: List<Int>,
    val images: Int,
    val unavailable: List<UnavailablePage>,
    val limit: FolderPrintLimit?,
)

/**
 * Applies the limits to a folder print, as the web client does: above the page limit with subfolders only the first
 * level was collected; above the image limit with subfolders only the first level prints; a folder without subfolders
 * prints whole, with a warning.
 *
 * @param images the pictures of each page of [FolderPrint.pages], as the template counted them
 */
internal fun planFolderPrint(print: FolderPrint, images: List<Int>): FolderPrintPlan {
    fun count(pages: List<Int>) = pages.sumOf { images.getOrElse(it) { 0 } }
    fun large(pages: Int, images: Int) =
        if (pages > FOLDER_PRINT_MAX_PAGES || images > FOLDER_PRINT_MAX_IMAGES) FolderPrintLimit.Large(pages, images) else null
    val all = print.pages.indices.toList()
    val total = count(all)
    val collected = print.pages.size + print.unavailable.size
    return when {
        print.overPages && print.subfolders -> FolderPrintPlan(
            printed = all,
            images = total,
            unavailable = print.unavailable,
            limit = FolderPrintLimit.FirstLevel(print.allPages, null, large(collected, total)),
        )
        total > FOLDER_PRINT_MAX_IMAGES && print.subfolders -> {
            val firstLevel = all.filter { print.pages[it].firstLevel }
            val unavailable = print.unavailable.filter { it.firstLevel }
            val firstLevelImages = count(firstLevel)
            FolderPrintPlan(
                printed = firstLevel,
                images = firstLevelImages,
                unavailable = unavailable,
                limit = FolderPrintLimit.FirstLevel(
                    pages = print.allPages,
                    images = total,
                    large = large(firstLevel.size + unavailable.size, firstLevelImages),
                ),
            )
        }
        print.overPages || total > FOLDER_PRINT_MAX_IMAGES ->
            FolderPrintPlan(all, total, print.unavailable, large(collected, total))
        else -> FolderPrintPlan(all, total, print.unavailable, null)
    }
}
