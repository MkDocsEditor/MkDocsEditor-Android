package de.markusressel.mkdocseditor.feature.filebrowser.ui.compose.listentry

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.mikepenz.iconics.compose.Image
import com.mikepenz.iconics.typeface.library.materialdesigniconic.MaterialDesignIconic
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFile
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingState
import de.markusressel.mkdocseditor.feature.uploads.ui.pendingLabel
import de.markusressel.mkdocseditor.util.compose.CombinedPreview

/**
 * A file on its way into the folder: its name, whose upload it waits for or why that failed, and how far it is. It
 * can't be opened yet; an own one opens the uploads screen.
 */
@Composable
internal fun PendingListEntry(
    file: PendingFile,
    onClick: (PendingFile) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val problem = file.state != PendingState.Waiting
    OutlinedCard(
        modifier = Modifier
            .fillMaxWidth()
            .clip(CardDefaults.outlinedShape)
            .then(if (file.own) Modifier.clickable { onClick(file) } else Modifier)
            .testTag("pending-${file.reservationId}")
            .then(modifier),
    ) {
        Row(
            modifier = Modifier.padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Image(
                modifier = Modifier.size(32.dp),
                asset = if (problem) MaterialDesignIconic.Icon.gmi_alert_circle_o else MaterialDesignIconic.Icon.gmi_cloud_upload,
                colorFilter = ColorFilter.tint(
                    if (problem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                ),
            )
            Column(modifier = Modifier.padding(start = 8.dp)) {
                Text(text = file.name, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleMedium)
                Text(
                    text = pendingLabel(context.resources, file),
                    color = if (problem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                if (file.size > 0) {
                    Text(
                        text = Formatter.formatShortFileSize(context, file.size),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                val progress = file.progress
                if (file.state == PendingState.Waiting && progress != null) {
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                    )
                }
            }
        }
    }
}

@CombinedPreview
@Composable
private fun PendingListEntryPreview() {
    MkDocsEditorTheme {
        Column {
            PendingListEntry(
                file = PendingFile(
                    reservationId = "a", path = "garten/beet.jpg", own = false, state = PendingState.Waiting,
                    size = 2_400_000, received = 800_000, mimeType = "image/jpeg", uploader = "Anna", device = "Pixel 8",
                ),
                onClick = {},
            )
            PendingListEntry(
                file = PendingFile(
                    reservationId = "b", path = "garten/rose.jpg", own = false, state = PendingState.Failed,
                    size = 9_000_000, received = 0, mimeType = "image/jpeg", uploader = "Anna", reason = "too-large",
                ),
                onClick = {},
            )
        }
    }
}
