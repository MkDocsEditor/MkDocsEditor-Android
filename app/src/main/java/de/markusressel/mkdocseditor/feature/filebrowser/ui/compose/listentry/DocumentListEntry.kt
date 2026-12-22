package de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.listentry

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Badge
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.mikepenz.iconics.compose.Image
import com.mikepenz.iconics.typeface.library.materialdesigniconic.MaterialDesignIconic
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.filebrowser.data.DocumentData
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme
import de.markusressel.mkdocseditor.feature.theme.documentBackgroundColor
import de.markusressel.mkdocseditor.feature.uploads.domain.LocalPageState
import de.markusressel.mkdocseditor.util.compose.CombinedPreview
import java.util.Date


@Composable
internal fun DocumentListEntry(
    item: DocumentData,
    onClick: (DocumentData) -> Unit,
    onLongClick: (DocumentData) -> Unit,
    modifier: Modifier = Modifier,
    hasUnsyncedChanges: Boolean = false,
    hasKeptText: Boolean = false,
    localState: LocalPageState? = null,
    feedAudience: (@Composable () -> Unit)? = null,
) {
    val context = LocalContext.current

    ElevatedCard(
        modifier = Modifier
            .fillMaxWidth()
            .clip(CardDefaults.elevatedShape)
            .combinedClickable(
                onClick = { onClick(item) },
                onLongClick = { onLongClick(item) }
            )
            .then(modifier),
        elevation = CardDefaults.cardElevation(
            defaultElevation = 2.dp
        ),
    ) {
        Row(
            modifier = Modifier.padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box {
                Image(
                    modifier = Modifier
                        .size(32.dp),
                    asset = MaterialDesignIconic.Icon.gmi_file,
                    colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.documentBackgroundColor),
                )

                if (item.isOfflineAvailable) {
                    Badge(
                        modifier = Modifier.align(Alignment.BottomEnd),
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Image(
                            modifier = Modifier
                                .size(10.dp)
                                .padding(start = 2.dp),
                            asset = MaterialDesignIconic.Icon.gmi_save,
                            colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.onPrimaryContainer),
                        )
                    }
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    modifier = Modifier.padding(start = 8.dp),
                    text = item.shownTitle,
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleMedium,
                )

                // the file name next to the size, so that a page with a title needs no extra line
                Text(
                    modifier = Modifier.padding(start = 8.dp),
                    text = listOfNotNull(
                        item.secondaryName?.let { "$it.md" },
                        stringResource(R.string.document_list_entry_filesize, item.formattedDocumentSize(context)),
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                LastModifiedDate(
                    modifier = Modifier.padding(start = 8.dp),
                    modtime = item.modtime
                )

                localState?.let { LocalItemMark(it) }

                if (hasUnsyncedChanges) {
                    Row(
                        modifier = Modifier.padding(start = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Image(
                            modifier = Modifier.size(12.dp),
                            asset = MaterialDesignIconic.Icon.gmi_cloud_upload,
                            colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.primary),
                        )
                        Text(
                            text = stringResource(R.string.unsynced_changes),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }

                if (hasKeptText) {
                    Row(
                        modifier = Modifier.padding(start = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Image(
                            modifier = Modifier.size(12.dp),
                            asset = MaterialDesignIconic.Icon.gmi_alert_circle,
                            colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.error),
                        )
                        Text(
                            text = stringResource(R.string.kept_text_in_list),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }

            // only a page with a setting of its own: who sees its activity in "What's going on"
            feedAudience?.let {
                Box(modifier = Modifier.padding(horizontal = 8.dp)) { it() }
            }
        }
    }
}


@CombinedPreview
@Composable
private fun DocumentListEntryPreview() {
    MkDocsEditorTheme {
        DocumentListEntry(
            item = DocumentData(
                entityId = 1,
                id = "1",
                name = "sample-file",
                filesize = 1234,
                modtime = Date(),
                content = null,
                isOfflineAvailable = true,
                title = "Getting started",
            ),
            onClick = {},
            onLongClick = {}
        )
    }
}
