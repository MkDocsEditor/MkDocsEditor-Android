package de.markusressel.mkdocseditor.feature.model.ui.compose

import android.opengl.GLES30
import android.opengl.GLSurfaceView
import de.markusressel.mkdocseditor.feature.model.domain.OrbitCamera
import de.markusressel.mkdocseditor.feature.model.domain.StlMesh
import de.markusressel.mkdocseditor.feature.model.domain.gridLines
import timber.log.Timber
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Draws a mesh with flat shading and a light at the camera, so the side facing the user is always lit. The camera is
 * shared with the gestures on the main thread, so both lock it.
 *
 * @param color the model, ARGB
 * @param gridColor the lines of the grid of 10 mm squares under it, ARGB
 * @param background ARGB
 */
internal class ModelRenderer(
    mesh: StlMesh,
    private val camera: OrbitCamera,
    private val color: Int,
    private val gridColor: Int,
    private val background: Int,
) : GLSurfaceView.Renderer {

    private var mesh: StlMesh = mesh

    /** position and normal of each corner, interleaved; kept, a new surface needs it again */
    private var vertices: ByteBuffer = interleave(mesh, reuse = null)
    private var vertexCount = mesh.triangleCount * 3

    private var grid: ByteBuffer = gridOf(mesh)
    private var gridVertexCount = grid.capacity() / 12
    private var gridProgram = 0
    private var gridBuffer = 0

    private var program = 0
    private var buffer = 0
    private var aspect = 1f

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        program = link(VERTEX_SHADER, FRAGMENT_SHADER)
        gridProgram = link(GRID_VERTEX_SHADER, GRID_FRAGMENT_SHADER)
        val ids = IntArray(2)
        GLES30.glGenBuffers(2, ids, 0)
        buffer = ids[0]
        gridBuffer = ids[1]
        upload()
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
    }

    /**
     * Draws [mesh] from now on, in the same view: the camera stays where the user put it. Call on the GL thread
     * (`queueEvent`).
     */
    fun setMesh(mesh: StlMesh) {
        if (mesh === this.mesh) return
        this.mesh = mesh
        // one buffer for all versions while they fit: a model can take tens of megabytes outside the heap
        vertices = interleave(mesh, reuse = vertices)
        vertexCount = mesh.triangleCount * 3
        grid = gridOf(mesh)
        gridVertexCount = grid.capacity() / 12
        if (buffer != 0) upload()
    }

    private fun upload() {
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffer)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, vertices.limit(), vertices.position(0), GLES30.GL_STATIC_DRAW)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, gridBuffer)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, grid.capacity(), grid.position(0), GLES30.GL_STATIC_DRAW)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES30.glViewport(0, 0, width, height)
        aspect = width.toFloat() / height.coerceAtLeast(1)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClearColor(channel(background, 16), channel(background, 8), channel(background, 0), 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        if (program == 0) return
        val (view, mvp) = synchronized(camera) {
            val view = camera.viewMatrix()
            view to OrbitCamera.multiply(camera.projectionMatrix(aspect), view)
        }
        GLES30.glUseProgram(program)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uMvp"), 1, false, mvp, 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uView"), 1, false, view, 0)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uColor"), channel(color, 16), channel(color, 8), channel(color, 0))
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffer)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, STRIDE, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, STRIDE, 12)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, vertexCount)
        GLES30.glDisableVertexAttribArray(1)

        // faint lines after the model, so they do not cover it
        if (gridProgram == 0) return
        GLES30.glUseProgram(gridProgram)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(gridProgram, "uMvp"), 1, false, mvp, 0)
        GLES30.glUniform4f(
            GLES30.glGetUniformLocation(gridProgram, "uColor"),
            channel(gridColor, 16), channel(gridColor, 8), channel(gridColor, 0), GRID_ALPHA,
        )
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, gridBuffer)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 12, 0)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glDepthMask(false)
        GLES30.glDrawArrays(GLES30.GL_LINES, 0, gridVertexCount)
        GLES30.glDepthMask(true)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    private fun link(vertexSource: String, fragmentSource: String): Int {
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, compile(GLES30.GL_VERTEX_SHADER, vertexSource))
        GLES30.glAttachShader(program, compile(GLES30.GL_FRAGMENT_SHADER, fragmentSource))
        GLES30.glBindAttribLocation(program, 0, "aPosition")
        GLES30.glBindAttribLocation(program, 1, "aNormal")
        GLES30.glLinkProgram(program)
        val status = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            Timber.e("Model shader did not link: ${GLES30.glGetProgramInfoLog(program)}")
            return 0
        }
        return program
    }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        return shader
    }

    companion object {
        private const val STRIDE = 6 * 4
        private const val GRID_ALPHA = 0.25f

        private fun channel(argb: Int, shift: Int) = ((argb shr shift) and 0xFF) / 255f

        private fun gridOf(mesh: StlMesh): ByteBuffer = gridLines(mesh.bounds).let { lines ->
            ByteBuffer.allocateDirect(lines.size * 4).order(ByteOrder.nativeOrder()).also { it.asFloatBuffer().put(lines) }
        }

        /** into [reuse] if it is large enough; the limit of the buffer is the end of the data */
        private fun interleave(mesh: StlMesh, reuse: ByteBuffer?): ByteBuffer {
            val size = mesh.positions.size * 2 * 4
            val data = reuse?.takeIf { it.capacity() >= size }?.apply { clear() }
                ?: ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
            data.limit(size)
            val floats = data.asFloatBuffer()
            val normal = FloatArray(3)
            for (triangle in 0 until mesh.triangleCount) {
                mesh.normalOf(triangle, normal)
                for (corner in 0 until 3) {
                    floats.put(mesh.positions, triangle * 9 + corner * 3, 3)
                    floats.put(normal)
                }
            }
            return data
        }

        private const val VERTEX_SHADER = """#version 300 es
            layout(location = 0) in vec3 aPosition;
            layout(location = 1) in vec3 aNormal;
            uniform mat4 uMvp;
            uniform mat4 uView;
            out vec3 vNormal;
            void main() {
                gl_Position = uMvp * vec4(aPosition, 1.0);
                vNormal = mat3(uView) * aNormal;
            }
        """

        private const val GRID_VERTEX_SHADER = """#version 300 es
            layout(location = 0) in vec3 aPosition;
            uniform mat4 uMvp;
            void main() {
                gl_Position = uMvp * vec4(aPosition, 1.0);
            }
        """

        private const val GRID_FRAGMENT_SHADER = """#version 300 es
            precision mediump float;
            uniform vec4 uColor;
            out vec4 fragColor;
            void main() {
                fragColor = uColor;
            }
        """

        // the light comes from the camera; abs() lights faces whose corners a program wrote in the wrong order too
        private const val FRAGMENT_SHADER = """#version 300 es
            precision mediump float;
            in vec3 vNormal;
            uniform vec3 uColor;
            out vec4 fragColor;
            void main() {
                float light = 0.3 + 0.7 * abs(normalize(vNormal).z);
                fragColor = vec4(uColor * light, 1.0);
            }
        """
    }
}
