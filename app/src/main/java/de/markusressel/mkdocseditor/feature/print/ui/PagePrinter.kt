package de.markusressel.mkdocseditor.feature.print.ui

import android.annotation.SuppressLint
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
import android.view.ContextThemeWrapper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.annotation.MainThread
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.github.ajalt.timberkt.Timber
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.auth.common.ui.compose.findActivity
import de.markusressel.mkdocseditor.feature.editor.ui.compose.highlight.EditorPalette
import de.markusressel.mkdocseditor.feature.editor.ui.compose.preview.PreviewPage
import de.markusressel.mkdocseditor.feature.editor.ui.compose.preview.PreviewTheme
import de.markusressel.mkdocseditor.feature.editor.ui.compose.preview.interceptPreviewRequest
import de.markusressel.mkdocseditor.feature.print.domain.PaperSize
import de.markusressel.mkdocseditor.feature.print.domain.PrintPage
import de.markusressel.mkdocseditor.feature.print.domain.paperSizeFor
import kotlinx.coroutines.launch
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

/** Hands a prepared page to the print system: [PrintManager] in the app, a fake in tests */
internal fun interface PrintSender {
    /**
     * @param webView the prepared page
     * @param onFinished to call when the print system is done with the page; it ends the run
     */
    fun send(activity: ComponentActivity, jobName: String, webView: WebView, attributes: PrintAttributes, onFinished: () -> Unit)
}

private val SYSTEM_PRINT_DIALOG = PrintSender { activity, jobName, webView, attributes, onFinished ->
    val printManager = activity.getSystemService(PrintManager::class.java)
        ?: throw IllegalStateException("This device has no print service")
    printManager.print(jobName, EndingAdapter(webView.createPrintDocumentAdapter(jobName), onFinished), attributes)
}

/**
 * Prints a page with the system print dialog, which also saves it as a PDF (`docs/pdf.md` of the backend, section 5).
 * The page renders in a WebView without a window, as in Android's guide "Printing HTML documents". The WebView has
 * to live until the print system is done with it, which can be after the screen that started the print is gone, so
 * the prints that are not over are kept here, until the print system is done or the activity goes.
 */
@Singleton
internal class PagePrinter @VisibleForTesting constructor(private val sender: PrintSender) {
    @Inject
    constructor() : this(SYSTEM_PRINT_DIALOG)

    /** only touched on the main thread */
    private val running = mutableListOf<PrintRun>()

    /** whether a print of the page is on its way, from rendering until the print system is done with it */
    @MainThread
    fun isPrinting(documentId: String): Boolean = running.any { it.documentId == documentId }

    /** the prints on their way, for tests */
    @VisibleForTesting
    internal val runs: List<PrintRun> get() = running.toList()

    /**
     * Renders [page], asks about missing images, then opens the print dialog. Closes [page] when the print is over, or
     * at once when the same page is printing already.
     *
     * @param darkTheme whether the app shows its dark theme, for the question about missing images
     */
    @MainThread
    fun print(activity: ComponentActivity, page: PrintPage, darkTheme: Boolean) {
        // a second tap on the menu entry
        if (isPrinting(page.documentId)) {
            page.close()
            return
        }
        val run = PrintRun(activity, page, darkTheme, sender) { running -= it }
        running += run
        run.start()
    }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Accessor {
        fun pagePrinter(): PagePrinter
    }
}

/**
 * One print, from rendering until the print system is done. It ends with the activity: the WebView, the dialog and the
 * print system all need it, and a run that outlived it would keep it in memory.
 */
@VisibleForTesting
internal class PrintRun(
    private val activity: ComponentActivity,
    private val page: PrintPage,
    private val darkTheme: Boolean,
    private val sender: PrintSender,
    private val onEnded: (PrintRun) -> Unit,
) {
    val documentId: String get() = page.documentId

    private val handler = Handler(Looper.getMainLooper())
    private val webView = WebView(activity)
    private var ended = false
    private var started = false
    private var sentToPrinter = false
    private var dialog: AlertDialog? = null

    private val timeout = Runnable {
        Timber.w { "The print of $page was not ready after $PREPARE_TIMEOUT_MS ms" }
        fail(R.string.print_page_failed)
    }
    private val slowNotice = Runnable { Toast.makeText(activity, R.string.print_page_preparing, Toast.LENGTH_SHORT).show() }

    private val lifecycleObserver = object : DefaultLifecycleObserver {
        override fun onDestroy(owner: LifecycleOwner) {
            dialog?.dismiss()
            // rotated or closed before the print dialog opened: the print is gone with it, and says so
            if (!sentToPrinter) {
                Toast.makeText(activity.applicationContext, R.string.print_page_cancelled, Toast.LENGTH_SHORT).show()
            }
            end()
        }
    }

    /** called by `print.js` on a thread of the WebView */
    @VisibleForTesting
    internal val bridge = Bridge()

    @SuppressLint("SetJavaScriptEnabled")
    fun start() {
        // an activity that is gone already would never say so
        if (activity.lifecycle.currentState == Lifecycle.State.DESTROYED) {
            end()
            return
        }
        activity.lifecycle.addObserver(lifecycleObserver)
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
        webView.addJavascriptInterface(bridge, "MkDocsPrintBridge")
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

    internal inner class Bridge {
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
        // the user may have left the app meanwhile: the dialogs wait until they are back
        activity.lifecycleScope.launch {
            activity.withResumed {
                if (missingImages.isEmpty()) sendToPrinter() else askAboutMissing(missingImages)
            }
        }
    }

    private fun askAboutMissing(missingImages: List<String>) {
        if (ended) return
        // the activity has the dark theme of the manifest, the app may show its light one
        dialog = MaterialAlertDialogBuilder(ContextThemeWrapper(activity, if (darkTheme) R.style.AppThemeDark else R.style.AppThemeLight))
            .setTitle(R.string.print_missing_images_title)
            .setMessage(missingImagesText(missingImages))
            .setPositiveButton(R.string.print_missing_images_print) { _, _ -> sendToPrinter() }
            .setNegativeButton(R.string.cancel, null)
            .setOnCancelListener { end() }
            // also after Cancel; after Print the run is in the print system already
            .setOnDismissListener {
                dialog = null
                if (!sentToPrinter) end()
            }
            .show()
    }

    private fun sendToPrinter() {
        if (ended || sentToPrinter) return
        sentToPrinter = true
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
            sender.send(activity, jobName, webView, attributes) { end() }
        } catch (e: IllegalStateException) {
            // no print service, or the activity is no longer resumed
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
        activity.lifecycle.removeObserver(lifecycleObserver)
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
    val activity = context.findActivity() as? ComponentActivity
    if (activity == null) {
        Timber.w { "No activity to print $page from" }
        page.close()
        return
    }
    EntryPointAccessors.fromApplication(context.applicationContext, PagePrinter.Accessor::class.java)
        .pagePrinter()
        .print(activity, page, darkTheme)
}
