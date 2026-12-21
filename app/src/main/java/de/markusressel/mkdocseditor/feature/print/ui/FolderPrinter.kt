package de.markusressel.mkdocseditor.feature.print.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.annotation.MainThread
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.github.ajalt.timberkt.Timber
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.auth.common.ui.compose.findActivity
import de.markusressel.mkdocseditor.feature.editor.ui.compose.preview.PreviewPage
import de.markusressel.mkdocseditor.feature.print.domain.FolderPrint
import de.markusressel.mkdocseditor.feature.print.domain.FolderPrintPlan
import de.markusressel.mkdocseditor.feature.print.domain.PrintFolderUseCase
import de.markusressel.mkdocseditor.feature.print.domain.planFolderPrint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/** rendering the pages and counting their pictures; the pictures themselves have no limit, each gives up after 30 s */
private const val RENDER_TIMEOUT_MS = 60_000L

/** gets the pages of a folder for a print, see [PrintFolderUseCase] */
internal typealias FolderCollector =
    suspend (sectionId: String, progress: (done: Int, total: Int) -> Unit) -> PrintFolderUseCase.Outcome

/** What the dialog of a folder print shows */
internal sealed interface FolderPrintStep {
    /** getting the texts of the pages, and then rendering them */
    data class Collecting(val done: Int, val total: Int) : FolderPrintStep

    /** what would be printed, for the user to confirm */
    data class Ready(val plan: FolderPrintPlan) : FolderPrintStep

    /** loading the pictures; [total] is 0 until the renderer says */
    data class Printing(val done: Int, val total: Int) : FolderPrintStep

    /** some pictures could not be loaded: print anyway? */
    data class Missing(val names: List<String>) : FolderPrintStep
}

/** @param title the name of the folder, for the dialog */
internal data class FolderPrintState(val title: String, val step: FolderPrintStep)

/**
 * Prints a folder as one document with the system print dialog (`docs/pdf.md` of the backend, section 7): gets the
 * pages, says how many pages and pictures it prints, then prints them from a WebView without a window, as
 * [PagePrinter] does for a page. Its dialog shows [state]; the run ends with the activity.
 */
@Singleton
internal class FolderPrinter @VisibleForTesting constructor(
    private val sender: PrintSender,
    private val collect: FolderCollector,
) {
    @Inject
    constructor(printFolder: PrintFolderUseCase) : this(SYSTEM_PRINT_DIALOG, { id, progress -> printFolder(id, progress) })

    private val _state = MutableStateFlow<FolderPrintState?>(null)

    /** the dialog of the print that is not in the print system yet; null without one */
    val state: StateFlow<FolderPrintState?> = _state.asStateFlow()

    /** only touched on the main thread */
    private val running = mutableListOf<FolderPrintRun>()

    /** the prints on their way, for tests */
    @VisibleForTesting
    internal val runs: List<FolderPrintRun> get() = running.toList()

    /** the run the dialog belongs to */
    private val asking: FolderPrintRun? get() = running.firstOrNull { !it.inPrintSystem }

    /**
     * Starts a print of a folder; nothing while the dialog of another one is open
     *
     * @param title the name of the folder, for the dialog until the pages are there
     */
    @MainThread
    fun print(activity: ComponentActivity, sectionId: String, title: String) {
        if (asking != null) return
        val run = FolderPrintRun(
            activity = activity,
            sectionId = sectionId,
            title = title,
            sender = sender,
            collect = collect,
            onState = { run, state -> if (asking === run) _state.value = state },
            onEnded = { run ->
                running -= run
                if (asking == null) _state.value = null
            },
        )
        running += run
        run.start()
    }

    /** the user confirmed the dialog: prints, or prints although pictures are missing */
    @MainThread
    fun confirm() {
        asking?.confirm()
    }

    /** the user closed the dialog */
    @MainThread
    fun cancel() {
        asking?.cancel()
    }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Accessor {
        fun folderPrinter(): FolderPrinter
    }
}

/**
 * One folder print, from getting the pages until the print system is done. It ends with the activity, as a
 * [PrintRun] does.
 */
@VisibleForTesting
internal class FolderPrintRun(
    private val activity: ComponentActivity,
    private val sectionId: String,
    private var title: String,
    private val sender: PrintSender,
    private val collect: FolderCollector,
    private val onState: (FolderPrintRun, FolderPrintState?) -> Unit,
    private val onEnded: (FolderPrintRun) -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val webView = WebView(activity)
    private var ended = false
    private var rendering = false
    private var collecting: Job? = null
    private var print: FolderPrint? = null
    private var step: FolderPrintStep = FolderPrintStep.Collecting(0, 0)

    /** handed to the print system, the dialog is gone */
    var inPrintSystem = false
        private set

    private val timeout = Runnable {
        Timber.w { "The pages of the folder print of $sectionId were not rendered after $RENDER_TIMEOUT_MS ms" }
        fail(R.string.print_folder_failed)
    }

    private val lifecycleObserver = object : DefaultLifecycleObserver {
        override fun onDestroy(owner: LifecycleOwner) {
            if (!inPrintSystem) {
                // rotated or closed before the print dialog opened: the print is gone with it, and says so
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
        show(FolderPrintStep.Collecting(0, 0))
        collecting = activity.lifecycleScope.launch {
            val outcome = try {
                collect(sectionId) { done, total ->
                    handler.post { if (step is FolderPrintStep.Collecting && !rendering) show(FolderPrintStep.Collecting(done, total)) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e) { "Could not get the pages of folder $sectionId for the print" }
                PrintFolderUseCase.Outcome.Failed(R.string.print_folder_failed)
            }
            onCollected(outcome)
        }
    }

    private fun onCollected(outcome: PrintFolderUseCase.Outcome) {
        when (outcome) {
            is PrintFolderUseCase.Outcome.Failed -> fail(outcome.message)
            is PrintFolderUseCase.Outcome.Ready -> {
                val print = outcome.print
                if (ended) {
                    print.close()
                    return
                }
                this.print = print
                title = print.title
                if (print.pages.isEmpty()) {
                    showPlan(planFolderPrint(print, emptyList()))
                    return
                }
                rendering = true
                handler.postDelayed(timeout, RENDER_TIMEOUT_MS)
                // the pictures arrive with their paths from the top of the wiki
                webView.loadPrintTemplate(PreviewPage.baseUrl(""), print.resourceLoader, bridge)
            }
        }
    }

    /** renders the pages one by one, each counting its pictures */
    private fun render(print: FolderPrint) {
        val images = IntArray(print.pages.size)
        var answered = 0
        print.pages.forEachIndexed { index, page ->
            webView.evaluateJavascript("MkDocsPrint.addPage(${JSONObject.quote(page.text)})") { result ->
                if (ended) return@evaluateJavascript
                // -1, or nothing after an error: the bridge says why
                images[index] = result?.toIntOrNull() ?: -1
                if (++answered == print.pages.size && images.all { it >= 0 }) {
                    handler.removeCallbacks(timeout)
                    showPlan(planFolderPrint(print, images.toList()))
                }
            }
        }
    }

    private fun showPlan(plan: FolderPrintPlan) = show(FolderPrintStep.Ready(plan))

    fun confirm() {
        if (ended || inPrintSystem) return
        when (val current = step) {
            is FolderPrintStep.Ready -> {
                val print = print ?: return
                if (current.plan.printed.isEmpty()) return
                show(FolderPrintStep.Printing(0, current.plan.images))
                webView.evaluateJavascript("MkDocsPrint.printFolder(${print.optionsJson(current.plan.printed)})", null)
            }
            is FolderPrintStep.Missing -> sendWhenResumed()
            else -> Unit
        }
    }

    fun cancel() {
        if (ended || inPrintSystem) return
        // stops the pictures that are loading; the WebView goes right after
        if (step is FolderPrintStep.Printing) webView.evaluateJavascript("MkDocsPrint.cancel()", null)
        end()
    }

    internal inner class Bridge {
        @JavascriptInterface
        fun pageReady() {
            handler.post {
                // a reload of the page must not render it twice
                val print = print
                if (ended || print == null || step !is FolderPrintStep.Collecting || !rendering) return@post
                rendering = false
                render(print)
            }
        }

        @JavascriptInterface
        fun progress(done: Int, total: Int) {
            handler.post { if (!ended && step is FolderPrintStep.Printing) show(FolderPrintStep.Printing(done, total)) }
        }

        @JavascriptInterface
        fun ready(missingImagesJson: String) {
            val missing = parseNames(missingImagesJson)
            handler.post { onPrepared(missing) }
        }

        @JavascriptInterface
        fun failed(error: String) {
            Timber.w { "The folder print of $sectionId failed in the page: $error" }
            handler.post { fail(R.string.print_folder_failed) }
        }
    }

    private fun onPrepared(missingImages: List<String>) {
        if (ended || step !is FolderPrintStep.Printing) return
        if (missingImages.isEmpty()) sendWhenResumed() else show(FolderPrintStep.Missing(missingImages))
    }

    /** the print dialog needs the activity in front: the user may have left the app meanwhile */
    private fun sendWhenResumed() {
        activity.lifecycleScope.launch {
            activity.withResumed { sendToPrinter() }
        }
    }

    private fun sendToPrinter() {
        val print = print
        if (ended || inPrintSystem || print == null) return
        // the dialog goes before the run stops being the one it belongs to
        onState(this, null)
        inPrintSystem = true
        try {
            sender.send(activity, print.jobName, webView, printAttributes(activity)) { end() }
        } catch (e: IllegalStateException) {
            // no print service, or the activity is no longer resumed
            Timber.w(e) { "Could not open the print dialog for $print" }
            fail(R.string.print_folder_failed)
        }
    }

    private fun show(step: FolderPrintStep) {
        this.step = step
        if (!inPrintSystem) onState(this, FolderPrintState(title, step))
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
        collecting?.cancel()
        activity.lifecycle.removeObserver(lifecycleObserver)
        webView.destroy()
        print?.close()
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

/** Prints a folder from a screen, see [FolderPrinter.print] */
@MainThread
internal fun printFolder(context: Context, sectionId: String, title: String) {
    val activity = context.findActivity() as? ComponentActivity
    if (activity == null) {
        Timber.w { "No activity to print folder $sectionId from" }
        return
    }
    EntryPointAccessors.fromApplication(context.applicationContext, FolderPrinter.Accessor::class.java)
        .folderPrinter()
        .print(activity, sectionId, title)
}
