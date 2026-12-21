package de.markusressel.mkdocseditor.feature.uploads.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import java.io.ByteArrayOutputStream

private const val WIDTH_PX = 640
private const val HEIGHT_PX = 200

/**
 * The stand-in for a file someone else is uploading, as the preview shows it: a grey tile with [label] ("Waiting for
 * upload from Anna (Pixel 8)") and, while bytes arrive, a progress bar. The page then keeps its layout, and the
 * reader sees why the image is missing.
 */
internal fun pendingPlaceholder(label: String, progress: Float?): ByteArray {
    val image = Bitmap.createBitmap(WIDTH_PX, HEIGHT_PX, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(image)
    canvas.drawColor(Color.rgb(224, 224, 224))
    val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(158, 158, 158)
        style = Paint.Style.STROKE
        strokeWidth = 4f
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(16f, 10f), 0f)
    }
    canvas.drawRect(RectF(2f, 2f, WIDTH_PX - 2f, HEIGHT_PX - 2f), border)
    val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(66, 66, 66)
        textSize = 30f
        textAlign = Paint.Align.CENTER
    }
    // smaller for a long name, so the label fits
    val width = text.measureText(label)
    if (width > WIDTH_PX * 0.9f) text.textSize *= WIDTH_PX * 0.9f / width
    val textY = if (progress == null) HEIGHT_PX / 2f else HEIGHT_PX * 0.4f
    canvas.drawText(label, WIDTH_PX / 2f, textY - (text.ascent() + text.descent()) / 2f, text)
    if (progress != null) {
        val bar = RectF(WIDTH_PX * 0.15f, HEIGHT_PX * 0.65f, WIDTH_PX * 0.85f, HEIGHT_PX * 0.65f + 12f)
        canvas.drawRoundRect(bar, 6f, 6f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(189, 189, 189) })
        val done = RectF(bar.left, bar.top, bar.left + bar.width() * progress.coerceIn(0f, 1f), bar.bottom)
        canvas.drawRoundRect(done, 6f, 6f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(25, 118, 210) })
    }
    return ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        .also { image.recycle() }
}
