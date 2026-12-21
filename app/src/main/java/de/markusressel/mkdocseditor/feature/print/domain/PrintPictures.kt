package de.markusressel.mkdocseditor.feature.print.domain

import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData

/** a picture for the print, with its type when the bytes tell it */
internal class PrintPicture(val bytes: ByteArray, val mimeType: String?)

/**
 * Where the pictures of a print come from (`docs/pdf.md` of the backend, section 4, "Image size"): photos as their
 * 1024 px thumbnail ([printsAsThumbnail]), 3D models as a still of the same size, both falling back to what the
 * preview shows. Nothing loads after a switch of the server, so a print never mixes two servers.
 *
 * @param thumbnail a thumbnail of the server, null if it has none or is out of reach
 * @param inMemory the original if the preview holds it already
 * @param original the original, from the server or the offline copy
 * @param previewStill the small still of a 3D model that the preview shows
 * @param sameServer whether the server of the print is still the selected one
 * @param kind a folder print takes the thumbnail of every photo, also when the preview holds the original
 */
internal class PrintPictures(
    private val thumbnail: suspend (resource: ResourceData, size: Int) -> ByteArray?,
    private val inMemory: (resource: ResourceData) -> ByteArray?,
    private val original: suspend (resource: ResourceData) -> ByteArray?,
    private val previewStill: suspend (resource: ResourceData) -> ByteArray?,
    private val sameServer: suspend () -> Boolean,
    private val kind: PrintKind = PrintKind.PAGE,
) {
    /** an image of the wiki; null if there is none */
    suspend fun image(resource: ResourceData): PrintPicture? {
        if (!sameServer()) return null
        val asThumbnail = printsAsThumbnail(resource, kind)
        // a folder holds all its photos in one WebView: small ones too, and not the original the preview has
        if (asThumbnail && kind == PrintKind.FOLDER) {
            thumbnail(resource, PRINT_THUMBNAIL_SIZE_PX)?.let { return PrintPicture(it, imageTypeOf(it)) }
        }
        // the copy the preview has already: no download, and the best quality
        inMemory(resource)?.let { return PrintPicture(it, null) }
        if (asThumbnail && kind == PrintKind.PAGE) {
            // offline, the stored original
            thumbnail(resource, PRINT_THUMBNAIL_SIZE_PX)?.let { return PrintPicture(it, imageTypeOf(it)) }
        }
        return original(resource)?.let { PrintPicture(it, null) }
    }

    /** the still of a 3D model; null if there is none */
    suspend fun still(resource: ResourceData): ByteArray? {
        if (!sameServer()) return null
        if (resource.thumbnail != false) thumbnail(resource, PRINT_THUMBNAIL_SIZE_PX)?.let { return it }
        return previewStill(resource)
    }
}

/**
 * The type of a thumbnail of the backend from its first bytes: JPEG, or PNG for an image with transparency
 *
 * @return null for anything else
 */
internal fun imageTypeOf(bytes: ByteArray): String? = when {
    bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(PNG_SIGNATURE) -> "image/png"
    bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() -> "image/jpeg"
    else -> null
}

private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
