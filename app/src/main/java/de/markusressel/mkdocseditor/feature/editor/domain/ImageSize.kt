package de.markusressel.mkdocseditor.feature.editor.domain

import android.graphics.BitmapFactory
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData

/**
 * The widths offered for an inserted image, the same as in the web client ("Image size" in `docs/references.md` of the
 * backend). [Original] writes no width.
 */
internal enum class ImageSizePreset(val maxWidth: Int?) {
    Small(320),
    Medium(640),
    Large(960),
    Original(null),
    ;

    companion object {
        val DEFAULT = Medium

        /** @return the preset of [maxWidth], null for a custom width */
        fun of(maxWidth: Int?): ImageSizePreset? = entries.firstOrNull { it.maxWidth == maxWidth }
    }
}

/**
 * The `attr_list` that limits an image to [maxWidth], to put right after `![alt](dest)`: `{ width="640" }`, or an
 * empty string. A smaller image keeps its size, because a width would scale it up; an image whose width is not known
 * gets the limit anyway.
 *
 * @param maxWidth the chosen width, null for the original size
 * @param imageWidth the width of the image in pixels, null if it could not be read
 */
internal fun imageWidthAttribute(maxWidth: Int?, imageWidth: Int?): String =
    if (maxWidth == null || (imageWidth != null && imageWidth <= maxWidth)) "" else "{ width=\"$maxWidth\" }"

/** @return the width of the image in [bytes] from its header, null for SVG and other formats Android can't decode */
internal fun readImageWidth(bytes: ByteArray): Int? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    return bounds.outWidth.takeIf { it > 0 }
}

/** the width of an image of the wiki, null if it can not be read */
internal fun interface ImageWidthLoader {
    suspend fun load(resource: ResourceData): Int?
}
