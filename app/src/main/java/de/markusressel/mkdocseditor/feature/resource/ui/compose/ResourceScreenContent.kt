package de.markusressel.mkdocseditor.feature.resource.ui.compose

import android.text.format.DateFormat
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.outlined.CenterFocusStrong
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DriveFileRenameOutline
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.outlined.Fullscreen
import androidx.compose.material.icons.outlined.FullscreenExit
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.common.ui.compose.TabContentScaffold
import de.markusressel.mkdocseditor.feature.common.ui.compose.TransferProgressBar
import de.markusressel.mkdocseditor.feature.common.ui.compose.topbar.MkDocsEditorTopAppBar
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceData
import de.markusressel.mkdocseditor.feature.filebrowser.data.ResourceKind
import de.markusressel.mkdocseditor.feature.filebrowser.data.resourceKind
import de.markusressel.mkdocseditor.feature.filebrowser.ui.ItemAction
import de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.dialog.BacklinkRow
import de.markusressel.mkdocseditor.feature.model.domain.dimensionsOf
import de.markusressel.mkdocseditor.feature.model.domain.formatCount
import de.markusressel.mkdocseditor.feature.model.domain.isModel
import de.markusressel.mkdocseditor.feature.model.domain.isOpenScad
import de.markusressel.mkdocseditor.feature.model.ui.compose.ModelViewer
import de.markusressel.mkdocseditor.feature.resource.data.Zoom
import de.markusressel.mkdocseditor.feature.resource.domain.ResourceLookup
import de.markusressel.mkdocseditor.feature.resource.domain.TextPreview
import de.markusressel.mkdocseditor.feature.resource.ui.ResourceViewModel.Preview
import de.markusressel.mkdocseditor.feature.resource.ui.ResourceViewModel.UiEvent
import de.markusressel.mkdocseditor.feature.resource.ui.ResourceViewModel.UiState
import de.markusressel.mkdocseditor.feature.resource.ui.ResourceViewModel.UsedBy
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFile
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingState
import de.markusressel.mkdocseditor.util.compose.CombinedPreview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.nio.file.Path
import java.util.Date

@Composable
internal fun ResourceScreenContent(uiState: UiState, onUiEvent: (UiEvent) -> Unit, onBack: () -> Unit) {
    val found = uiState.lookup as? ResourceLookup.Found
    TabContentScaffold(
        topBar = { MkDocsEditorTopAppBar(title = found?.resource?.name.orEmpty(), canGoBack = true, onBackClicked = onBack) },
    ) { paddingValues ->
        Column(modifier = Modifier.fillMaxSize().padding(paddingValues)) {
            uiState.transfer?.let { TransferProgressBar(progress = it, onCancel = { onUiEvent(UiEvent.CancelTransfer) }) }
            when (val lookup = uiState.lookup) {
                ResourceLookup.Pending -> LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                ResourceLookup.Missing -> Text(
                    text = stringResource(R.string.resource_not_found),
                    modifier = Modifier.fillMaxWidth().padding(32.dp).testTag("resource-not-found"),
                    textAlign = TextAlign.Center,
                )

                is ResourceLookup.Found -> FoundResource(lookup, uiState, onUiEvent)
            }
        }
    }
}

@Composable
private fun FoundResource(found: ResourceLookup.Found, uiState: UiState, onUiEvent: (UiEvent) -> Unit) {
    val resource = found.resource
    when (val preview = uiState.preview) {
        is Preview.Model -> return ModelPage(found, preview, uiState, onUiEvent)
        is Preview.Image -> return ImagePage(found, preview, uiState, onUiEvent)
        is Preview.Svg -> return VisualPage(found, uiState, onUiEvent, VisualKind.Drawing) { modifier, reset ->
            ZoomableSvg(preview.markup, reset, modifier)
        }

        else -> Unit
    }
    val pdf = (uiState.preview as? Preview.Pdf)?.let { rememberPdfDocument(it.file) }
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        item(key = "header") { Header(found) }
        uiState.replacement?.let { item(key = "replacement") { Replacement(it, onUiEvent, Modifier.padding(horizontal = 4.dp)) } }
        item(key = "actions") { Actions(onUiEvent, uiState.replacing) }
        preview(resource, uiState, pdf)
        item(key = "facts") { Facts(found, uiState.replacement) }
        usedBy(uiState.usedBy, onUiEvent)
    }
}

@Composable
private fun Header(found: ResourceLookup.Found) {
    Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Outlined.InsertDriveFile, contentDescription = null, modifier = Modifier.size(32.dp))
        Column(modifier = Modifier.padding(start = 16.dp)) {
            Text(found.resource.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.testTag("resource-title"))
            Text(
                text = found.folder.ifEmpty { stringResource(R.string.resource_picker_top_folder) },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Actions(onUiEvent: (UiEvent) -> Unit, replacing: Boolean, withOpen: Boolean = true) {
    FlowRow(
        modifier = Modifier.padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (withOpen) {
            Action(Icons.Outlined.OpenInNew, R.string.model_open_with, "resource-open") { onUiEvent(UiEvent.OpenWithClicked) }
            Action(Icons.Outlined.Share, R.string.resource_share, "resource-share") { onUiEvent(UiEvent.ShareClicked) }
        }
        Action(Icons.Outlined.ContentCopy, R.string.resource_copy_path, "resource-copy-path") { onUiEvent(UiEvent.CopyPathClicked) }
        Action(Icons.Outlined.DriveFileRenameOutline, R.string.item_action_rename, "resource-rename") {
            onUiEvent(UiEvent.ActionClicked(ItemAction.Rename))
        }
        Action(Icons.AutoMirrored.Outlined.DriveFileMove, R.string.item_action_move, "resource-move") {
            onUiEvent(UiEvent.ActionClicked(ItemAction.Move))
        }
        Action(Icons.Outlined.UploadFile, R.string.resource_replace, "resource-replace", enabled = !replacing) {
            onUiEvent(UiEvent.ReplaceClicked)
        }
        Action(Icons.Outlined.Delete, R.string.item_action_delete, "resource-delete", destructive = true) {
            onUiEvent(UiEvent.ActionClicked(ItemAction.Delete))
        }
    }
}

@Composable
private fun Action(icon: ImageVector, text: Int, tag: String, destructive: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.testTag(tag),
        colors = if (destructive) {
            ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
        } else {
            ButtonDefaults.outlinedButtonColors()
        },
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
        Text(stringResource(text), modifier = Modifier.padding(start = 8.dp))
    }
}

/** the page shows a new version that is only on this device yet */
@Composable
private fun Replacement(replacement: PendingFile, onUiEvent: (UiEvent) -> Unit, modifier: Modifier = Modifier) {
    val failed = replacement.state == PendingState.Failed
    Surface(
        modifier = modifier.padding(12.dp).testTag("resource-replacement"),
        shape = MaterialTheme.shapes.medium,
        color = if (failed) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Row(modifier = Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(if (failed) R.string.resource_replacement_failed else R.string.resource_replacement_waiting),
                modifier = Modifier.weight(1f).padding(vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
            TextButton(onClick = { onUiEvent(UiEvent.UploadsClicked) }) { Text(stringResource(R.string.uploads_action)) }
        }
    }
}

private fun LazyListScope.preview(resource: ResourceData, uiState: UiState, pdf: Result<PdfDocument>?) {
    uiState.previewProgress?.let { progress ->
        item(key = "preview-progress") { TransferProgressBar(progress = progress, onCancel = null) }
    }
    when (val preview = uiState.preview) {
        Preview.None -> Unit
        Preview.Loading -> if (uiState.previewProgress == null) item(key = "preview-loading") { Loading() }
        Preview.Failed -> item(key = "preview-failed") { Note(R.string.resource_preview_failed) }
        Preview.TooLarge -> item(key = "preview-too-large") { Note(R.string.resource_preview_too_large) }
        is Preview.RenderFailed -> item(key = "preview-render-failed") { RenderFailed(preview.message) }
        is Preview.Text -> {
            item(key = "text-top") { Box(modifier = Modifier.height(16.dp)) }
            textFilePreview(preview.text)
        }
        is Preview.Pdf -> when {
            pdf == null -> item(key = "preview-loading") { Loading() }
            pdf.isFailure -> item(key = "preview-failed") { Note(R.string.resource_preview_failed) }
            else -> {
                item(key = "pdf-top") { Box(modifier = Modifier.height(12.dp)) }
                pdfPages(pdf.getOrThrow(), resource.name)
            }
        }

        // they get the whole page, see VisualPage
        is Preview.Model, is Preview.Image, is Preview.Svg -> Unit
    }
}

/** what a [VisualPage] shows: the button and the hint differ */
private enum class VisualKind(val reset: Int, val gestures: Int) {
    Model(R.string.model_reset_view, R.string.model_gestures),
    Image(R.string.resource_whole_image, R.string.resource_zoom_gestures),
    // a page with width=device-width does not zoom by double tap in a WebView
    Drawing(R.string.resource_whole_image, R.string.resource_drawing_gestures),
}

@Composable
private fun ModelPage(found: ResourceLookup.Found, preview: Preview.Model, uiState: UiState, onUiEvent: (UiEvent) -> Unit) {
    val mesh = preview.mesh
    VisualPage(
        found = found,
        uiState = uiState,
        onUiEvent = onUiEvent,
        kind = VisualKind.Model,
        label = stringResource(R.string.model_dimensions, dimensionsOf(mesh.bounds), formatCount(mesh.triangleCount)),
        // the camera is in the ViewModel, so the page and the full screen view share it
        onReset = { onUiEvent(UiEvent.ResetViewClicked) },
    ) { modifier, _ ->
        ModelViewer(mesh = mesh, resetKey = uiState.resetKey, view = uiState.modelView, modifier = modifier.testTag("resource-model"))
    }
}

@Composable
private fun ImagePage(found: ResourceLookup.Found, preview: Preview.Image, uiState: UiState, onUiEvent: (UiEvent) -> Unit) {
    val image = rememberImage(preview.file)
    // here, not in the view: entering full screen makes a new one, and must not show the whole image again
    val zoom = remember { mutableStateOf(Zoom()) }
    VisualPage(found, uiState, onUiEvent, VisualKind.Image, onReset = { zoom.value = Zoom() }) { modifier, _ ->
        val drawable = image?.getOrNull()
        when {
            image == null -> Box(modifier = modifier, contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            drawable == null -> Box(modifier = modifier, contentAlignment = Alignment.Center) { Note(R.string.resource_preview_failed) }
            else -> ZoomableImage(drawable, found.resource.name, zoom, modifier)
        }
    }
}

/**
 * A model, an image or a drawing fills the page, so turning or zooming it never scrolls anything and a large screen
 * shows it large. Resetting the view, full screen, opening it elsewhere and sharing it float over it; the facts, what
 * uses it and the other actions are in a sheet.
 *
 * @param content gets the number of resets, so it can show the whole of it again
 */
@Composable
private fun VisualPage(
    found: ResourceLookup.Found,
    uiState: UiState,
    onUiEvent: (UiEvent) -> Unit,
    kind: VisualKind,
    label: String? = null,
    onReset: () -> Unit = {},
    content: @Composable (modifier: Modifier, reset: Int) -> Unit,
) {
    var detailsShown by rememberSaveable { mutableStateOf(false) }
    var fullScreen by rememberSaveable { mutableStateOf(false) }
    var reset by rememberSaveable { mutableIntStateOf(0) }
    val resetView = {
        reset++
        onReset()
    }
    Box(modifier = Modifier.fillMaxSize()) {
        // only one view at a time: two would decode, render and play it twice
        if (!fullScreen) content(Modifier.fillMaxSize(), reset)
        Column(modifier = Modifier.align(Alignment.TopStart).fillMaxWidth()) {
            uiState.previewProgress?.let { TransferProgressBar(progress = it, onCancel = null) }
            uiState.replacement?.let { Replacement(it, onUiEvent) }
            uiState.failedUpdate?.let { failure ->
                Surface(
                    modifier = Modifier.padding(12.dp),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.errorContainer,
                ) {
                    // the output of OpenSCAD can be long; the model stays visible below it
                    Box(modifier = Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState())) { FailedUpdate(failure) }
                }
            }
            if (label != null) {
                Surface(
                    modifier = Modifier.padding(12.dp),
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.8f),
                ) {
                    Text(
                        text = label,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
        if (!fullScreen) {
            Toolbar(Modifier.align(Alignment.BottomCenter).padding(16.dp)) {
                ToolbarButton(Icons.Outlined.CenterFocusStrong, kind.reset, "visual-reset", onClick = resetView)
                ToolbarButton(Icons.Outlined.Fullscreen, R.string.resource_full_screen, "visual-full-screen") { fullScreen = true }
                ToolbarButton(Icons.Outlined.OpenInNew, R.string.model_open_with, "resource-open") { onUiEvent(UiEvent.OpenWithClicked) }
                ToolbarButton(Icons.Outlined.Share, R.string.resource_share, "resource-share") { onUiEvent(UiEvent.ShareClicked) }
                ToolbarButton(Icons.Outlined.Info, R.string.resource_details, "visual-details") { detailsShown = true }
            }
        }
    }
    if (fullScreen) {
        FullScreen(
            onExit = { fullScreen = false },
            toolbar = { modifier ->
                Toolbar(modifier) {
                    ToolbarButton(Icons.Outlined.CenterFocusStrong, kind.reset, "visual-reset", onClick = resetView)
                    ToolbarButton(Icons.Outlined.FullscreenExit, R.string.resource_exit_full_screen, "visual-exit-full-screen") {
                        fullScreen = false
                    }
                }
            },
            content = { modifier -> content(modifier, reset) },
        )
    }
    if (detailsShown) {
        Details(found, uiState, kind, onDismiss = { detailsShown = false }) { event ->
            // the dialogs and the editor open over the page, not over the sheet
            detailsShown = false
            onUiEvent(event)
        }
    }
}

@Composable
private fun Toolbar(modifier: Modifier, buttons: @Composable () -> Unit) {
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 3.dp,
        shadowElevation = 3.dp,
    ) {
        Row(modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)) { buttons() }
    }
}

@Composable
private fun ToolbarButton(icon: ImageVector, text: Int, tag: String, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.testTag(tag)) {
        Icon(icon, contentDescription = stringResource(text))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Details(
    found: ResourceLookup.Found,
    uiState: UiState,
    kind: VisualKind,
    onDismiss: () -> Unit,
    onUiEvent: (UiEvent) -> Unit,
) {
    // the rows of the facts and of what uses the file have the surface color
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("resource-details"),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        LazyColumn {
            item(key = "header") { Header(found) }
            item(key = "actions") { Actions(onUiEvent, uiState.replacing, withOpen = false) }
            item(key = "gestures") {
                Text(
                    text = stringResource(kind.gestures),
                    modifier = Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            item(key = "facts") { Facts(found, uiState.replacement) }
            usedBy(uiState.usedBy, onUiEvent)
        }
    }
}

/** @param replacement the new version the page shows; the date is that of the version on the server */
@Composable
private fun Facts(found: ResourceLookup.Found, replacement: PendingFile?) {
    val context = LocalContext.current
    val resource = found.resource
    Column(modifier = Modifier.padding(top = 8.dp)) {
        Fact(R.string.resource_kind, stringResource(kindLabel(resource)))
        Fact(R.string.resource_size, Formatter.formatFileSize(context, replacement?.size ?: resource.filesize))
        if (replacement == null && resource.modtime.time > 0) {
            val date = DateFormat.getMediumDateFormat(context).format(resource.modtime) + " " +
                DateFormat.getTimeFormat(context).format(resource.modtime)
            Fact(R.string.resource_modified, date)
        }
        Fact(R.string.resource_path, found.path, tag = "resource-path")
    }
}

@Composable
private fun Fact(label: Int, value: String, tag: String? = null) {
    ListItem(
        modifier = if (tag != null) Modifier.testTag(tag) else Modifier,
        headlineContent = { Text(stringResource(label)) },
        supportingContent = { Text(value) },
    )
}

private fun kindLabel(resource: ResourceData): Int = if (isOpenScad(resource.name)) R.string.resource_kind_openscad else if (isModel(resource.name)) R.string.resource_kind_model else when (resource.resourceKind()) {
    ResourceKind.IMAGE -> R.string.resource_kind_image
    ResourceKind.VIDEO -> R.string.resource_kind_video
    ResourceKind.AUDIO -> R.string.resource_kind_audio
    ResourceKind.PDF -> R.string.resource_kind_pdf
    ResourceKind.TEXT -> R.string.resource_kind_text
    ResourceKind.ARCHIVE -> R.string.resource_kind_archive
    ResourceKind.OTHER -> R.string.resource_kind_other
}

private fun LazyListScope.usedBy(usedBy: UsedBy, onUiEvent: (UiEvent) -> Unit) {
    item(key = "used-by-title") {
        Text(
            text = stringResource(R.string.item_action_used_by),
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
        )
    }
    when (usedBy) {
        UsedBy.Loading -> item(key = "used-by-loading") { Loading() }
        UsedBy.Unsupported -> item(key = "used-by-unsupported") { Note(R.string.backlinks_unsupported) }
        is UsedBy.Failed -> item(key = "used-by-failed") { Note(usedBy.message) }
        is UsedBy.Loaded -> if (usedBy.backlinks.isEmpty()) {
            item(key = "used-by-none") { Note(R.string.backlinks_none, tag = "backlinks-none") }
        } else {
            items(usedBy.backlinks) { backlink -> BacklinkRow(backlink) { onUiEvent(UiEvent.DocumentClicked(it)) } }
        }
    }
    item(key = "bottom") { Box(modifier = Modifier.height(32.dp)) }
}

@Composable
private fun Note(text: Int, tag: String? = null) {
    Text(
        text = stringResource(text),
        modifier = Modifier.padding(16.dp).then(if (tag != null) Modifier.testTag(tag) else Modifier),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** the output of OpenSCAD, in place of the model */
@Composable
private fun RenderFailed(message: String) {
    Column(modifier = Modifier.padding(horizontal = 16.dp)) {
        Text(
            text = stringResource(R.string.model_render_failed),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
        )
        Text(
            text = message,
            modifier = Modifier.padding(top = 8.dp).testTag("resource-render-error"),
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        )
    }
}

/** a new version of the model could not be shown; the page keeps the one before */
@Composable
private fun FailedUpdate(failure: Preview) {
    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("resource-failed-update")) {
        Text(
            text = stringResource(
                when (failure) {
                    is Preview.RenderFailed -> R.string.model_update_render_failed
                    Preview.TooLarge -> R.string.model_update_too_large
                    else -> R.string.model_update_failed
                }
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
        )
        if (failure is Preview.RenderFailed) {
            Text(
                text = failure.message,
                modifier = Modifier.padding(top = 8.dp),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            )
        }
    }
}

@Composable
private fun Loading() {
    Box(modifier = Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

/** opens the PDF off the main thread, and closes it when the page leaves */
@Composable
private fun rememberPdfDocument(file: Path): Result<PdfDocument>? {
    val document by produceState<Result<PdfDocument>?>(null, file) {
        val opened = withContext(Dispatchers.IO) {
            try {
                Result.success(PdfDocument(file))
            } catch (e: Exception) {
                Timber.w(e, "Could not open the PDF")
                Result.failure(e)
            }
        }
        value = opened
        awaitDispose { opened.getOrNull()?.close() }
    }
    return document
}

@CombinedPreview
@Composable
private fun ResourceScreenContentPreview() {
    MkDocsEditorTheme {
        ResourceScreenContent(
            uiState = UiState(
                lookup = ResourceLookup.Found(
                    ResourceData(0, "id", "notes.txt", 1234, Date(), false),
                    path = "garden/notes.txt",
                    folder = "garden",
                ),
                preview = Preview.Text(TextPreview("Tomatoes: water every day\nBeans: every other day", truncated = false)),
                usedBy = UsedBy.Loaded(emptyList()),
            ),
            onUiEvent = {},
            onBack = {},
        )
    }
}
