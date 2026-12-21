package de.markusressel.mkdocseditor.feature.uploads.ui.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.theme.MkDocsEditorTheme
import de.markusressel.mkdocseditor.feature.uploads.data.StagedState
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingRegistrations
import de.markusressel.mkdocseditor.feature.uploads.domain.SendStagedFiles
import de.markusressel.mkdocsrestclient.reservation.ReservationReason
import de.markusressel.mkdocseditor.util.compose.CombinedPreview

/**
 * Tells the user about a file the server rejected for good, the oldest first, with a way to try again or to give it
 * up. Shows nothing without one; it does not block the screen.
 */
@Composable
internal fun RejectedUploadNotice(
    rejected: List<StagedUpload>,
    onRetry: (reservationId: String) -> Unit,
    onDiscard: (reservationId: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val upload = rejected.firstOrNull() ?: return
    var confirmDiscard by rememberSaveable { mutableStateOf<String?>(null) }
    Card(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(R.string.upload_rejected_title, upload.name),
                style = MaterialTheme.typography.titleSmall,
            )
            Text(text = rejectionText(upload.reason), style = MaterialTheme.typography.bodyMedium)
            if (rejected.size > 1) {
                Text(
                    text = pluralStringResource(R.plurals.upload_rejected_more, rejected.size - 1, rejected.size - 1),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { confirmDiscard = upload.reservationId }) {
                    Text(stringResource(R.string.upload_discard))
                }
                TextButton(onClick = { onRetry(upload.reservationId) }) {
                    Text(stringResource(R.string.upload_retry))
                }
            }
        }
    }
    val discarding = confirmDiscard?.let { id -> rejected.firstOrNull { it.reservationId == id } }
    if (discarding != null) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = null },
            title = { Text(stringResource(R.string.upload_discard_title, discarding.name)) },
            text = { Text(stringResource(R.string.upload_discard_message)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDiscard = null
                    onDiscard(discarding.reservationId)
                }) { Text(stringResource(R.string.upload_discard)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = null }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}

/** why the server rejected a file, see docs/offline-resources.md section 13 in the backend */
@Composable
private fun rejectionText(reason: String?): String = stringResource(
    when (reason) {
        ReservationReason.TOO_LARGE -> R.string.upload_reason_too_large
        ReservationReason.INVALID_NAME, ReservationReason.BLOCKED -> R.string.upload_reason_invalid_name
        ReservationReason.PAGE_DELETED -> R.string.upload_reason_page_deleted
        ReservationReason.PARENT_IS_FILE -> R.string.upload_reason_parent_is_file
        ReservationReason.FORBIDDEN -> R.string.upload_reason_forbidden
        ReservationReason.HASH_MISMATCH -> R.string.upload_reason_hash_mismatch
        SendStagedFiles.REASON_MISSING -> R.string.upload_reason_missing
        ReservationReason.CHANGED, ReservationReason.FOREIGN_RESERVATION, ReservationReason.FOREIGN_ACTOR ->
            R.string.upload_reason_conflict
        PendingRegistrations.REASON_REFUSED -> R.string.upload_reason_other
        else -> R.string.upload_reason_other
    }
)

@CombinedPreview
@Composable
private fun RejectedUploadNoticePreview() {
    val owner = UploadOwner("wiki:443", "anna")
    fun rejected(id: String, reason: String) = StagedUpload(
        reservationId = id, owner = owner, path = "garten/$id.jpg", sha256 = "", size = 1, mimeType = "image/jpeg",
        state = StagedState.Rejected, reason = reason,
    )
    MkDocsEditorTheme {
        RejectedUploadNotice(
            rejected = listOf(rejected("beet", ReservationReason.TOO_LARGE), rejected("rose", ReservationReason.BLOCKED)),
            onRetry = {},
            onDiscard = {},
        )
    }
}
