package de.markusressel.mkdocseditor.feature.uploads.domain

import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload

/**
 * The mark of the uploads screen's buttons while own files wait for the server
 *
 * @param count the files that are not on the server yet
 * @param failed of those, the ones that need the user
 */
data class UploadsBadge(val count: Int, val failed: Int)

/** null while nothing waits: then the uploads screen has no button */
internal fun uploadsBadgeOf(files: List<StagedUpload>): UploadsBadge? =
    if (files.isEmpty()) null else UploadsBadge(count = files.size, failed = files.count { it.needsUser })
