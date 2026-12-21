package de.markusressel.mkdocseditor.feature.print.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.ContextThemeWrapper
import android.widget.Toast
import androidx.annotation.MainThread
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.Color
import com.github.ajalt.timberkt.Timber
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import de.markusressel.mkdocseditor.feature.auth.common.ui.compose.findActivity
import dagger.hilt.components.SingletonComponent
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.editor.ui.compose.highlight.EditorPalette
import de.markusressel.mkdocseditor.feature.editor.ui.compose.preview.PreviewPage
import de.markusressel.mkdocseditor.feature.editor.ui.compose.preview.PreviewTheme
import de.markusressel.mkdocseditor.feature.editor.ui.compose.preview.interceptPreviewRequest
import de.markusressel.mkdocseditor.feature.print.domain.PaperSize
import de.markusressel.mkdocseditor.feature.print.domain.PrintPage
import de.markusressel.mkdocseditor.feature.print.domain.paperSizeFor
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/** `prepareForPrint` gives up on an image after 30 s and on the fonts after 10 s; this is for a page that hangs */
private const val PREPARE_TIMEOUT_MS = 90_000L

/** a page that is not ready by then says that it is being prepared */
private const val SLOW_NOTICE_MS = 1_500L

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

/**
 * Prints a page with the system print dialog, which also saves it as a PDF (`docs/pdf.md` of the backend, section 5).
 * The page renders in a WebView without a window, as in Android's guide "Printing HTML documents". The WebView has
 * to live until the print system is done with it, which can be after the screen that started the print is gone, so
 * the prints that are not over are kept here.
 */
@Singleton
internal class PagePrinter @Inject constructor() {
    /** only touched on the main thread */
    private val running = mutableSetOf<PrintRun>()

    /**
     * Renders [page], asks about missing images, then opens the print dialog. Closes [page] when the print is over.
     *
     * @param darkTheme whether the app shows its dark theme, for the question about missing images
     */
    @MainThread
    fun print(activity: Activity, page: PrintPage, darkTheme: Boolean) {
        val run = PrintRun(activity, page, darkTheme) { running -= it }
        running += run
        run.start()
    }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Accessor {
        fun pagePrinter(): PagePrinter
    }
}

/** one print, from rendering until the print system is done */
private class PrintRun(
    private val activity: Activity,
    private val page: PrintPage,
    private val darkTheme: Boolean,
    private val onEnded: (PrintRun) -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val webView = WebView(activity)
    private var ended = false
    private var started = false
    private var sentToPrinter = false

    private val timeout = Runnable {
        Timber.w { "The print of $page was not ready after $PREPARE_TIMEOUT_MS ms" }
        fail(R.string.print_page_failed)
    }
    private val slowNotice = Runnable { Toast.makeText(activity, R.string.print_page_preparing, Toast.LENGTH_SHORT).show() }

    @SuppressLint("SetJavaScriptEnabled")
    fun start() {
        webView.settings.javaScriptEnabled = true
        webView.settings.allowFileAccess = false
        webView.settings.allowContentAccess = false
        webView.settings.domStorageEnabled = false
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                interceptPreviewRequest(view.context, request.url, page.resourceLoader)

            // nothing navigates the page away
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
        }
        webView.addJavascriptInterface(Bridge(), "MkDocsPrintBridge")
        handler.postDelayed(timeout, PREPARE_TIMEOUT_MS)
        handler.postDelayed(slowNotice, SLOW_NOTICE_MS)
        val locale = activity.resources.configuration.locales[0]
        webView.loadDataWithBaseURL(
            PreviewPage.baseUrl(page.sectionPath),
            PreviewPage.printHtml(PRINT_THEME, locale.toLanguageTag()),
            "text/html",
            "utf-8",
            null,
        )
    }

    /** called by `print.js` on a thread of the WebView */
    private inner class Bridge {
        @JavascriptInterface
        fun pageReady() {
            handler.post {
                // a reload of the page must not prepare it twice
                if (ended || started) return@post
                started = true
                webView.evaluateJavascript("MkDocsPrint.start(${JSONObject.quote(page.text)}, ${page.optionsJson()})", null)
            }
        }

        @JavascriptInterface
        fun ready(missingImagesJson: String) {
            val missing = parseNames(missingImagesJson)
            handler.post { onPrepared(missing) }
        }

        @JavascriptInterface
        fun failed(error: String) {
            Timber.w { "The print of $page failed in the page: $error" }
            handler.post { fail(R.string.print_page_failed) }
        }
    }

    private fun onPrepared(missingImages: List<String>) {
        if (ended) return
        handler.removeCallbacks(timeout)
        handler.removeCallbacks(slowNotice)
        if (activity.isFinishing || activity.isDestroyed) {
            end()
            return
        }
        if (missingImages.isEmpty()) {
            sendToPrinter()
            return
        }
        // the activity has the dark theme of the manifest, the app may show its light one
        MaterialAlertDialogBuilder(ContextThemeWrapper(activity, if (darkTheme) R.style.AppThemeDark else R.style.AppThemeLight))
            .setTitle(R.string.print_missing_images_title)
            .setMessage(missingImagesText(missingImages))
            .setPositiveButton(R.string.print_missing_images_print) { _, _ -> sendToPrinter() }
            .setNegativeButton(R.string.cancel, null)
            // also after Cancel; after Print the run is in the print system already
            .setOnDismissListener { if (!sentToPrinter) end() }
            .show()
    }

    private fun sendToPrinter() {
        if (ended || sentToPrinter) return
        sentToPrinter = true
        val printManager = activity.getSystemService(PrintManager::class.java)
        if (printManager == null) {
            fail(R.string.print_page_no_printing)
            return
        }
        val jobName = page.jobName
        val attributes = PrintAttributes.Builder()
            .setMediaSize(
                when (paperSizeFor(activity.resources.configuration.locales[0].country)) {
                    PaperSize.LETTER -> PrintAttributes.MediaSize.NA_LETTER
                    PaperSize.A4 -> PrintAttributes.MediaSize.ISO_A4
                }
            )
            .setColorMode(PrintAttributes.COLOR_MODE_COLOR)
            .build()
        try {
            printManager.print(jobName, EndingAdapter(webView.createPrintDocumentAdapter(jobName)) { end() }, attributes)
        } catch (e: IllegalStateException) {
            // the activity is no longer resumed
            Timber.w(e) { "Could not open the print dialog for $page" }
            fail(R.string.print_page_failed)
        }
    }

    private fun missingImagesText(names: List<String>): String {
        val resources = activity.resources
        if (names.size == 1) return resources.getString(R.string.print_missing_image_one, names.first())
        val shown = names.take(MISSING_NAMES_SHOWN).joinToString(", ") { "\"$it\"" }
        val more = names.size - MISSING_NAMES_SHOWN
        val list = if (more > 0) resources.getString(R.string.print_missing_images_more, shown, more) else shown
        return resources.getString(R.string.print_missing_images_many, names.size, list)
    }

    private fun fail(@StringRes message: Int) {
        if (ended) return
        if (!activity.isDestroyed) Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
        end()
    }

    private fun end() {
        if (ended) return
        ended = true
        handler.removeCallbacksAndMessages(null)
        webView.destroy()
        page.close()
        onEnded(this)
    }

    private fun parseNames(json: String): List<String> = try {
        val array = JSONArray(json)
        List(array.length()) { array.getString(it) }
    } catch (e: JSONException) {
        Timber.w(e) { "The print page reported missing images that can't be read" }
        emptyList()
    }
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

/** Prints [page] from a screen, see [PagePrinter.print] */
@MainThread
internal fun printPage(context: Context, page: PrintPage, darkTheme: Boolean) {
    val activity = context.findActivity()
    if (activity == null) {
        Timber.w { "No activity to print $page from" }
        page.close()
        return
    }
    EntryPointAccessors.fromApplication(context.applicationContext, PagePrinter.Accessor::class.java)
        .pagePrinter()
        .print(activity, page, darkTheme)
}
