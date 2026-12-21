package de.markusressel.mkdocseditor.feature.print.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.ContextThemeWrapper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.annotation.MainThread
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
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
import de.markusressel.mkdocseditor.feature.editor.ui.compose.preview.PreviewPage
import de.markusressel.mkdocseditor.feature.print.domain.PrintPage
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * `prepareForPrint` gives up on an image after 90 s (60 s for its picture, a thumbnail and then the original, and 30 s
 * to load it) and on the fonts after 10 s; this is for a page that hangs
 */
private const val PREPARE_TIMEOUT_MS = 150_000L

/** a page that is not ready by then says that it is being prepared */
private const val SLOW_NOTICE_MS = 1_500L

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
                end()
            } else {
                // the print system drops the adapter while the activity goes: the WebView must outlive that
                handler.post { end() }
            }
        }
    }

    /** called by `print.js` on a thread of the WebView */
    @VisibleForTesting
    internal val bridge = Bridge()

    fun start() {
        // an activity that is gone already would never say so
        if (activity.lifecycle.currentState == Lifecycle.State.DESTROYED) {
            end()
            return
        }
        activity.lifecycle.addObserver(lifecycleObserver)
        handler.postDelayed(timeout, PREPARE_TIMEOUT_MS)
        handler.postDelayed(slowNotice, SLOW_NOTICE_MS)
        webView.loadPrintTemplate(PreviewPage.baseUrl(page.sectionPath), page.resourceLoader, bridge)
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
            .setMessage(missingImagesText(activity.resources, missingImages))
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
        try {
            sender.send(activity, page.jobName, webView, printAttributes(activity)) { end() }
        } catch (e: IllegalStateException) {
            // no print service, or the activity is no longer resumed
            Timber.w(e) { "Could not open the print dialog for $page" }
            fail(R.string.print_page_failed)
        }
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
