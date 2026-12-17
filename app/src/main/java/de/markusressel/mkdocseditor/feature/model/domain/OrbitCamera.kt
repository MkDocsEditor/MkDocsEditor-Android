package de.markusressel.mkdocseditor.feature.model.domain

import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * A camera that circles around a point of the model: one finger turns the model, a pinch moves closer, two fingers move
 * the point. Matrices are column major, as OpenGL takes them.
 */
internal class OrbitCamera(private val fovYDegrees: Float = 45f) {

    /** the point the camera looks at */
    val target = FloatArray(3)

    /** around the vertical axis, in radians */
    var yaw = 0f
        private set

    /** up and down, in radians, short of straight above or below */
    var pitch = 0f
        private set

    var distance = 1f
        private set

    /** half the size of the model, for the limits of zooming and the clipping planes */
    private var radius = 1f

    /**
     * Shows the whole model from the front and a bit above. STL has z up, so the model stands as in a slicer.
     *
     * @param bounds min x, y, z, then max x, y, z, see [StlMesh.bounds]
     * @param aspect width to height of the view: on a narrow one the model has to fit the width
     */
    fun frame(bounds: FloatArray, aspect: Float = 1f) {
        for (axis in 0..2) target[axis] = (bounds[axis] + bounds[axis + 3]) / 2
        val dx = bounds[3] - bounds[0]
        val dy = bounds[4] - bounds[1]
        val dz = bounds[5] - bounds[2]
        radius = (sqrt(dx * dx + dy * dy + dz * dz) / 2).takeIf { it > 0f } ?: 1f
        val horizontal = 2 * atan(tan(fovYRadians / 2) * aspect.coerceAtLeast(0.01f))
        distance = radius / sin(minOf(fovYRadians, horizontal) / 2) * FRAME_MARGIN
        yaw = (-PI / 6).toFloat()
        pitch = (PI / 8).toFloat()
    }

    /**
     * Keeps the view for a new version of the model with [bounds]: only the clipping planes and the zoom limits follow
     * its size, measured from where the camera looks, so no part of it is cut off. Only a camera beyond the new zoom
     * limits moves to them.
     */
    fun refit(bounds: FloatArray) {
        var farthest = 0f
        for (corner in 0 until 8) {
            var sum = 0f
            for (axis in 0..2) {
                val d = bounds[if (corner shr axis and 1 == 0) axis else axis + 3] - target[axis]
                sum += d * d
            }
            farthest = maxOf(farthest, sqrt(sum))
        }
        radius = farthest.takeIf { it > 0f } ?: 1f
        distance = distance.coerceIn(radius * MIN_DISTANCE, radius * MAX_DISTANCE)
    }

    /** turns by a drag of [dx], [dy] pixels on a view [viewHeight] pixels high */
    fun rotate(dx: Float, dy: Float, viewHeight: Float) {
        val perPixel = PI.toFloat() / viewHeight.coerceAtLeast(1f)
        yaw -= dx * perPixel
        pitch = (pitch + dy * perPixel).coerceIn(-MAX_PITCH, MAX_PITCH)
    }

    /** a [factor] above 1 comes closer */
    fun zoom(factor: Float) {
        if (factor <= 0f) return
        distance = (distance / factor).coerceIn(radius * MIN_DISTANCE, radius * MAX_DISTANCE)
    }

    /** moves the model with the fingers by [dx], [dy] pixels on a view [viewHeight] pixels high */
    fun pan(dx: Float, dy: Float, viewHeight: Float) {
        val perPixel = 2 * distance * tan(fovYRadians / 2) / viewHeight.coerceAtLeast(1f)
        val right = right()
        val up = up(right)
        for (axis in 0..2) target[axis] += (-dx * right[axis] + dy * up[axis]) * perPixel
    }

    /** where the camera is */
    fun eye(): FloatArray {
        val horizontal = cos(pitch) * distance
        return floatArrayOf(
            target[0] + horizontal * sin(yaw),
            target[1] - horizontal * cos(yaw),
            target[2] + sin(pitch) * distance,
        )
    }

    /** the view matrix: the camera at [eye], looking at [target], z up */
    fun viewMatrix(): FloatArray {
        val eye = eye()
        val forward = normalize(FloatArray(3) { target[it] - eye[it] })
        val right = right()
        val up = up(right)
        return floatArrayOf(
            right[0], up[0], -forward[0], 0f,
            right[1], up[1], -forward[1], 0f,
            right[2], up[2], -forward[2], 0f,
            -dot(right, eye), -dot(up, eye), dot(forward, eye), 1f,
        )
    }

    /** the perspective projection for a view of [aspect] width to height, its planes around the model */
    fun projectionMatrix(aspect: Float): FloatArray {
        val near = (distance - radius * 2).coerceAtLeast(distance * 0.01f)
        val far = distance + radius * 2
        val f = 1f / tan(fovYRadians / 2)
        return floatArrayOf(
            f / aspect, 0f, 0f, 0f,
            0f, f, 0f, 0f,
            0f, 0f, (far + near) / (near - far), -1f,
            0f, 0f, 2 * far * near / (near - far), 0f,
        )
    }

    private val fovYRadians: Float get() = (fovYDegrees * PI / 180).toFloat()

    /** to the right on the screen, always horizontal */
    private fun right() = floatArrayOf(cos(yaw), sin(yaw), 0f)

    /** up on the screen */
    private fun up(right: FloatArray): FloatArray {
        val back = floatArrayOf(cos(pitch) * sin(yaw), -cos(pitch) * cos(yaw), sin(pitch))
        return cross(back, right)
    }

    companion object {
        private const val FRAME_MARGIN = 1.1f
        private const val MIN_DISTANCE = 0.05f
        private const val MAX_DISTANCE = 20f
        private val MAX_PITCH = (PI / 2 * 0.98).toFloat()

        /** [a] times [b], both column major 4x4 */
        fun multiply(a: FloatArray, b: FloatArray): FloatArray = FloatArray(16) { i ->
            val column = i / 4
            val row = i % 4
            (0..3).sumOf { k -> (a[k * 4 + row] * b[column * 4 + k]).toDouble() }.toFloat()
        }

        private fun dot(a: FloatArray, b: FloatArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

        private fun cross(a: FloatArray, b: FloatArray) = floatArrayOf(
            a[1] * b[2] - a[2] * b[1],
            a[2] * b[0] - a[0] * b[2],
            a[0] * b[1] - a[1] * b[0],
        )

        private fun normalize(v: FloatArray): FloatArray {
            val length = sqrt(dot(v, v)).takeIf { it > 0f } ?: return v
            return floatArrayOf(v[0] / length, v[1] / length, v[2] / length)
        }
    }
}
