package de.markusressel.mkdocseditor.feature.model.domain

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.NumberFormat
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * A 3D model by its name: an STL file, or an OpenSCAD file the server renders to STL. Older backends tell them apart
 * only by their names.
 */
internal fun isModel(name: String): Boolean = isStl(name) || isOpenScad(name)

internal fun isStl(name: String): Boolean = name.endsWith(".stl", ignoreCase = true)

/** an OpenSCAD file: its model comes from the server, see `getResourceModel` */
internal fun isOpenScad(name: String): Boolean = name.endsWith(".scad", ignoreCase = true)

/** a larger model is not shown: it would take too much memory, offered for download instead (as in the web client) */
internal const val MAX_MODEL_BYTES = 50L * 1024 * 1024

/** a binary STL of [MAX_MODEL_BYTES] */
internal const val MAX_MODEL_TRIANGLES = ((MAX_MODEL_BYTES - 84) / 50).toInt()

/**
 * The triangles of a 3D model. A large model has a million of them, so it only keeps the corners; the normals for the
 * flat shading come from them, see [normalOf].
 *
 * @param positions x, y, z of each corner, 9 floats per triangle
 */
internal class StlMesh(val positions: FloatArray) {
    val triangleCount: Int get() = positions.size / 9

    /** the normal of triangle [triangle] into [out], from the order of its corners (counterclockwise from outside) */
    fun normalOf(triangle: Int, out: FloatArray) = StlParser.normalOf(positions, triangle * 9, out)

    /** the smallest box around all corners: min x, y, z, then max x, y, z; zeros without triangles */
    val bounds: FloatArray by lazy {
        if (positions.isEmpty()) return@lazy FloatArray(6)
        val box = floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        for (i in positions.indices) {
            val axis = i % 3
            box[axis] = minOf(box[axis], positions[i])
            box[axis + 3] = maxOf(box[axis + 3], positions[i])
        }
        box
    }
}

internal class StlFormatException(message: String) : Exception(message)

/**
 * Reads STL, binary or ASCII. The normals in the file are ignored, many programs write zeros there; they are computed
 * from the corners instead.
 */
internal object StlParser {

    private const val HEADER_BYTES = 80
    private const val TRIANGLE_BYTES = 50

    /** @throws StlFormatException when [bytes] is no STL, or more than [maxTriangles] triangles */
    fun parse(bytes: ByteArray, maxTriangles: Int = Int.MAX_VALUE): StlMesh {
        // a binary file may start with "solid" too, its size tells it apart
        val binaryCount = binaryTriangleCount(bytes)
        return if (binaryCount != null) parseBinary(bytes, binaryCount, maxTriangles) else parseAscii(bytes, maxTriangles)
    }

    private fun binaryTriangleCount(bytes: ByteArray): Int? {
        if (bytes.size < HEADER_BYTES + 4) return null
        val count = ByteBuffer.wrap(bytes, HEADER_BYTES, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
        return count.toInt().takeIf { HEADER_BYTES + 4 + count * TRIANGLE_BYTES == bytes.size.toLong() }
    }

    private fun parseBinary(bytes: ByteArray, count: Int, maxTriangles: Int): StlMesh {
        if (count > maxTriangles) throw StlFormatException("$count triangles")
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val positions = FloatArray(count * 9)
        for (t in 0 until count) {
            // the normal comes first, 12 bytes
            buffer.position(HEADER_BYTES + 4 + t * TRIANGLE_BYTES + 12)
            for (i in 0 until 9) positions[t * 9 + i] = buffer.float
        }
        return StlMesh(positions)
    }

    private fun parseAscii(bytes: ByteArray, maxTriangles: Int): StlMesh {
        val text = bytes.toString(Charsets.US_ASCII)
        if (!text.trimStart().startsWith("solid", ignoreCase = true)) throw StlFormatException("neither binary nor ASCII STL")
        var corners = FloatArray(9 * 1024)
        var size = 0
        val whitespace = Regex("\\s+")
        text.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (!trimmed.startsWith("vertex", ignoreCase = true)) return@forEach
            val parts = trimmed.split(whitespace)
            if (parts.size != 4) throw StlFormatException("bad vertex: $trimmed")
            if (size + 3 > maxTriangles.toLong() * 9) throw StlFormatException("more than $maxTriangles triangles")
            if (size + 3 > corners.size) corners = corners.copyOf(corners.size * 2)
            for (i in 1..3) corners[size++] = parts[i].toFloatOrNull() ?: throw StlFormatException("bad vertex: $trimmed")
        }
        if (size % 9 != 0) throw StlFormatException("a facet without three vertices")
        return StlMesh(corners.copyOf(size))
    }

    /** the normal of the triangle whose corners start at [offset] into [out], zeros for a triangle without area */
    internal fun normalOf(positions: FloatArray, offset: Int, out: FloatArray) {
        val o = offset
        val ux = positions[o + 3] - positions[o]
        val uy = positions[o + 4] - positions[o + 1]
        val uz = positions[o + 5] - positions[o + 2]
        val vx = positions[o + 6] - positions[o]
        val vy = positions[o + 7] - positions[o + 1]
        val vz = positions[o + 8] - positions[o + 2]
        val nx = uy * vz - uz * vy
        val ny = uz * vx - ux * vz
        val nz = ux * vy - uy * vx
        val length = sqrt(nx * nx + ny * ny + nz * nz).takeIf { it > 0f } ?: 1f
        out[0] = nx / length
        out[1] = ny / length
        out[2] = nz / length
    }
}

/** the size of a model, `120 × 45.5 × 30 mm`; STL has no unit, slicers and the web client take millimeters */
internal fun dimensionsOf(bounds: FloatArray): String =
    (0..2).joinToString(" × ", postfix = " mm") { axis ->
        val tenths = ((bounds[axis + 3] - bounds[axis]) * 10).roundToInt()
        if (tenths % 10 == 0) "${tenths / 10}" else "${tenths / 10}.${tenths % 10}"
    }

/** a count with the grouping of the locale, `12,345` */
internal fun formatCount(count: Int): String = NumberFormat.getIntegerInstance().format(count)

private const val GRID_STEP = 10f
private const val MAX_GRID_LINES = 100

/**
 * The lines of a grid of 10 mm squares under the model, like the web client draws it: centered under the model, 1.5
 * times its larger side, with wider squares instead of more than 100 lines each way.
 *
 * @return x, y, z of both ends of each line, 6 floats per line
 */
internal fun gridLines(bounds: FloatArray): FloatArray {
    val span = maxOf(bounds[3] - bounds[0], bounds[4] - bounds[1]) * 1.5f
    val step = maxOf(GRID_STEP, ceil(span / MAX_GRID_LINES / GRID_STEP) * GRID_STEP)
    val lines = maxOf(2, ceil(span / step).toInt())
    val half = lines * step / 2
    val cx = (bounds[0] + bounds[3]) / 2
    val cy = (bounds[1] + bounds[4]) / 2
    val z = bounds[2]
    val out = FloatArray((lines + 1) * 2 * 6)
    var i = 0
    for (n in 0..lines) {
        val offset = -half + n * step
        // along y, then along x
        floatArrayOf(cx + offset, cy - half, z, cx + offset, cy + half, z).copyInto(out, i); i += 6
        floatArrayOf(cx - half, cy + offset, z, cx + half, cy + offset, z).copyInto(out, i); i += 6
    }
    return out
}
