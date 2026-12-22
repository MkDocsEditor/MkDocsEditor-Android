package de.markusressel.mkdocseditor.feature.uploads.ui

import android.content.res.Resources
import androidx.annotation.StringRes
import de.markusressel.mkdocseditor.R
import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingFile
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingRegistrations
import de.markusressel.mkdocseditor.feature.uploads.domain.PendingState
import de.markusressel.mkdocseditor.feature.uploads.domain.SendStagedFiles
import de.markusressel.mkdocsrestclient.reservation.ReservationReason

/**
 * why the server rejected an own file. A malformed one names the field the server found wrong, which
 * [StagedUpload.message] holds for the reason [ReservationReason.INVALID]
 */
internal fun rejectionText(resources: Resources, upload: StagedUpload): String {
    val field = upload.message
    return when {
        upload.reason == ReservationReason.INVALID && !field.isNullOrBlank() ->
            resources.getString(R.string.upload_reason_invalid_field, field)
        // trying again sends it for those pages
        upload.reason == ReservationReason.PAGE_DELETED && upload.addedLinks.isNotEmpty() ->
            resources.getString(R.string.upload_reason_own_page_deleted)
        else -> resources.getString(rejectionTextRes(upload.reason))
    }
}

/** why the server rejected a file, see docs/offline-resources.md section 13 in the backend */
@StringRes
internal fun rejectionTextRes(reason: String?): Int = when (reason) {
    ReservationReason.TOO_LARGE -> R.string.upload_reason_too_large
    ReservationReason.INVALID -> R.string.upload_reason_invalid
    ReservationReason.INVALID_NAME, ReservationReason.BLOCKED -> R.string.upload_reason_invalid_name
    ReservationReason.PAGE_DELETED -> R.string.upload_reason_page_deleted
    ReservationReason.PARENT_IS_FILE -> R.string.upload_reason_parent_is_file
    ReservationReason.FORBIDDEN -> R.string.upload_reason_forbidden
    ReservationReason.HASH_MISMATCH -> R.string.upload_reason_hash_mismatch
    SendStagedFiles.REASON_MISSING -> R.string.upload_reason_missing
    ReservationReason.CHANGED, ReservationReason.FOREIGN_RESERVATION, ReservationReason.FOREIGN_ACTOR,
    ReservationReason.ID_EXISTS ->
        R.string.upload_reason_conflict
    PendingRegistrations.REASON_REFUSED -> R.string.upload_reason_other
    else -> R.string.upload_reason_other
}

/**
 * What a file on its way to the server shows instead of itself, in the preview, the pickers and the file browser:
 * "Waiting for upload from Anna (Pixel 8)", "Upload from Anna failed. It is too large for the server."
 */
internal fun pendingLabel(resources: Resources, file: PendingFile): String {
    val who = file.uploader
    return when (file.state) {
        PendingState.Waiting -> when {
            file.own -> resources.getString(R.string.pending_waiting_own)
            who != null && file.device != null -> resources.getString(R.string.pending_waiting_from, who, file.device)
            who != null -> resources.getString(R.string.pending_waiting_from_account, who)
            else -> resources.getString(R.string.pending_waiting)
        }
        PendingState.Failed -> {
            // the uploader's own image carries a short mark across it, the reason is on the uploads screen
            if (file.own) return resources.getString(R.string.upload_failed_badge)
            val reason = resources.getString(rejectionTextRes(file.reason))
            if (who != null) resources.getString(R.string.pending_failed_from, who, reason)
            else resources.getString(R.string.pending_failed, reason)
        }
        PendingState.Expired ->
            if (who != null) resources.getString(R.string.pending_expired_from, who)
            else resources.getString(R.string.pending_expired)
    }
}
