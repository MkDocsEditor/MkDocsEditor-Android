package de.markusressel.mkdocseditor.feature.uploads.domain

import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.BackendServerConfig
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.WikiScope
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.GetCurrentBackendConfigUseCase
import de.markusressel.mkdocseditor.feature.uploads.data.UploadOwner
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import javax.inject.Inject

/**
 * The owner of files staged on the selected server
 *
 * @param maySend whether this device may register and send them now: the owner is signed in
 */
internal data class CurrentOwner(val owner: UploadOwner, val maySend: Boolean)

/** Who files staged now belong to, and whether they may go to the server now */
internal class UploadOwners @Inject constructor(
    private val backend: GetCurrentBackendConfigUseCase,
    private val authRepository: AuthRepository,
    private val wikiScope: WikiScope,
) {
    /** @return the owner on the selected server, null without one */
    suspend fun current(): CurrentOwner? {
        val config = backend() ?: return null
        return of(config.id, config.serverConfig ?: return null)
    }

    /**
     * Signed out, the wiki shows the data of the last account (see `ScopeDirectories`), so files staged then belong to
     * that account and go to the server at its next sign-in
     */
    fun of(backendId: Long, serverConfig: BackendServerConfig): CurrentOwner {
        val origin = AutomergeDocumentSyncManager.originOf(serverConfig.domain, serverConfig.port)
        val signedIn = authRepository.session(backendId)?.username
        val account = signedIn ?: wikiScope.lastAccount(backendId) ?: ""
        // a server without accounts has no session; it answers 401 if it wants one after all
        val maySend = signedIn == account || (signedIn == null && account.isEmpty())
        return CurrentOwner(UploadOwner(origin, account), maySend)
    }
}
