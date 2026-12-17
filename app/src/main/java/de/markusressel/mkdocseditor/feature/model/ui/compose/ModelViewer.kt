package de.markusressel.mkdocseditor.feature.model.ui.compose

import android.opengl.GLSurfaceView
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import de.markusressel.mkdocseditor.feature.model.domain.OrbitCamera
import de.markusressel.mkdocseditor.feature.model.domain.StlMesh

/**
 * Where the user looks at a 3D model from. The ViewModel keeps it, so the view stays the same for a new version of the
 * model, after scrolling the viewer away and after turning the device.
 */
internal class ModelView {
    val camera = OrbitCamera()

    /** the reset key the camera was framed for last; null until it showed a model */
    var framedFor: Int? = null
}

/**
 * The mesh the viewer asked the renderer for last, on the main thread. The renderer takes a new one later, on its
 * thread, so it can not tell what was asked for.
 */
internal class RequestedMesh(private var mesh: StlMesh? = null) {
    /** @return whether [next] has to go to the renderer */
    fun request(next: StlMesh): Boolean {
        if (next === mesh) return false
        mesh = next
        return true
    }
}

/**
 * Shows a 3D model: one finger turns it, a pinch zooms, two fingers move it. A new [mesh] replaces the old one in the
 * same view.
 *
 * @param view where the user looks from
 * @param resetKey shows the whole model again from the start when it changes
 */
@Composable
internal fun ModelViewer(mesh: StlMesh, resetKey: Int, modifier: Modifier = Modifier, view: ModelView = remember { ModelView() }) {
    val camera = view.camera
    val color = MaterialTheme.colorScheme.primary.toArgb()
    val gridColor = MaterialTheme.colorScheme.onSurface.toArgb()
    val background = MaterialTheme.colorScheme.surfaceContainer.toArgb()
    var aspect by remember { mutableFloatStateOf(0f) }
    val surface = remember { arrayOfNulls<GLSurfaceView>(1) }
    val renderer = remember { arrayOfNulls<ModelRenderer>(1) }
    val requested = remember { RequestedMesh() }

    LaunchedEffect(resetKey, aspect > 0f) {
        if (aspect <= 0f || view.framedFor == resetKey) return@LaunchedEffect
        synchronized(camera) { camera.frame(mesh.bounds, aspect) }
        view.framedFor = resetKey
        surface[0]?.requestRender()
    }

    LaunchedEffect(mesh) {
        val current = renderer[0] ?: return@LaunchedEffect
        if (!requested.request(mesh)) return@LaunchedEffect
        synchronized(camera) { camera.refit(mesh.bounds) }
        surface[0]?.queueEvent { current.setMesh(mesh) }
        surface[0]?.requestRender()
    }

    // the GL thread pauses with the screen
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> surface[0]?.onPause()
                Lifecycle.Event.ON_RESUME -> surface[0]?.onResume()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Box(
        modifier = modifier
            .onSizeChanged { if (it.height > 0) aspect = it.width.toFloat() / it.height }
            .pointerInput(camera) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                do {
                    val event = awaitPointerEvent()
                    val pressed = event.changes.filter { it.pressed }
                    val height = size.height.toFloat()
                    synchronized(camera) {
                        if (pressed.size == 1) {
                            val drag = pressed.single().positionChange()
                            camera.rotate(drag.x, drag.y, height)
                        } else if (pressed.size >= 2) {
                            val pan = event.calculatePan()
                            camera.pan(pan.x, pan.y, height)
                            camera.zoom(event.calculateZoom())
                        }
                    }
                    surface[0]?.requestRender()
                    event.changes.forEach { if (it.positionChange() != Offset.Zero) it.consume() }
                } while (event.changes.any { it.pressed })
            }
        },
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                GLSurfaceView(context).apply {
                    setEGLContextClientVersion(3)
                    // 16 bits of depth make close faces flicker when a new version is much larger than the view
                    setEGLConfigChooser(DepthConfigChooser)
                    preserveEGLContextOnPause = true
                    val modelRenderer = ModelRenderer(mesh, camera, color, gridColor, background)
                    setRenderer(modelRenderer)
                    renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
                    surface[0] = this
                    renderer[0] = modelRenderer
                    requested.request(mesh)
                }
            },
        )
    }
}

/** RGBA with 24 bits of depth where the device has them, else 16 */
private object DepthConfigChooser : GLSurfaceView.EGLConfigChooser {
    private const val EGL_OPENGL_ES3_BIT_KHR = 0x40

    override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
        for (depth in intArrayOf(24, 16)) {
            val attributes = intArrayOf(
                EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8, EGL10.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_DEPTH_SIZE, depth, EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR, EGL10.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            if (egl.eglChooseConfig(display, attributes, configs, 1, count) && count[0] > 0) configs[0]?.let { return it }
        }
        throw IllegalStateException("No EGL config for the model viewer")
    }
}
