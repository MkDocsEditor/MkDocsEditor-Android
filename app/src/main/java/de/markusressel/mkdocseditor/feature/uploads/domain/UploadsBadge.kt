package de.markusressel.mkdocseditor.feature.uploads.domain

import de.markusressel.mkdocseditor.feature.uploads.data.QueuedDelete
import de.markusressel.mkdocseditor.feature.uploads.data.StagedPage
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

/**
 * null while nothing waits: then the uploads screen has no button
 *
 * @param deletes files deleted without a connection, which count like files on their way
 * @param pages the pages and folders only this device has, and those the server gave another name
 * @param notices replaces that kept both versions or brought a file back, which the user can still decide on
 */
internal fun uploadsBadgeOf(
    files: List<StagedUpload>, others: Int = 0, deletes: List<QueuedDelete> = emptyList(), notices: Int = 0,
    pages: List<StagedPage> = emptyList(),
): UploadsBadge? =
    if (files.isEmpty() && others == 0 && deletes.isEmpty() && notices == 0 && pages.isEmpty()) null
    else UploadsBadge(
        count = files.size + deletes.size + notices + pages.size,
        failed = files.count { it.needsUser } + deletes.count { it.needsUser } + notices + pages.count { it.needsAttention },
        others = others,
    )

/** the badge of the uploads buttons of the file browser, the dashboard and the editor */
internal class ObserveUploadsBadgeUseCase(
    private val own: OwnStagedFiles,
    private val others: OtherAccountsFiles,
    private val deletes: QueuedDeleteActions,
    private val notices: ReplaceNoticeActions,
    private val localPages: Flow<List<StagedPage>>,
) {
    @Inject
    constructor(own: OwnStagedFiles, others: OtherAccountsFiles, deletes: QueuedDeleteActions, notices: ReplaceNoticeActions, localPages: OwnLocalPages) :
        this(own, others, deletes, notices, localPages.pages)

    operator fun invoke(): Flow<UploadsBadge?> =
        combine(own.files, others.waiting, deletes.deletes, notices.shown, localPages) { files, waiting, queued, shown, pages ->
            uploadsBadgeOf(files, waiting.sumOf { it.count }, queued, shown.size, pages.filter { it.showsOnUploads })
        }
            .distinctUntilChanged()
}
