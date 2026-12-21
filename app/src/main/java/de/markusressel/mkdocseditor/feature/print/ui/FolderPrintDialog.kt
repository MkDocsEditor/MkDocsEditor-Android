package de.markusressel.mkdocseditor.feature.print.ui

import android.content.res.Resources
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dagger.hilt.android.EntryPointAccessors
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.print.domain.FOLDER_PRINT_MAX_IMAGES
import de.markusressel.mkdocseditor.feature.print.domain.FOLDER_PRINT_MAX_PAGES
import de.markusressel.mkdocseditor.feature.print.domain.FolderPrintLimit
import de.markusressel.mkdocseditor.feature.print.domain.FolderPrintPlan
import de.markusressel.mkdocseditor.feature.print.domain.UnavailableReason

/** The dialog of the folder print that is on its way, if there is one ([FolderPrinter.state]) */
@Composable
internal fun FolderPrintDialog() {
    val context = LocalContext.current
    val printer = remember {
        EntryPointAccessors.fromApplication(context.applicationContext, FolderPrinter.Accessor::class.java).folderPrinter()
    }
    val state by printer.state.collectAsState()
    state?.let { FolderPrintDialog(it, onConfirm = printer::confirm, onDismiss = printer::cancel) }
}

@Composable
internal fun FolderPrintDialog(state: FolderPrintState, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val step = state.step
    AlertDialog(
        modifier = Modifier.testTag("print-folder-dialog"),
        onDismissRequest = onDismiss,
        // a tap beside the dialog while it works must not throw the work away; Back and Cancel still do
        properties = DialogProperties(
            dismissOnClickOutside = step !is FolderPrintStep.Collecting && step !is FolderPrintStep.Printing,
        ),
        title = { Text(stringResource(R.string.print_folder_title, state.title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                when (step) {
                    is FolderPrintStep.Collecting -> Progress(
                        text = stringResource(R.string.print_folder_collecting, step.done, step.total),
                        done = step.done,
                        total = step.total,
                    )

                    is FolderPrintStep.Ready -> {
                        val texts = folderPrintTexts(LocalResources.current, state.title, step.plan)
                        Text(texts.summary, modifier = Modifier.testTag("print-folder-summary"))
                        texts.warnings.forEach {
                            Text(
                                text = it,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(top = 16.dp).testTag("print-folder-warning"),
                            )
                        }
                        texts.unavailable.forEach {
                            Text(
                                text = it,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(top = 12.dp).testTag("print-folder-unavailable"),
                            )
                        }
                    }

                    is FolderPrintStep.Printing -> Progress(
                        text = if (step.total > 0) {
                            stringResource(R.string.print_folder_loading_pictures, step.done, step.total)
                        } else {
                            stringResource(R.string.print_folder_loading)
                        },
                        done = step.done,
                        total = step.total,
                    )

                    is FolderPrintStep.Missing -> Text(missingImagesText(LocalResources.current, step.names))
                }
            }
        },
        confirmButton = {
            when {
                step is FolderPrintStep.Ready && step.plan.printed.isNotEmpty() ->
                    TextButton(onClick = onConfirm, modifier = Modifier.testTag("print-folder-confirm")) {
                        Text(stringResource(R.string.print_folder_print))
                    }

                step is FolderPrintStep.Missing ->
                    TextButton(onClick = onConfirm, modifier = Modifier.testTag("print-folder-anyway")) {
                        Text(stringResource(R.string.print_folder_print_anyway))
                    }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun Progress(text: String, done: Int, total: Int) {
    Text(text)
    val modifier = Modifier.fillMaxWidth().padding(top = 16.dp)
    if (total > 0) {
        LinearProgressIndicator(progress = { done.toFloat() / total }, modifier = modifier)
    } else {
        LinearProgressIndicator(modifier = modifier)
    }
}

/**
 * The texts of a folder print that is ready, as the web client words them
 *
 * @param warnings that it is above a limit
 * @param unavailable the pages left out, a line per reason
 */
internal data class FolderPrintTexts(val summary: String, val warnings: List<String>, val unavailable: List<String>)

internal fun folderPrintTexts(resources: Resources, title: String, plan: FolderPrintPlan): FolderPrintTexts {
    fun pages(count: Int) = resources.getQuantityString(R.plurals.print_folder_pages, count, count)
    fun images(count: Int) = resources.getQuantityString(R.plurals.print_folder_images, count, count)
    val summary = if (plan.printed.isEmpty()) {
        resources.getString(R.string.print_folder_empty, title)
    } else {
        resources.getString(R.string.print_folder_summary, pages(plan.printed.size), images(plan.images), title)
    }
    fun large(limit: FolderPrintLimit.Large) =
        resources.getString(R.string.print_folder_large, pages(limit.pages), images(limit.images))
    val warnings = when (val limit = plan.limit) {
        null -> emptyList()
        is FolderPrintLimit.Large -> listOf(large(limit))
        is FolderPrintLimit.FirstLevel -> listOfNotNull(
            if (limit.images == null) {
                resources.getString(R.string.print_folder_first_level_pages, limit.pages, FOLDER_PRINT_MAX_PAGES, title)
            } else {
                resources.getString(R.string.print_folder_first_level_images, limit.images, FOLDER_PRINT_MAX_IMAGES, title)
            },
            limit.large?.let(::large),
        )
    }
    val unavailable = UnavailableReason.entries.mapNotNull { reason ->
        val names = plan.unavailable.filter { it.reason == reason }.map { it.title }
        if (names.isEmpty()) return@mapNotNull null
        val list = listNames(resources, names) { "“$it”" }
        resources.getString(
            when (reason) {
                UnavailableReason.OFFLINE -> R.string.print_folder_unavailable_offline
                UnavailableReason.GONE -> R.string.print_folder_unavailable_gone
                UnavailableReason.REFUSED -> R.string.print_folder_unavailable_refused
                UnavailableReason.FAILED -> R.string.print_folder_unavailable_failed
            },
            list,
        )
    }
    return FolderPrintTexts(summary, warnings, unavailable)
}
