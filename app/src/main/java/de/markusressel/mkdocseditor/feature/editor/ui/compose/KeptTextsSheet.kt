package de.markusressel.mkdocseditor.feature.editor.ui.compose

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme
import de.markusressel.mkdocseditor.util.compose.CombinedPreview
import de.markusressel.mkdocsrestclient.sync.automerge.KeptText

/** The texts the device kept for a page, to read them and to take over what is missing in the page */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun KeptTextsSheet(
    texts: List<KeptText>,
    onCopy: (KeptText) -> Unit,
    onShare: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        KeptTextsContent(texts, onCopy, onShare)
    }
}

/** @param onShare shares all of them */
@Composable
internal fun KeptTextsContent(
    texts: List<KeptText>,
    onCopy: (KeptText) -> Unit,
    onShare: () -> Unit,
) {
    Column {
        TitleRow(
            title = pluralStringResource(R.plurals.kept_text_title, texts.size, texts.size),
            action = stringResource(R.string.kept_text_share),
            onAction = onShare,
        )
        // each one can be a whole page
        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
            items(texts) { kept ->
                HorizontalDivider()
                TitleRow(title = dateOf(kept), action = stringResource(R.string.kept_text_copy), onAction = { onCopy(kept) })
                SelectionContainer {
                    Text(
                        text = kept.text,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }
    }
}

@Composable
internal fun DiscardKeptTextsDialog(count: Int, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { Text(pluralStringResource(R.plurals.kept_text_discard_question, count, count)) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.kept_text_discard)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } },
    )
}

@Composable
private fun TitleRow(title: String, action: String, onAction: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        TextButton(onClick = onAction) { Text(action) }
    }
}

@Composable
private fun dateOf(kept: KeptText): String {
    val format = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_ALL
    val date = DateUtils.formatDateTime(LocalContext.current, kept.writtenAt, format)
    return stringResource(if (kept.typedAt != null) R.string.kept_text_typed_at else R.string.kept_text_kept_at, date)
}

@CombinedPreview
@Composable
private fun KeptTextsPreview() {
    MkDocsEditorTheme {
        KeptTextsContent(
            texts = listOf(
                KeptText("page", "# Garden\n\nWater the mint", keptAt = 0, typedAt = 1_790_000_000_000),
                KeptText("page", "# Garden\n", keptAt = 1_780_000_000_000),
            ),
            onCopy = {},
            onShare = {},
        )
    }
}
