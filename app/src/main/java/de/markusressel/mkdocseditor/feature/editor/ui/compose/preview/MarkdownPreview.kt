package de.markusressel.mkdocseditor.feature.editor.ui.compose.preview

import de.markusressel.mkdocseditor.feature.editor.ui.compose.ScrollToTop

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import java.util.concurrent.atomic.AtomicReference
import android.webkit.WebViewClient
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import de.markusressel.mkdocseditor.feature.editor.ui.compose.rememberEditorPalette
import de.markusressel.mkdocseditor.feature.editor.domain.ChangeTarget
import de.markusressel.mkdocseditor.feature.editor.domain.PageMeta
import de.markusressel.mkdocseditor.feature.editor.domain.PreviewBlock
import de.markusressel.mkdocseditor.feature.editor.domain.PreviewLayout
import de.markusressel.mkdocseditor.feature.editor.domain.PreviewLayoutBlock
import de.markusressel.mkdocseditor.feature.editor.domain.PreviewScroll
import de.markusressel.mkdocseditor.feature.editor.domain.SyncAnchor
import de.markusressel.mkdocseditor.feature.editor.domain.parsePageMeta
import de.markusressel.mkdocseditor.feature.editor.ui.compose.ScrollSync
import kotlinx.coroutines.delay
import org.json.JSONException
import org.json.JSONObject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import androidx.compose.runtime.collectAsState
import android.net.Uri
import com.github.ajalt.timberkt.Timber
import java.io.ByteArrayInputStream
import kotlin.math.ceil

/**
 * Loads the files of the wiki that the preview shows (images), by their wiki path
 */
fun interface PreviewResourceLoader {
    /**
     * Called on a background thread.
     *
     * @param encodedPath the URL encoded wiki path, starting with `/`
     * @return the file, or null if it does not exist or can't be loaded
     */
    fun load(encodedPath: String): WebResourceResponse?

    /**
     * The version of the 3D model at [encodedPath], null if it is none. The page puts it into the address of the
     * still, because the WebView keeps an image it loaded once for the same address. Called on a background thread.
     */
    fun modelVersion(encodedPath: String): String? = null

    /** changes whenever a 3D model of the wiki changes; the page then looks at the versions of its models again */
    val modelGeneration: Flow<Int> get() = flowOf(0)

    /**
     * Changes whenever a file of the wiki is added, moved or replaced, and is the same for the same files. The page puts
     * it into the addresses of its images, because the WebView keeps an image, or its failure, for the same address;
     * its missing images load again.
     */
    val imageGeneration: Flow<String> get() = flowOf("")
}

/**
 * A live preview of markdown, rendered on the device like in the web client, so it works
 * offline and shows unsaved text.
 *
 * @param text the markdown to show
 * @param sectionPath the folder of the document (`a/b`, empty for the root), for relative paths
 * @param resourceLoader loads the wiki files that the page asks for
 * @param onLinkClicked called with the target of a clicked link, as written in the markdown
 * @param onImageClicked called with the source of a clicked image that is not inside a link, as written in the markdown
 * @param onContentHeight with it, the page tells the height of its content in CSS pixels (dp), for a preview that
 * doesn't scroll itself but grows with its content, inside a column that scrolls. The page then wraps everything to
 * its width, never scrolls, and can't be zoomed, so that every drag goes to the column. Such a page has no scroll sync.
 * @param syncTarget the source line the page should show, and at which height, read in a snapshot, so that the page
 * moves along when it changes. The page keeps it there when it renders again or changes its size, until the user
 * scrolls it. Null leaves the page where it is.
 * @param onLayout called when the blocks of the page move, after it renders or changes its size
 * @param onScrolled called when the page scrolls, also when the app scrolls it, or when its content moves
 * @param onPageMeta called with the front matter of the text when it changes. While nobody sees the page, it reads
 * only the front matter, so this follows the text all the same.
 * @param change changed lines the page lights up for a moment, once for each new value
 * @param scrollToChange whether the page also puts the line of [change] at its top
 * @param onChangeShown called when the page has shown [change]
 * @param scrollToTop each new request scrolls the page to its top
 * @param onScrollToTopShown called when the page has taken [scrollToTop]
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun MarkdownPreview(
    text: String,
    sectionPath: String,
    resourceLoader: PreviewResourceLoader,
    onLinkClicked: (String) -> Unit,
    modifier: Modifier = Modifier,
    onImageClicked: (String) -> Unit = {},
    visible: Boolean = true,
    onContentHeight: ((Int) -> Unit)? = null,
    syncTarget: (() -> ScrollSync.PreviewTarget?)? = null,
    onLayout: ((PreviewLayout) -> Unit)? = null,
    onScrolled: ((PreviewScroll) -> Unit)? = null,
    onPageMeta: ((PageMeta) -> Unit)? = null,
    change: ChangeTarget? = null,
    scrollToChange: Boolean = true,
    onChangeShown: (() -> Unit)? = null,
    bottomSpaceDp: Int = 0,
    scrollToTop: ScrollToTop? = null,
    onScrollToTopShown: () -> Unit = {},
) {
    val context = LocalContext.current
    val palette = rememberEditorPalette()
    val colorScheme = MaterialTheme.colorScheme
    val theme = PreviewTheme(
        palette = palette,
        onSurface = colorScheme.onSurface,
        primary = colorScheme.primary,
        error = colorScheme.error,
        dark = colorScheme.background.luminance() < 0.5f,
    )

    val currentText by rememberUpdatedState(text)
    val currentLoader by rememberUpdatedState(resourceLoader)
    val currentOnLinkClicked by rememberUpdatedState(onLinkClicked)
    val currentOnImageClicked by rememberUpdatedState(onImageClicked)
    val currentVisible by rememberUpdatedState(visible)
    val currentOnContentHeight by rememberUpdatedState(onContentHeight)
    val currentSyncTarget by rememberUpdatedState(syncTarget)
    val currentOnLayout by rememberUpdatedState(onLayout)
    val currentOnScrolled by rememberUpdatedState(onScrolled)
    val currentOnPageMeta by rememberUpdatedState(onPageMeta)
    val currentOnChangeShown by rememberUpdatedState(onChangeShown)
    val currentBottomSpace by rememberUpdatedState(bottomSpaceDp)
    val currentOnScrollToTopShown by rememberUpdatedState(onScrollToTopShown)
    // sent again when the page loads again before it showed it
    val pendingChange = remember { arrayOfNulls<Pair<ChangeTarget, Boolean>>(1) }
    val growsWithContent = onContentHeight != null

    val state = remember { PreviewRenderState() }
    val modelGeneration by resourceLoader.modelGeneration.collectAsState(initial = 0)
    val imageGeneration by resourceLoader.imageGeneration.collectAsState(initial = "")
    // the page asks for it while it renders, off the main thread
    val currentImageGeneration = remember { AtomicReference("") }

    val webView = remember {
        WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            settings.javaScriptEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.domStorageEnabled = false
            settings.setSupportZoom(!growsWithContent)
            settings.builtInZoomControls = !growsWithContent
            // only the pinch, without the buttons on top of the page
            settings.displayZoomControls = false
            if (growsWithContent) {
                overScrollMode = View.OVER_SCROLL_NEVER
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
            }
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                    interceptPreviewRequest(view.context, request.url, currentLoader)

                // links are handled by the page script; nothing navigates the page away
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            }
            // without room a WebView that never had any paints over the views around it
            addOnLayoutChangeListener { view, left, top, right, bottom, _, _, _, _ ->
                view.visibility = if (right > left && bottom > top) View.VISIBLE else View.INVISIBLE
            }
            val mainHandler = Handler(Looper.getMainLooper())
            addJavascriptInterface(object {
                @JavascriptInterface
                fun openLink(href: String) {
                    mainHandler.post { currentOnLinkClicked(href) }
                }

                @JavascriptInterface
                fun openImage(src: String) {
                    mainHandler.post { currentOnImageClicked(src) }
                }

                /** synchronous: the page asks while it renders, and when an image fails */
                @JavascriptInterface
                fun imageGeneration(): String = currentImageGeneration.get()

                /** synchronous: the page asks while it renders */
                @JavascriptInterface
                fun modelVersion(url: String): String {
                    val uri = Uri.parse(url)
                    val path = PreviewPage.wikiPathOf(uri.host, uri.encodedPath) ?: return ""
                    return currentLoader.modelVersion(path).orEmpty()
                }

                @JavascriptInterface
                fun contentHeight(height: Double) {
                    mainHandler.post { currentOnContentHeight?.invoke(contentHeightDp(height)) }
                }

                @JavascriptInterface
                fun scrolled(json: String) {
                    val scroll = parsePreviewScroll(json) ?: return
                    mainHandler.post { currentOnScrolled?.invoke(scroll) }
                }

                @JavascriptInterface
                fun layout(json: String) {
                    val layout = parsePreviewLayout(json) ?: return
                    mainHandler.post { currentOnLayout?.invoke(layout) }
                }

                @JavascriptInterface
                fun pageMeta(json: String) {
                    val meta = parsePageMeta(json) ?: return
                    mainHandler.post { currentOnPageMeta?.invoke(meta) }
                }

                @JavascriptInterface
                fun changeShown() {
                    mainHandler.post {
                        pendingChange[0] = null
                        currentOnChangeShown?.invoke()
                    }
                }

                @JavascriptInterface
                fun pageReady() {
                    mainHandler.post {
                        setBottomSpace(currentBottomSpace)
                        state.onPageReady(currentText, ::renderMarkdown, currentVisible)
                        if (!currentVisible && currentOnPageMeta != null) state.readMeta(currentText, ::readMeta)
                        // a new page starts at the top
                        currentSyncTarget?.invoke()?.let { scrollToLine(it.anchor, smooth = false) }
                        pendingChange[0]?.let { (target, scroll) -> showChange(target, scroll) }
                    }
                }
            }, "MkDocsPreviewBridge")
        }
    }

    LaunchedEffect(modelGeneration) { webView.refreshModels() }

    LaunchedEffect(imageGeneration) {
        currentImageGeneration.set(imageGeneration)
        webView.retryMissingImages()
    }

    DisposableEffect(webView) {
        onDispose {
            state.dispose()
            webView.destroy()
        }
    }

    // a new page for another folder or theme; the text follows when it has loaded
    LaunchedEffect(sectionPath, theme) {
        state.onPageLoading()
        webView.loadDataWithBaseURL(
            PreviewPage.baseUrl(sectionPath),
            PreviewPage.html(theme, embedded = growsWithContent),
            "text/html",
            "utf-8",
            null,
        )
    }

    LaunchedEffect(bottomSpaceDp) { webView.setBottomSpace(bottomSpaceDp) }

    // re-render at most every 150 ms while typing
    LaunchedEffect(text) {
        delay(150)
        if (currentVisible) {
            state.show(text, webView::renderMarkdown)
        } else if (currentOnPageMeta != null) {
            state.readMeta(text, webView::readMeta)
        }
    }

    // nobody sees the page while typing without a split, so it catches up when it comes back
    LaunchedEffect(visible) {
        if (visible) state.show(currentText, webView::renderMarkdown)
    }

    LaunchedEffect(webView) {
        snapshotFlow { currentSyncTarget?.invoke() }
            .collect { target ->
                // without a target the page stays where it is, also when it renders again
                if (target == null) webView.stopSync() else webView.scrollToLine(target.anchor, target.smooth)
            }
    }

    LaunchedEffect(webView, change) {
        val target = change ?: return@LaunchedEffect
        pendingChange[0] = target to scrollToChange
        webView.showChange(target, scrollToChange)
    }

    LaunchedEffect(webView, scrollToTop) {
        val request = scrollToTop ?: return@LaunchedEffect
        webView.evaluateJavascript("window.MkDocsPreview && MkDocsPreview.scrollToTop(${request.animate})", null)
        currentOnScrollToTopShown()
    }

    AndroidView(modifier = modifier, factory = { webView })
}

/**
 * Answers a request of a page of [PreviewPage]: its scripts and styles from the assets, the files of the wiki from
 * [loader]. Called on a background thread.
 *
 * @return null for a request the WebView loads itself (images from the internet)
 */
internal fun interceptPreviewRequest(context: Context, url: Uri, loader: PreviewResourceLoader): WebResourceResponse? {
    PreviewPage.assetOf(url.host, url.encodedPath)?.let { asset ->
        return WebResourceResponse(
            if (asset.endsWith(".css")) "text/css" else "application/javascript",
            "utf-8",
            context.assets.open(asset),
        )
    }
    PreviewPage.wikiPathOf(url.host, url.encodedPath)?.let { path ->
        return loader.load(path) ?: notFound()
    }
    return null
}

/**
 * Rounds up, so that the view is never a fraction of a pixel lower than the page: that fraction would let the page
 * scroll itself and take drags from the column around it
 */
internal fun contentHeightDp(cssPixels: Double): Int = ceil(cssPixels).toInt()

private fun WebView.scrollToLine(anchor: SyncAnchor, smooth: Boolean) {
    // the page may still be loading, and then catches up when it is ready
    evaluateJavascript(
        "window.MkDocsPreview && MkDocsPreview.scrollToLine(${anchor.line}, ${anchor.viewportFraction}, $smooth)",
        null,
    )
}

private fun WebView.showChange(target: ChangeTarget, scroll: Boolean) {
    val ranges = target.ranges.joinToString(",", "[", "]") { "[${it.start},${it.end}]" }
    // the page may still be loading, and then gets it again when it is ready
    evaluateJavascript("window.MkDocsPreview && MkDocsPreview.showChange(${target.line}, $ranges, $scroll)", null)
}

private fun WebView.stopSync() {
    evaluateJavascript("window.MkDocsPreview && MkDocsPreview.stopSync()", null)
}

/** @return null for a report that can't be read */
private fun parsePreviewLayout(json: String): PreviewLayout? = try {
    val report = JSONObject(json)
    val blocks = report.getJSONArray("blocks")
    PreviewLayout(
        blocks = List(blocks.length()) { index ->
            val block = blocks.getJSONArray(index)
            PreviewLayoutBlock(line = block.getInt(0), top = block.getDouble(1).toFloat())
        },
        scrollHeight = report.getDouble("scrollHeight").toFloat(),
    )
} catch (e: JSONException) {
    Timber.w(e) { "The preview reported a layout that can't be read" }
    null
}

/** @return null for a report that can't be read */
private fun parsePreviewScroll(json: String): PreviewScroll? = try {
    val report = JSONObject(json)
    val blocks = report.getJSONArray("blocks")
    PreviewScroll(
        blocks = List(blocks.length()) { index ->
            val block = blocks.getJSONArray(index)
            PreviewBlock(line = block.getInt(0), top = block.getDouble(1).toFloat(), bottom = block.getDouble(2).toFloat())
        },
        height = report.getDouble("height").toFloat(),
        scrollY = report.getDouble("scrollY").toFloat(),
        scrollHeight = report.getDouble("scrollHeight").toFloat(),
        byUser = report.getBoolean("byUser"),
    )
} catch (e: JSONException) {
    Timber.w(e) { "The preview reported a scroll that can't be read" }
    null
}

/** room below the end of the page, so a button over the page does not cover its last lines; a CSS pixel is a dp */
private fun WebView.setBottomSpace(dp: Int) {
    evaluateJavascript("window.MkDocsPreview && MkDocsPreview.setBottomSpace($dp)", null)
}

private fun WebView.refreshModels() {
    evaluateJavascript("window.MkDocsPreview && MkDocsPreview.refreshModels()", null)
}

private fun WebView.retryMissingImages() {
    evaluateJavascript("window.MkDocsPreview && MkDocsPreview.retryMissingImages()", null)
}

private fun WebView.renderMarkdown(text: String) {
    evaluateJavascript("MkDocsPreview.render(${JSONObject.quote(text)})", null)
}

private fun WebView.readMeta(text: String) {
    evaluateJavascript("MkDocsPreview.readMeta(${JSONObject.quote(text)})", null)
}

private fun notFound() =
    WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
