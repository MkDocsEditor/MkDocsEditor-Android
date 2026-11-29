package de.markusressel.mkdocseditor.feature.model.ui.compose

import android.opengl.GLSurfaceView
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
 * Shows a 3D model: one finger turns it, a pinch zooms, two fingers move it.
 *
 * @param resetKey shows the whole model again from the start when it changes
 */
@Composable
internal fun ModelViewer(mesh: StlMesh, resetKey: Int, modifier: Modifier = Modifier) {
    val camera = remember(mesh) { OrbitCamera() }
    val color = MaterialTheme.colorScheme.primary.toArgb()
    val gridColor = MaterialTheme.colorScheme.onSurface.toArgb()
    val background = MaterialTheme.colorScheme.surfaceContainer.toArgb()
    var aspect by remember { mutableFloatStateOf(0f) }
    val view = remember(mesh) { arrayOfNulls<GLSurfaceView>(1) }

    LaunchedEffect(mesh, resetKey, aspect > 0f) {
        if (aspect <= 0f) return@LaunchedEffect
        synchronized(camera) { camera.frame(mesh.bounds, aspect) }
        view[0]?.requestRender()
    }

    // the GL thread pauses with the screen
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, mesh) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> view[0]?.onPause()
                Lifecycle.Event.ON_RESUME -> view[0]?.onResume()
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
                    view[0]?.requestRender()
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
                    setEGLConfigChooser(8, 8, 8, 8, 16, 0)
                    preserveEGLContextOnPause = true
                    setRenderer(ModelRenderer(mesh, camera, color, gridColor, background))
                    renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
                    view[0] = this
                }
            },
        )
    }
}
