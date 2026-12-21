package de.markusressel.mkdocseditor.feature.print.domain

import de.markusressel.mkdocseditor.feature.editor.ui.compose.preview.PreviewResourceLoader
import org.json.JSONObject

/**
 * A page, ready to go into the print template (`docs/pdf.md` of the backend, section 5)
 *
 * @param text the markdown of the page
 * @param sectionPath the folder of the page (`a/b`, empty for the root), which its relative image paths start from
 * @param title the page name as the lists show it; it heads the print, goes into the footer and names the job
 * @param fileName the file name of the page without `.md`, for a job name when the title has no usable letters
 * @param pagePath the path of the page in the wiki (`a/b/page.md`), which its relative links start from
 * @param changed the last change, ISO 8601, null if unknown
 * @param url the published address of the page, null without a wiki address in the server settings
 * @param wikiUrl the published address of the wiki: links to other pages point there
 * @param resourceLoader the images and stills of 3D models of the page
 * @param resources closed when the print has ended
 */
internal class PrintPage(
    val text: String,
    val sectionPath: String,
    val title: String,
    val fileName: String,
    val pagePath: String,
    val changed: String?,
    val url: String?,
    val wikiUrl: String?,
    val resourceLoader: PreviewResourceLoader,
    private val resources: AutoCloseable,
) : AutoCloseable {
    /** the name of the print job, which "Save as PDF" proposes as the file name */
    val jobName: String get() = printJobName(title, fileName)

    /** the options of `prepareForPrint` in the renderer, as JSON for `print.js` */
    fun optionsJson(): String {
        val header = JSONObject()
            .put("title", title)
            .put("path", pagePath)
        changed?.let { header.put("changed", it) }
        url?.let { header.put("url", it) }
        val options = JSONObject()
            .put("header", header)
            .put("pagePath", pagePath)
        wikiUrl?.let { options.put("wikiUrl", it) }
        return options.toString()
    }

    override fun toString() = "PrintPage($pagePath)"

    override fun close() = resources.close()
}

/** the characters that file systems or the save dialog do not take in a file name */
private val UNSAFE_FILE_NAME_CHARACTERS = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+")

/** longer names are cut, far below the 255 bytes of a file name, with room for `.pdf` */
private const val MAX_JOB_NAME_LENGTH = 100

/**
 * The name of the print job: the page title, so that "Save as PDF" proposes `<title>.pdf`. Characters a file name can
 * not have become a space; a title without anything left takes the file name of the page.
 */
internal fun printJobName(title: String, fileName: String): String {
    fun clean(name: String) = name.replace(UNSAFE_FILE_NAME_CHARACTERS, " ")
        .replace(Regex("\\s+"), " ")
        .trim()
        .trim('.')
        .trim()
        .take(MAX_JOB_NAME_LENGTH)
        .trim()
    return clean(title).ifEmpty { clean(fileName) }.ifEmpty { "page" }
}

/**
 * The text that is printed: what the editor shows when printing from it (the stored copies follow the typing with a
 * delay), else the local Automerge copy, else the stored text. Each is only read when the one before is missing.
 *
 * @return null if the device has no text of the page
 */
internal inline fun printText(live: String?, automerge: () -> String?, stored: () -> String?): String? =
    live ?: automerge() ?: stored()

/** The paper a print starts with; the system dialog can change it */
internal enum class PaperSize { A4, LETTER }

/** the countries that use US Letter, as in the paper sizes of CLDR; everywhere else A4 */
private val LETTER_COUNTRIES = setOf("US", "CA", "MX", "BZ", "CL", "CO", "CR", "GT", "NI", "PA", "PH", "PR", "SV", "VE")

/** @param country the country of the device locale, ISO 3166 (`DE`, `US`), empty or null if unknown */
internal fun paperSizeFor(country: String?): PaperSize =
    if (country?.uppercase() in LETTER_COUNTRIES) PaperSize.LETTER else PaperSize.A4
