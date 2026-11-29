package de.markusressel.mkdocseditor.feature.resource.ui.compose

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.Base64
import android.webkit.WebView
import android.widget.ImageView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.resource.domain.TextPreview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.Closeable
import java.nio.file.Path

private const val SVG_HEIGHT_DP = 360

/** the longer side of a decoded image, so a photo of a camera does not take hundreds of MB */
private const val MAX_IMAGE_SIDE = 4096

/**
 * A raster image; animated GIF and WebP play
 *
 * @param onFailed the file is no image this device can decode
 */
@Composable
internal fun ImagePreview(file: Path, description: String, onFailed: @Composable () -> Unit) {
    val drawable by produceState<Result<Drawable>?>(null, file) {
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
    val result = drawable ?: return Loading()
    val image = result.getOrNull() ?: return onFailed()
    DisposableEffect(image) {
        (image as? AnimatedImageDrawable)?.start()
        onDispose { (image as? AnimatedImageDrawable)?.stop() }
    }
    AndroidView(
        modifier = Modifier.fillMaxWidth().heightIn(max = 640.dp).testTag("resource-image"),
        factory = { context ->
            ImageView(context).apply {
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
        },
        update = { view ->
            view.setImageDrawable(image)
            view.contentDescription = description
        },
    )
}

/**
 * A drawing, shown as an image in a WebView without scripts or network: an SVG can hold both
 */
@Composable
internal fun SvgPreview(markup: String) {
    val html = "<!DOCTYPE html><html><head><meta name=\"viewport\" content=\"width=device-width\">" +
        "<style>html,body{margin:0;background:transparent;overflow:hidden}" +
        // a drawing with only a viewBox has no size of its own, so the image takes the whole box. Its height is fixed:
        // the WebView takes the height of its view for percentages and vh while the view still measures 0.
        // With width=device-width, a CSS pixel is a dp.
        "img{display:block;width:100%;height:${SVG_HEIGHT_DP}px;object-fit:contain}</style></head><body>" +
        "<img src=\"data:image/svg+xml;base64,${Base64.encodeToString(markup.toByteArray(), Base64.NO_WRAP)}\">" +
        "</body></html>"
    AndroidView(
        modifier = Modifier.fillMaxWidth().height(SVG_HEIGHT_DP.dp).testTag("resource-svg"),
        factory = { context ->
            WebView(context).apply {
                settings.javaScriptEnabled = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.blockNetworkLoads = true
                setBackgroundColor(Color.TRANSPARENT)
            }
        },
        update = { view -> view.loadDataWithBaseURL(null, html, "text/html", "utf-8", null) },
        onRelease = { it.destroy() },
    )
}

/** lines per item of the list: the list only lays out what shows, a text of 200 KB at once takes long */
private const val LINES_PER_BLOCK = 100

/** the start of a text file in a monospace font, as items of the list of the page */
internal fun LazyListScope.textFilePreview(preview: TextPreview) {
    val blocks = preview.text.split('\n').chunked(LINES_PER_BLOCK) { it.joinToString("\n") }
    itemsIndexed(blocks, key = { index, _ -> "text-$index" }) { index, block ->
        Text(
            text = block,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .padding(start = 12.dp, end = 12.dp, top = if (index == 0) 12.dp else 0.dp, bottom = if (index == blocks.lastIndex) 12.dp else 0.dp)
                .then(if (index == 0) Modifier.testTag("resource-text") else Modifier),
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodySmall,
        )
    }
    if (preview.truncated) {
        item(key = "text-truncated") {
            Text(
                text = stringResource(R.string.resource_text_truncated),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * An open PDF. [PdfRenderer] has one page open at a time, so the pages render one after another.
 */
internal class PdfDocument(file: Path) : Closeable {
    private val descriptor = ParcelFileDescriptor.open(file.toFile(), ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = try {
        PdfRenderer(descriptor)
    } catch (e: Exception) {
        descriptor.close()
        throw e
    }
    private val lock = Mutex()
    @Volatile
    private var closed = false

    val pageCount: Int = renderer.pageCount

    /** width to height of each page, so the list keeps its place while the pages render */
    val aspects: FloatArray = FloatArray(pageCount) { index ->
        renderer.openPage(index).use { it.width.toFloat() / it.height.coerceAtLeast(1) }
    }

    /** @return the page [width] pixels wide, null after [close] */
    suspend fun render(index: Int, width: Int): Bitmap? = lock.withLock {
        try {
            withContext(Dispatchers.IO) {
                if (closed) return@withContext null
                renderer.openPage(index).use { page ->
                    val height = (width / aspects[index]).toInt().coerceAtLeast(1)
                    Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmap ->
                        // pages without a background are white on paper
                        bitmap.eraseColor(Color.WHITE)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    }
                }
            }
        } finally {
            if (closed) release()
        }
    }

    /** closes now, or after the page that renders right now, without blocking the main thread */
    override fun close() {
        closed = true
        if (lock.tryLock()) {
            try {
                release()
            } finally {
                lock.unlock()
            }
        }
    }

    private var released = false

    private fun release() {
        if (released) return
        released = true
        renderer.close()
        descriptor.close()
    }
}

/** the pages of [document], as items of the list of the page */
internal fun LazyListScope.pdfPages(document: PdfDocument, description: String) {
    items(document.pageCount, key = { "pdf-page-$it" }) { index ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp)
                .aspectRatio(document.aspects[index])
                .background(androidx.compose.ui.graphics.Color.White)
                .testTag("pdf-page"),
        ) {
            val width = with(LocalDensity.current) { maxWidth.roundToPx() }.coerceIn(1, 2048)
            val bitmap by produceState<Bitmap?>(null, document, index, width) {
                value = try {
                    document.render(index, width)
                } catch (e: Exception) {
                    Timber.w(e, "Could not render page $index")
                    null
                }
            }
            bitmap?.let {
                Image(
                    bitmap = it.asImageBitmap(),
                    contentDescription = stringResource(R.string.resource_pdf_page, index + 1, description),
                    modifier = Modifier.matchParentSize(),
                )
            }
        }
    }
}

@Composable
private fun Loading() {
    Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}
