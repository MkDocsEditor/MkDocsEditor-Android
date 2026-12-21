package de.markusressel.mkdocseditor.feature.uploads.ui.compose

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme
import de.markusressel.mkdocseditor.feature.uploads.data.LinkingSource
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDelete
import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDeleteState
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.util.compose.CombinedPreview
import java.util.Date

/**
 * A file deleted without a connection (docs/offline-resources.md sections 12 and 14 in the backend): waiting for the
 * server, or kept there because it changed or more pages link to it, with "Delete anyway" and "Keep it".
 */
@Composable
internal fun QueuedDeleteCard(
    delete: QueuedDelete,
    now: Long,
    onDeleteAnyway: (id: Long) -> Unit,
    onKeep: (id: Long) -> Unit,
    onOpenPage: (documentId: String) -> Unit,
) {
    val context = LocalContext.current
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .testTag("queued-delete-${delete.id}"),
        colors = if (delete.needsUser) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
        else CardDefaults.cardColors(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = when (delete.state) {
                    QueuedDeleteState.Queued -> delete.name
                    QueuedDeleteState.Changed -> stringResource(R.string.uploads_delete_changed_title, delete.name)
                    QueuedDeleteState.MoreLinks -> stringResource(R.string.uploads_delete_more_links_title, delete.name)
                },
                style = MaterialTheme.typography.titleMedium,
            )
            Text(text = delete.path.substringBeforeLast('/', "").ifEmpty { "/" }, style = MaterialTheme.typography.bodySmall)
            Text(
                text = when {
                    delete.state == QueuedDeleteState.Changed -> stringResource(R.string.uploads_delete_changed)
                    delete.state == QueuedDeleteState.MoreLinks -> stringResource(R.string.uploads_delete_more_links)
                    delete.retryAt > now ->
                        stringResource(R.string.uploads_delete_state_error, DateFormat.getTimeFormat(context).format(Date(delete.retryAt)))
                    else -> stringResource(R.string.uploads_delete_state_queued)
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            if (delete.newPages.isNotEmpty()) {
                Text(text = stringResource(R.string.uploads_delete_new_pages), style = MaterialTheme.typography.labelMedium)
                FlowRow {
                    delete.newPages.forEach { page ->
                        TextButton(onClick = { onOpenPage(page.id) }) {
                            Text(stringResource(R.string.uploads_open_page, page.path.removeSuffix(".md")))
                        }
                    }
                }
            }
            FlowRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (delete.needsUser) {
                    TextButton(
                        modifier = Modifier.testTag("queued-delete-keep-${delete.id}"),
                        onClick = { onKeep(delete.id) },
                    ) { Text(stringResource(R.string.uploads_delete_keep)) }
                    TextButton(
                        modifier = Modifier.testTag("queued-delete-anyway-${delete.id}"),
                        onClick = { onDeleteAnyway(delete.id) },
                    ) { Text(stringResource(R.string.uploads_delete_anyway), color = MaterialTheme.colorScheme.error) }
                } else {
                    TextButton(
                        modifier = Modifier.testTag("queued-delete-cancel-${delete.id}"),
                        onClick = { onKeep(delete.id) },
                    ) { Text(stringResource(R.string.uploads_delete_cancel)) }
                }
            }
        }
    }
}

@CombinedPreview
@Composable
private fun QueuedDeleteCardPreview() {
    MkDocsEditorTheme {
        QueuedDeleteCard(
            delete = QueuedDelete(
                id = 1, owner = UploadOwner("wiki:443", "anna"), resourceId = "r1", path = "garten/beet.jpg", name = "beet.jpg",
                sha256 = null, modtime = Date(0), filesize = 1, seenPages = emptyList(), state = QueuedDeleteState.MoreLinks,
                newPages = listOf(LinkingSource("p1", "garten/rosen.md")),
            ),
            now = 0,
            onDeleteAnyway = {},
            onKeep = {},
            onOpenPage = {},
        )
    }
}
