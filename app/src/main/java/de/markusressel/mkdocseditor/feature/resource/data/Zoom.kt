package de.markusressel.mkdocseditor.feature.resource.data

/**
 * How far an image is zoomed in and moved, as a scale around the center of its view and an offset in pixels. The image
 * never gets smaller than it fits the view, and its edges never move into the view, unless it is smaller than the view
 * there: then it stays in the middle.
 *
 * The sizes are the view and the image as it fits the view, unzoomed.
 */
internal data class Zoom(val scale: Float = 1f, val offsetX: Float = 0f, val offsetY: Float = 0f) {

    /**
     * @param centroidX where the fingers are, from the center of the view
     * @param factor how much the pinch zoomed
     * @param panX how far the fingers moved
     */
    fun transformed(
        centroidX: Float,
        centroidY: Float,
        panX: Float,
        panY: Float,
        factor: Float,
        view: Size,
        image: Size = view,
    ): Zoom {
        val newScale = (scale * factor).coerceIn(1f, MAX_SCALE)
        val applied = newScale / scale
        // the point under the fingers stays under them
        return Zoom(
            scale = newScale,
            offsetX = centroidX - (centroidX - offsetX) * applied + panX,
            offsetY = centroidY - (centroidY - offsetY) * applied + panY,
        ).clamped(view, image)
    }

    /** a double tap zooms in at [tapX], [tapY] (from the center), or back out to the whole image */
    fun toggled(tapX: Float, tapY: Float, view: Size, image: Size = view): Zoom =
        if (scale > 1f) Zoom() else transformed(tapX, tapY, 0f, 0f, DOUBLE_TAP_SCALE, view, image)

    /** this zoom for a view or an image of another size, as after a rotation or with full screen */
    fun clamped(view: Size, image: Size): Zoom {
        val maxX = ((image.width * scale - view.width) / 2f).coerceAtLeast(0f)
        val maxY = ((image.height * scale - view.height) / 2f).coerceAtLeast(0f)
        return copy(offsetX = offsetX.coerceIn(-maxX, maxX), offsetY = offsetY.coerceIn(-maxY, maxY))
    }

    data class Size(val width: Float, val height: Float)

    companion object {
        const val MAX_SCALE = 8f
        const val DOUBLE_TAP_SCALE = 3f
    }
}
