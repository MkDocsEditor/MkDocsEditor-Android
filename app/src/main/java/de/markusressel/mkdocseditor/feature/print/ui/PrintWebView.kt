package de.markusressel.mkdocseditor.feature.print.ui

import android.annotation.SuppressLint
import android.content.res.Resources
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.Color
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.editor.ui.compose.highlight.EditorPalette
import de.markusressel.mkdocseditor.feature.editor.ui.compose.preview.PreviewPage
import de.markusressel.mkdocseditor.feature.editor.ui.compose.preview.PreviewResourceLoader
import de.markusressel.mkdocseditor.feature.editor.ui.compose.preview.PreviewTheme
import de.markusressel.mkdocseditor.feature.editor.ui.compose.preview.interceptPreviewRequest
import de.markusressel.mkdocseditor.feature.print.domain.PaperSize
import de.markusressel.mkdocseditor.feature.print.domain.paperSizeFor

// The parts the print of a page (PagePrinter) and of a folder (FolderPrinter) share

/** the first names of the missing images the question lists */
private const val MISSING_NAMES_SHOWN = 5

/**
 * The colors of the print template: light, whatever the app theme, because the print stylesheet does not reset the
 * variables of the app. The same as the print colors of the web client (`printColors.css`).
 */
private val PRINT_THEME = PreviewTheme(
    palette = EditorPalette.Light,
    onSurface = Color(0xFF1A1C18),
    primary = Color(0xFF386B01),
    error = Color(0xFFBA1A1A),
    dark = false,
)

/** Hands a prepared page to the print system: [PrintManager] in the app, a fake in tests */
internal fun interface PrintSender {
    /**
     * @param webView the prepared page
     * @param onFinished to call when the print system is done with the page; it ends the run
     */
    fun send(activity: ComponentActivity, jobName: String, webView: WebView, attributes: PrintAttributes, onFinished: () -> Unit)
}

internal val SYSTEM_PRINT_DIALOG = PrintSender { activity, jobName, webView, attributes, onFinished ->
    val printManager = activity.getSystemService(PrintManager::class.java)
        ?: throw IllegalStateException("This device has no print service")
    printManager.print(jobName, EndingAdapter(webView.createPrintDocumentAdapter(jobName), onFinished), attributes)
}

/**
 * Loads the print template (`PreviewPage.printHtml`) into a WebView without a window: the files of the wiki come from
 * [resources], `print.js` talks to the app through [bridge] (`MkDocsPrintBridge`)
 *
 * @param baseUrl where the relative links of the page start from
 */
@SuppressLint("SetJavaScriptEnabled")
internal fun WebView.loadPrintTemplate(baseUrl: String, resources: PreviewResourceLoader, bridge: Any) {
    settings.javaScriptEnabled = true
    settings.allowFileAccess = false
    settings.allowContentAccess = false
    settings.domStorageEnabled = false
    webViewClient = object : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
            interceptPreviewRequest(view.context, request.url, resources)

        // nothing navigates the page away
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
    }
    addJavascriptInterface(bridge, "MkDocsPrintBridge")
    val locale = context.resources.configuration.locales[0]
    loadDataWithBaseURL(baseUrl, PreviewPage.printHtml(PRINT_THEME, locale.toLanguageTag()), "text/html", "utf-8", null)
}

/** the paper of the device's country, in color; the system dialog can change both */
internal fun printAttributes(activity: ComponentActivity): PrintAttributes = PrintAttributes.Builder()
    .setMediaSize(
        when (paperSizeFor(activity.resources.configuration.locales[0].country)) {
            PaperSize.LETTER -> PrintAttributes.MediaSize.NA_LETTER
            PaperSize.A4 -> PrintAttributes.MediaSize.ISO_A4
        }
    )
    .setColorMode(PrintAttributes.COLOR_MODE_COLOR)
    .build()

/** the question about images that could not be loaded */
internal fun missingImagesText(resources: Resources, names: List<String>): String {
    if (names.size == 1) return resources.getString(R.string.print_missing_image_one, names.first())
    return resources.getString(R.string.print_missing_images_many, names.size, listNames(resources, names) { "\"$it\"" })
}

/** the first names, and how many more: `"A", "B", "C", "D", "E" and 2 more` */
internal fun listNames(resources: Resources, names: List<String>, quote: (String) -> String): String {
    val shown = names.take(MISSING_NAMES_SHOWN).joinToString(", ", transform = quote)
    val more = names.size - MISSING_NAMES_SHOWN
    return if (more > 0) resources.getString(R.string.print_missing_images_more, shown, more) else shown
}

/** the adapter of the WebView, which says when the print system is done with it */
private class EndingAdapter(
    private val delegate: PrintDocumentAdapter,
    private val onFinished: () -> Unit,
) : PrintDocumentAdapter() {
    override fun onStart() = delegate.onStart()

    override fun onLayout(
        oldAttributes: PrintAttributes?,
        newAttributes: PrintAttributes,
        cancellationSignal: CancellationSignal?,
        callback: LayoutResultCallback,
        extras: Bundle?,
    ) = delegate.onLayout(oldAttributes, newAttributes, cancellationSignal, callback, extras)

    override fun onWrite(
        pages: Array<out PageRange>,
        destination: ParcelFileDescriptor,
        cancellationSignal: CancellationSignal?,
        callback: WriteResultCallback,
    ) = delegate.onWrite(pages, destination, cancellationSignal, callback)

    override fun onFinish() {
        delegate.onFinish()
        onFinished()
    }
}
