package de.markusressel.mkdocseditor.feature.resource

import de.markusressel.mkdocseditor.feature.resource.domain.Zoom
import kotlin.test.Test
import kotlin.test.assertEquals

class ZoomTest {

    private val view = Zoom.Size(1000f, 2000f)

    @Test
    fun `a pinch keeps the point under the fingers where it was`() {
        val zoomed = Zoom().transformed(centroidX = 200f, centroidY = -300f, panX = 0f, panY = 0f, factor = 2f, view = view)
        assertEquals(2f, zoomed.scale)
        // the point 200 px right of the center is now 400 px right of the center of the image, which moved 200 px left
        assertEquals(-200f, zoomed.offsetX)
        assertEquals(300f, zoomed.offsetY)
    }

    @Test
    fun `the image neither shrinks below the view nor moves past its edges`() {
        assertEquals(Zoom(), Zoom().transformed(0f, 0f, panX = 500f, panY = 500f, factor = 0.5f, view = view))

        val zoomed = Zoom(scale = 2f).transformed(0f, 0f, panX = 5000f, panY = -5000f, factor = 1f, view = view)
        assertEquals(Zoom(scale = 2f, offsetX = 500f, offsetY = -1000f), zoomed)

        assertEquals(Zoom.MAX_SCALE, Zoom(scale = 6f).transformed(0f, 0f, 0f, 0f, factor = 4f, view = view).scale)
    }

    @Test
    fun `a wide image moves no further than its own edges, and stays in the middle where it is lower than the view`() {
        // 1000 x 500 px fitted into 1000 x 2000: twice as large it is 2000 x 1000, still lower than the view
        val image = Zoom.Size(1000f, 500f)
        val zoomed = Zoom(scale = 2f).transformed(0f, 0f, panX = 5000f, panY = 5000f, factor = 1f, view = view, image = image)
        assertEquals(Zoom(scale = 2f, offsetX = 500f, offsetY = 0f), zoomed)
    }

    @Test
    fun `a double tap zooms in where it was and the next one shows the whole image again`() {
        val zoomed = Zoom().toggled(tapX = 100f, tapY = 0f, view = view)
        assertEquals(Zoom(scale = Zoom.DOUBLE_TAP_SCALE, offsetX = -200f, offsetY = 0f), zoomed)
        assertEquals(Zoom(), zoomed.toggled(0f, 0f, view))
    }
}
