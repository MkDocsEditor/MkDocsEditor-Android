package de.markusressel.mkdocseditor.feature.uploads.domain

import de.markusressel.mkdocseditor.feature.uploads.data.StagedUpload
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import javax.inject.Inject

/**
 * The mark of the uploads screen's buttons while files wait for the server
 *
 * @param count the own files that are not on the server yet
 * @param failed of those, the ones that need the user
 * @param others files other accounts staged here, which only show as a count on the screen; they add no number
 */
data class UploadsBadge(val count: Int, val failed: Int, val others: Int = 0)

/** null while nothing waits: then the uploads screen has no button */
internal fun uploadsBadgeOf(files: List<StagedUpload>, others: Int = 0): UploadsBadge? =
    if (files.isEmpty() && others == 0) null
    else UploadsBadge(count = files.size, failed = files.count { it.needsUser }, others = others)

/** the badge of the uploads buttons of the file browser, the dashboard and the editor */
internal class ObserveUploadsBadgeUseCase @Inject constructor(
    private val own: OwnStagedFiles,
    private val others: OtherAccountsFiles,
) {
    operator fun invoke(): Flow<UploadsBadge?> =
        combine(own.files, others.waiting) { files, waiting -> uploadsBadgeOf(files, waiting.sumOf { it.count }) }
            .distinctUntilChanged()
}
