package de.markusressel.mkdocseditor.feature.uploads.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import com.github.ajalt.timberkt.Timber
import java.io.ByteArrayOutputStream
import java.io.File

/** the longest side of the marked image; the preview shows it small anyway */
private const val MAX_SIDE_PX = 1024

/**
 * An image the server rejected, as the preview shows it to the uploader: dimmed, with a red band and [label] across
 * it. Null if the file is no image Android can read (an SVG, say); then the preview shows it unmarked.
 */
internal fun markedAsFailed(file: File, label: String): ByteArray? = try {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_SIDE_PX) sample *= 2
    val decoded = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
    decoded?.let { source ->
        val image = source.copy(Bitmap.Config.ARGB_8888, true)
        source.recycle()
        val canvas = Canvas(image)
        canvas.drawColor(Color.argb(110, 0, 0, 0))
        val bandHeight = maxOf(image.height / 6, minOf(48, image.height))
        val top = (image.height - bandHeight) / 2
        canvas.drawRect(Rect(0, top, image.width, top + bandHeight), Paint().apply { color = Color.argb(230, 198, 40, 40) })
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = bandHeight * 0.45f
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        // smaller for a narrow image, so the label fits
        val width = text.measureText(label)
        if (width > image.width * 0.9f) text.textSize *= image.width * 0.9f / width
        canvas.drawText(label, image.width / 2f, top + bandHeight / 2f - (text.ascent() + text.descent()) / 2f, text)
        ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
            .also { image.recycle() }
    }
} catch (e: Exception) {
    Timber.w(e) { "Could not mark the rejected image ${file.name}" }
    null
}
