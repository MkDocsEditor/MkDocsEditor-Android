package de.markusressel.mkdocseditor.feature.resource.ui.compose

import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.util.Base64
import android.webkit.WebView
import android.widget.ImageView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import de.markusressel.mkdocseditor.feature.resource.data.Zoom
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.nio.file.Path

/** the longer side of a decoded image, so a photo of a camera does not take hundreds of MB */
private const val MAX_IMAGE_SIDE = 4096

/**
 * The decoded image, large ones scaled down, null while decoding. Animated GIF and WebP play while the page shows them.
 */
@Composable
internal fun rememberImage(file: Path): Result<Drawable>? {
    val image by produceState<Result<Drawable>?>(null, file) {
        value = withContext(Dispatchers.IO) {
            try {
                Result.success(ImageDecoder.decodeDrawable(ImageDecoder.createSource(file.toFile())) { decoder, info, _ ->
                    val side = maxOf(info.size.width, info.size.height)
                    if (side > MAX_IMAGE_SIDE) {
                        val scale = MAX_IMAGE_SIDE.toFloat() / side
                        decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
                    }
                })
            } catch (e: Exception) {
                Timber.w(e, "Could not decode the image")
                Result.failure(e)
            } catch (e: OutOfMemoryError) {
                Result.failure(e)
            }
        }
    }
    // here, not in the view: the page and the full screen view share the drawable, and the one leaving would stop it
    val animation = image?.getOrNull() as? AnimatedImageDrawable
    DisposableEffect(animation) {
        animation?.start()
        onDispose { animation?.stop() }
    }
    return image
}

/**
 * An image that fits its view, zoomed by pinching or a double tap
 *
 * @param zoom kept by the page, so the full screen view starts where the page was, and back
 */
@Composable
internal fun ZoomableImage(image: Drawable, description: String, zoom: MutableState<Zoom>, modifier: Modifier = Modifier) {
    var size by remember { mutableStateOf(IntSize.Zero) }
    val view = Zoom.Size(size.width.toFloat(), size.height.toFloat())
    // the image as FIT_CENTER shows it
    val fitted = run {
        val width = image.intrinsicWidth.toFloat()
        val height = image.intrinsicHeight.toFloat()
        if (width <= 0f || height <= 0f || size == IntSize.Zero) {
            view
        } else {
            val fit = minOf(view.width / width, view.height / height)
            Zoom.Size(width * fit, height * fit)
        }
    }
    // the zoom may come from a view of another size
    val shown = zoom.value.clamped(view, fitted)
    fun fromCenter(position: Offset) = Offset(position.x - size.width / 2f, position.y - size.height / 2f)
    Box(
        modifier = modifier
            .clipToBounds()
            .onSizeChanged { size = it }
            .pointerInput(fitted) {
                detectTransformGestures { centroid, pan, factor, _ ->
                    val c = fromCenter(centroid)
                    zoom.value = zoom.value.clamped(view, fitted).transformed(c.x, c.y, pan.x, pan.y, factor, view, fitted)
                }
            }
            .pointerInput(fitted) {
                detectTapGestures(onDoubleTap = { position ->
                    val c = fromCenter(position)
                    zoom.value = zoom.value.clamped(view, fitted).toggled(c.x, c.y, view, fitted)
                })
            }
            .testTag("resource-image"),
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize().graphicsLayer {
                scaleX = shown.scale
                scaleY = shown.scale
                translationX = shown.offsetX
                translationY = shown.offsetY
            },
            factory = { context ->
                ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
            },
            update = { view ->
                view.setImageDrawable(image)
                view.contentDescription = description
            },
        )
    }
}

/**
 * A drawing, shown as an image in a WebView without scripts or network: an SVG can hold both. The WebView zooms it, so
 * it stays sharp.
 *
 * @param reset changes when the user asks for the whole drawing again
 */
@Composable
internal fun ZoomableSvg(markup: String, reset: Int, modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier = modifier.testTag("resource-svg")) {
        // a drawing with only a viewBox has no size of its own, so the image takes the whole box. Its height is given:
        // the WebView takes the height of its view for percentages and vh while the view still measures 0.
        // With width=device-width, a CSS pixel is a dp.
        val height = maxHeight.value.toInt()
        val html = "<!DOCTYPE html><html><head>" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1,minimum-scale=1,maximum-scale=${Zoom.MAX_SCALE.toInt()}\">" +
            "<style>html,body{margin:0;background:transparent;overflow:hidden}" +
            "img{display:block;width:100%;height:${height}px;object-fit:contain}</style></head><body>" +
            "<img src=\"data:image/svg+xml;base64,${Base64.encodeToString(markup.toByteArray(), Base64.NO_WRAP)}\">" +
            "</body></html>"
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                WebView(context).apply {
                    settings.javaScriptEnabled = false
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.blockNetworkLoads = true
                    settings.useWideViewPort = true
                    settings.setSupportZoom(true)
                    settings.builtInZoomControls = true
                    settings.displayZoomControls = false
                    setBackgroundColor(Color.TRANSPARENT)
                }
            },
            // loading it again also shows the whole drawing after a reset
            update = { view -> view.loadDataWithBaseURL(null, html + "<!-- $reset -->", "text/html", "utf-8", null) },
            onRelease = { it.destroy() },
        )
    }
}

/**
 * Calls [onTap] for a tap that is not part of a double tap, a drag, a pinch or a long press. It only watches, so the
 * content below still gets every touch, also a WebView.
 */
internal fun Modifier.onSingleTap(onTap: () -> Unit): Modifier = pointerInput(onTap) {
    val slop = viewConfiguration.touchSlop
    coroutineScope {
        var pending: Job? = null
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            // the second tap of a double tap
            val second = pending?.isActive == true
            pending?.cancel()
            var tap = !second
            val ended = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.changes.size > 1) tap = false
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if ((change.position - down.position).getDistance() > slop) tap = false
                    if (!change.pressed) break
                }
            }
            if (ended != null && tap) {
                pending = launch {
                    delay(viewConfiguration.doubleTapTimeoutMillis)
                    onTap()
                }
            }
        }
    }
}

/**
 * The content alone on the whole screen. A tap hides the system bars and [toolbar] for even more room, the next one
 * shows them again; back leaves.
 */
@Composable
internal fun FullScreen(
    onExit: () -> Unit,
    toolbar: @Composable (Modifier) -> Unit,
    content: @Composable (Modifier) -> Unit,
) {
    Dialog(
        onDismissRequest = onExit,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        var chrome by rememberSaveable { mutableStateOf(true) }
        val background = MaterialTheme.colorScheme.background
        LaunchedEffect(window, chrome, background) {
            val dialogWindow = window ?: return@LaunchedEffect
            val controller = WindowCompat.getInsetsController(dialogWindow, dialogWindow.decorView)
            // the dialog has its own window: without this, its bars keep light icons on a light background
            val light = background.luminance() > 0.5f
            controller.isAppearanceLightStatusBars = light
            controller.isAppearanceLightNavigationBars = light
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (chrome) controller.show(WindowInsetsCompat.Type.systemBars()) else controller.hide(WindowInsetsCompat.Type.systemBars())
        }
        Box(modifier = Modifier.fillMaxSize().background(background).testTag("resource-full-screen")) {
            // not around the toolbar: a tap on its buttons would hide it
            Box(modifier = Modifier.fillMaxSize().onSingleTap { chrome = !chrome }) { content(Modifier.fillMaxSize()) }
            AnimatedVisibility(
                visible = chrome,
                modifier = Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.safeDrawing).padding(16.dp),
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                toolbar(Modifier)
            }
        }
    }
}
