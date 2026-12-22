package de.markusressel.mkdocseditor.feature.filebrowser.domain.usecase

import de.markusressel.mkdocseditor.feature.uploads.data.PageKind
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWiki
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocseditor.service.StagedFilesScheduler
import de.markusressel.mkdocsrestclient.BackendNotConfiguredException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Creates a page or folder on this device, with and without a connection. It goes to the server in the background right
 * away, or once there is a connection.
 *
 * @param send starts what brings it to the server
 */
internal class CreateLocalItemUseCase(
    private val wiki: suspend () -> BoundWiki?,
    private val send: suspend () -> Unit,
) {
    @Inject
    constructor(wikis: BoundWikis, scheduler: StagedFilesScheduler) : this(wikis::current, scheduler::sendNow)

    /**
     * @return the id of the new page or folder
     * @throws Exception when it could not be stored
     */
    suspend operator fun invoke(kind: PageKind, name: String, sectionId: String): String {
        val wiki = wiki() ?: throw BackendNotConfiguredException()
        return withContext(NonCancellable) {
            val id = withContext(Dispatchers.IO) { wiki.localPages.create(kind, name, sectionId) }
            send()
            id
        }
    }
}
