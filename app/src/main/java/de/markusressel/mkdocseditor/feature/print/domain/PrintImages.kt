package de.markusressel.mkdocseditor.feature.print.domain

import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData

/** the largest thumbnail of the backend: about 150 dpi across the text width of A4 */
internal const val PRINT_THUMBNAIL_SIZE_PX = 1024

/** smaller photos print as they are: their thumbnail would save little */
private const val PRINT_THUMBNAIL_MIN_BYTES = 1024L * 1024

/** mostly line art (floor plans, screenshots), which becomes illegible at 1024 px; SVG has no thumbnail */
private val LINE_ART_EXTENSIONS = setOf("png", "gif", "svg")

/**
 * the photos of a tree that does not say yet which files have a thumbnail (stored before the app knew the field). Not
 * HEIC: the backend makes no thumbnails of it, and the WebView can't show it.
 */
private val PHOTO_EXTENSIONS = setOf("jpg", "jpeg", "webp")

/** what a print is of: the pictures of a folder all go into one WebView */
internal enum class PrintKind { PAGE, FOLDER }

/**
 * Whether an image prints as its 1024 px thumbnail instead of the original (`docs/pdf.md` of the backend, section 4,
 * "Image size"): photos larger than 1 MB, in a folder print photos of any size (section 7). Full size photos would
 * take gigabytes of memory and make huge PDFs.
 */
internal fun printsAsThumbnail(resource: ResourceData, kind: PrintKind = PrintKind.PAGE): Boolean {
    if (kind == PrintKind.PAGE && resource.filesize <= PRINT_THUMBNAIL_MIN_BYTES) return false
    val extension = resource.name.substringAfterLast('.', "").lowercase()
    if (extension in LINE_ART_EXTENSIONS) return false
    return resource.thumbnail ?: (extension in PHOTO_EXTENSIONS)
}
