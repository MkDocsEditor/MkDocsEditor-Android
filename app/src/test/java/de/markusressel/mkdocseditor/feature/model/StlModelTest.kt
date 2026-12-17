package de.markusressel.mkdocseditor.feature.model

import de.markusressel.mkdocseditor.feature.model.domain.OrbitCamera
import de.markusressel.mkdocseditor.feature.model.domain.StlFormatException
import de.markusressel.mkdocseditor.feature.model.domain.StlParser
import de.markusressel.mkdocseditor.feature.model.domain.dimensionsOf
import de.markusressel.mkdocseditor.feature.model.domain.gridLines
import de.markusressel.mkdocseditor.feature.model.domain.isModel
import de.markusressel.mkdocseditor.feature.model.ui.compose.RequestedMesh
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class StlModelTest {

    /** a triangle in the xy plane, counterclockwise seen from +z, and one in the xz plane */
    private val triangles = listOf(
        floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f),
        floatArrayOf(0f, 0f, 0f, 0f, 0f, 2f, 1f, 0f, 0f),
    )

    private fun binary(header: String = "binary", normal: Float = 0f): ByteArray {
        val buffer = ByteBuffer.allocate(84 + 50 * triangles.size).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(header.toByteArray().copyOf(80))
        buffer.putInt(triangles.size)
        triangles.forEach { corners ->
            repeat(3) { buffer.putFloat(normal) }
            corners.forEach { buffer.putFloat(it) }
            buffer.putShort(0)
        }
        return buffer.array()
    }

    private val ascii = """
        solid test
          facet normal 0 0 0
            outer loop
              vertex 0 0 0
              vertex 1 0 0
              vertex 0 1 0
            endloop
          endfacet
          facet normal 0 0 0
            outer loop
              vertex 0 0 0
              vertex 0 0 2e0
              vertex 1 0 0
            endloop
          endfacet
        endsolid test
    """.trimIndent().toByteArray()

    private fun assertMesh(bytes: ByteArray) {
        val mesh = StlParser.parse(bytes)
        assertEquals(2, mesh.triangleCount)
        assertContentEquals(triangles[0] + triangles[1], mesh.positions)
        // computed from the corners, the file has zeros
        val normal = FloatArray(3)
        assertContentEquals(floatArrayOf(0f, 0f, 1f), normal.also { mesh.normalOf(0, it) })
        assertContentEquals(floatArrayOf(0f, 1f, 0f), normal.also { mesh.normalOf(1, it) })
        assertContentEquals(floatArrayOf(0f, 0f, 0f, 1f, 1f, 2f), mesh.bounds)
    }

    @Test
    fun `a binary STL`() = assertMesh(binary())

    @Test
    fun `a binary STL whose header starts with solid, as many programs write it`() = assertMesh(binary(header = "solid exported"))

    @Test
    fun `an ASCII STL`() = assertMesh(ascii)

    @Test
    fun `other files and too many triangles are refused`() {
        assertFailsWith<StlFormatException> { StlParser.parse("hello".toByteArray()) }
        assertFailsWith<StlFormatException> { StlParser.parse(binary().copyOf(84 + 50 + 10)) }
        assertFailsWith<StlFormatException> { StlParser.parse(binary(), maxTriangles = 1) }
        assertFailsWith<StlFormatException> { StlParser.parse(ascii, maxTriangles = 1) }
    }

    /** the point in normalized device coordinates, -1 to 1 on screen */
    private fun project(camera: OrbitCamera, x: Float, y: Float, z: Float, aspect: Float = 1f): FloatArray {
        val m = OrbitCamera.multiply(camera.projectionMatrix(aspect), camera.viewMatrix())
        val clip = FloatArray(4) { row -> m[row] * x + m[4 + row] * y + m[8 + row] * z + m[12 + row] }
        return floatArrayOf(clip[0] / clip[3], clip[1] / clip[3], clip[2] / clip[3])
    }

    private val bounds = floatArrayOf(10f, 20f, 0f, 110f, 70f, 40f)

    private fun corners() = (0 until 8).map { i ->
        floatArrayOf(bounds[if (i and 1 == 0) 0 else 3], bounds[if (i and 2 == 0) 1 else 4], bounds[if (i and 4 == 0) 2 else 5])
    }

    @Test
    fun `the framed model is on screen and in the depth range, also after turning it`() {
        val camera = OrbitCamera().apply { frame(bounds) }
        repeat(4) { turn ->
            corners().forEach { (x, y, z) ->
                val p = project(camera, x, y, z)
                assertTrue(p.all { abs(it) <= 1f }, "turn $turn: ${p.toList()}")
            }
            camera.rotate(dx = 300f, dy = 200f, viewHeight = 1000f)
        }
    }

    @Test
    fun `a larger new version keeps the view and is not cut off`() {
        val camera = OrbitCamera().apply { frame(bounds) }
        camera.rotate(dx = 300f, dy = 200f, viewHeight = 1000f)
        val yaw = camera.yaw
        val distance = camera.distance
        val larger = floatArrayOf(-40f, 20f, 0f, 160f, 70f, 40f)
        camera.refit(larger)
        assertEquals(yaw, camera.yaw)
        assertEquals(distance, camera.distance)
        val m = OrbitCamera.multiply(camera.projectionMatrix(1f), camera.viewMatrix())
        for (i in 0 until 8) {
            val (x, y, z) = floatArrayOf(larger[if (i and 1 == 0) 0 else 3], larger[if (i and 2 == 0) 1 else 4], larger[if (i and 4 == 0) 2 else 5])
            val clip = FloatArray(4) { row -> m[row] * x + m[4 + row] * y + m[8 + row] * z + m[12 + row] }
            assertTrue(abs(clip[2] / clip[3]) <= 1f, "corner $i is clipped")
        }
    }

    @Test
    fun `a much smaller new version brings the camera within the zoom limits`() {
        val camera = OrbitCamera().apply { frame(floatArrayOf(0f, 0f, 0f, 1000f, 1000f, 1000f)) }
        camera.refit(floatArrayOf(499f, 499f, 499f, 501f, 501f, 501f))
        assertTrue(camera.distance < 100f, "distance ${camera.distance}")
    }

    @Test
    fun `the viewer sends a mesh to the renderer only when it differs from the one asked for last`() {
        val first = StlParser.parse(binary())
        val second = StlParser.parse(binary())
        val requested = RequestedMesh(first)
        assertTrue(requested.request(second))
        // back to the first before the renderer took the second: it must go again
        assertTrue(requested.request(first))
        assertTrue(!requested.request(first))
    }

    @Test
    fun `on a narrow view the model fits the width`() {
        val camera = OrbitCamera().apply { frame(bounds, aspect = 0.4f) }
        corners().forEach { (x, y, z) ->
            val p = project(camera, x, y, z, aspect = 0.4f)
            assertTrue(p.all { abs(it) <= 1f }, p.toList().toString())
        }
    }

    @Test
    fun `the size of the model in millimeters, like the web client`() {
        assertEquals("100 × 50 × 40 mm", dimensionsOf(bounds))
        assertEquals("0.5 × 12.3 × 1 mm", dimensionsOf(floatArrayOf(0f, 0f, 0f, 0.5f, 12.34f, 1f)))
    }

    @Test
    fun `a grid of 10 mm squares under the model, wider squares for a large one`() {
        val lines = gridLines(bounds)
        // 1.5 times the larger side, 150 mm: 15 squares, 16 lines each way, at the bottom of the model
        assertEquals(16 * 2 * 6, lines.size)
        assertTrue((0 until lines.size / 3).all { lines[it * 3 + 2] == 0f })
        assertEquals(60f - 75f, lines[0])
        assertEquals(60f - 65f, lines[12])

        val large = gridLines(floatArrayOf(0f, 0f, 0f, 2000f, 10f, 10f))
        // 3000 mm would be 300 lines: 30 mm squares instead
        assertEquals(101 * 2 * 6, large.size)
        assertEquals(30f, large[12] - large[0])
    }

    @Test
    fun `models are STL files`() {
        assertTrue(isModel("Halter.STL"))
        assertTrue(!isModel("halter.stl.txt"))
    }

    @Test
    fun `the top of the model is up on screen, and the center in the middle`() {
        val camera = OrbitCamera().apply { frame(bounds) }
        val center = project(camera, 60f, 45f, 20f)
        assertTrue(abs(center[0]) < 1e-4f && abs(center[1]) < 1e-4f, center.toList().toString())
        assertTrue(project(camera, 60f, 45f, 40f)[1] > center[1])
    }

    @Test
    fun `panning moves the model with the fingers, and zooming has limits`() {
        val camera = OrbitCamera().apply { frame(bounds) }
        camera.pan(dx = 100f, dy = 0f, viewHeight = 1000f)
        assertTrue(project(camera, 60f, 45f, 20f)[0] > 0.05f, "the model moved right")

        val framed = camera.distance
        camera.zoom(2f)
        assertEquals(framed / 2, camera.distance, 1e-3f)
        repeat(50) { camera.zoom(10f) }
        assertTrue(camera.distance > 0f)
        repeat(50) { camera.zoom(0.1f) }
        assertTrue(camera.distance < framed * 100)
    }
}
