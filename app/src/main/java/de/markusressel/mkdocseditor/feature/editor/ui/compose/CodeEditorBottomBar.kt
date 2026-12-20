package de.markusressel.mkdocseditor.feature.editor.ui.compose

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.FormatListBulleted
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.DataObject
import androidx.compose.material.icons.filled.FormatBold
import androidx.compose.material.icons.filled.FormatItalic
import androidx.compose.material.icons.filled.FormatListNumbered
import androidx.compose.material.icons.filled.FormatQuote
import androidx.compose.material.icons.filled.FormatStrikethrough
import androidx.compose.material.icons.filled.HorizontalRule
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material.icons.filled.Title
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.common.ui.compose.ExpandableFab
import de.markusressel.mkdocseditor.feature.common.ui.compose.barsAndCutout
import de.markusressel.mkdocseditor.feature.editor.domain.AdmonitionTypes
import de.markusressel.mkdocseditor.feature.editor.domain.FormatAction
import de.markusressel.mkdocseditor.feature.editor.ui.CodeEditorViewModel
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme
import de.markusressel.mkdocseditor.util.compose.CombinedPreview

/**
 * The formatting toolbar of the editor. It scrolls horizontally, so every action keeps a
 * full size touch target; headings and admonitions open a menu.
 */
@Composable
internal fun CodeEditorBottomBar(
    modifier: Modifier = Modifier,
    uiState: CodeEditorViewModel.UiState,
    onUiEvent: (CodeEditorViewModel.UiEvent) -> Unit,
) {
    val format: (FormatAction) -> Unit = { onUiEvent(CodeEditorViewModel.UiEvent.FormatClicked(it)) }

    BottomAppBar(
        modifier = modifier,
        // only the sides: the top holds the status bar, and the bottom is padded by the main screen and the keyboard
        windowInsets = WindowInsets.barsAndCutout.only(WindowInsetsSides.Horizontal)
    ) {
        // the buttons change the text, so they only show in the edit mode
        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!uiState.editModeActive && !uiState.editModeOpening) return@Row
            ToolbarGroups.forEachIndexed { index, group ->
                if (index > 0) GroupDivider()
                group.forEach { item -> ToolbarItemButton(item, format, onUiEvent) }
            }
        }

        if (uiState.editModeActive || uiState.editModeOpening) {
            val pickImages = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
                if (uris.isNotEmpty()) onUiEvent(CodeEditorViewModel.UiEvent.AppendImagesPicked(uris))
            }
            // outside of the scrolling row, so adding images never needs a scroll; while the edit mode opens there is
            // no document to add them to yet
            ToolbarButton(Icons.Default.AddPhotoAlternate, R.string.append_images, enabled = uiState.editModeActive && !uiState.uploading) {
                pickImages.launch("image/*")
            }
        }

        Spacer(modifier = Modifier.width(8.dp))

        ExpandableFab(
            mainItemModifier = Modifier.size(48.dp),
            items = uiState.fabConfig.right,
            onItemClicked = {
                onUiEvent(CodeEditorViewModel.UiEvent.ExpandableFabItemSelected(item = it))
            }
        )
    }
}

/** the buttons of the toolbar */
internal enum class ToolbarItem {
    Image, Link, File,
    Heading, BulletList, NumberedList, TaskList,
    Bold, InlineCode, Italic, Strikethrough,
    Table, CodeBlock, Admonition, Quote, HorizontalRule,
}

/**
 * The order of the toolbar, in groups by task, the most used first, so they show without a scroll on a phone. The
 * order is fixed on purpose: buttons that move break the muscle memory. Each group is set apart by a divider.
 */
internal val ToolbarGroups: List<List<ToolbarItem>> = listOf(
    // pickers for what goes into the page; adding images is by far the most common task
    listOf(ToolbarItem.Image, ToolbarItem.Link, ToolbarItem.File),
    // the structure of a page; within the groups, the order follows how many pages of the family wiki use each one
    listOf(ToolbarItem.Heading, ToolbarItem.BulletList, ToolbarItem.NumberedList, ToolbarItem.TaskList),
    // inline formats, which mostly need a selection first
    listOf(ToolbarItem.Bold, ToolbarItem.InlineCode, ToolbarItem.Italic, ToolbarItem.Strikethrough),
    // blocks that are needed less often
    listOf(ToolbarItem.Table, ToolbarItem.CodeBlock, ToolbarItem.Admonition, ToolbarItem.Quote, ToolbarItem.HorizontalRule),
)

@Composable
private fun ToolbarItemButton(
    item: ToolbarItem,
    format: (FormatAction) -> Unit,
    onUiEvent: (CodeEditorViewModel.UiEvent) -> Unit,
) {
    when (item) {
        ToolbarItem.Image -> ToolbarButton(Icons.Default.Image, R.string.format_image) { onUiEvent(CodeEditorViewModel.UiEvent.InsertImageClicked) }
        ToolbarItem.Link -> ToolbarButton(Icons.Default.Link, R.string.format_link) { onUiEvent(CodeEditorViewModel.UiEvent.InsertLinkClicked) }
        ToolbarItem.File -> ToolbarButton(Icons.Default.AttachFile, R.string.format_resource) { onUiEvent(CodeEditorViewModel.UiEvent.InsertFileReferenceClicked) }
        ToolbarItem.Heading -> HeadingButton(onSelected = { format(FormatAction.Heading(it)) })
        ToolbarItem.BulletList -> ToolbarButton(Icons.AutoMirrored.Default.FormatListBulleted, R.string.format_bullet_list) { format(FormatAction.BulletList) }
        ToolbarItem.NumberedList -> ToolbarButton(Icons.Default.FormatListNumbered, R.string.format_numbered_list) { format(FormatAction.NumberedList) }
        ToolbarItem.TaskList -> ToolbarButton(Icons.Default.Checklist, R.string.format_task_list) { format(FormatAction.TaskList) }
        ToolbarItem.Bold -> ToolbarButton(Icons.Default.FormatBold, R.string.format_bold) { format(FormatAction.Bold) }
        ToolbarItem.Italic -> ToolbarButton(Icons.Default.FormatItalic, R.string.format_italic) { format(FormatAction.Italic) }
        ToolbarItem.InlineCode -> ToolbarButton(Icons.Default.Code, R.string.format_inline_code) { format(FormatAction.InlineCode) }
        ToolbarItem.Strikethrough -> ToolbarButton(Icons.Default.FormatStrikethrough, R.string.format_strikethrough) { format(FormatAction.Strikethrough) }
        ToolbarItem.Quote -> ToolbarButton(Icons.Default.FormatQuote, R.string.format_quote) { format(FormatAction.Quote) }
        ToolbarItem.CodeBlock -> ToolbarButton(Icons.Default.DataObject, R.string.format_code_block) { format(FormatAction.CodeBlock) }
        ToolbarItem.Table -> ToolbarButton(Icons.Default.TableChart, R.string.format_table) { format(FormatAction.Table) }
        ToolbarItem.Admonition -> AdmonitionButton(onSelected = { format(FormatAction.Admonition(it)) })
        ToolbarItem.HorizontalRule -> ToolbarButton(Icons.Default.HorizontalRule, R.string.format_horizontal_rule) { format(FormatAction.HorizontalRule) }
    }
}

/** sets the groups of the toolbar apart, so they can be told without labels */
@Composable
private fun GroupDivider() {
    VerticalDivider(
        modifier = Modifier
            .padding(horizontal = 6.dp)
            .height(28.dp),
        thickness = 1.5.dp,
        color = MaterialTheme.colorScheme.outline,
    )
}

@Composable
private fun ToolbarButton(icon: ImageVector, description: Int, enabled: Boolean = true, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled) {
        Icon(
            imageVector = icon,
            contentDescription = stringResource(description),
            tint = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f),
        )
    }
}

@Composable
private fun HeadingButton(onSelected: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        ToolbarButton(Icons.Default.Title, R.string.format_heading) { expanded = true }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            (1..6).forEach { level ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text = stringResource(R.string.format_heading_level, level),
                            style = when (level) {
                                1 -> MaterialTheme.typography.titleLarge
                                2 -> MaterialTheme.typography.titleMedium
                                else -> MaterialTheme.typography.titleSmall
                            },
                        )
                    },
                    onClick = {
                        expanded = false
                        onSelected(level)
                    },
                )
            }
        }
    }
}

@Composable
private fun AdmonitionButton(onSelected: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        ToolbarButton(Icons.Default.Info, R.string.format_admonition) { expanded = true }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            AdmonitionTypes.forEach { type ->
                DropdownMenuItem(
                    text = { Text(type.replaceFirstChar { it.uppercase() }) },
                    onClick = {
                        expanded = false
                        onSelected(type)
                    },
                )
            }
        }
    }
}


@CombinedPreview
@Composable
private fun CodeEditorBottomBarPreview() {
    MkDocsEditorTheme {
        CodeEditorBottomBar(
            uiState = CodeEditorViewModel.UiState(),
            onUiEvent = {}
        )
    }
}
