package de.markusressel.mkdocseditor.feature.uploads.domain

import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.WaitingForSync
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.WikiScope
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.GetBackendConfigUseCase
import de.markusressel.mkdocsrestclient.sync.automerge.AutomergeDocumentSyncManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** see [CountWaitingForSyncUseCase] */
internal fun interface WaitingForSyncCounter {
    suspend fun count(backendId: Long): WaitingForSync
}

/**
 * What the signed-in account of a server has not brought to the server yet, for the dialog before signing out.
 * Signing out deletes none of it: it syncs at the account's next sign-in (docs/offline-resources.md section 16 in the
 * backend).
 */
internal class CountWaitingForSyncUseCase @Inject constructor(
    private val getBackendConfig: GetBackendConfigUseCase,
    private val authRepository: AuthRepository,
    private val wikiScope: WikiScope,
) : WaitingForSyncCounter {
    override suspend fun count(backendId: Long): WaitingForSync = withContext(Dispatchers.IO) {
        val none = WaitingForSync(0, 0)
        val account = authRepository.session(backendId)?.username ?: return@withContext none
        val serverConfig = getBackendConfig(backendId)?.serverConfig ?: return@withContext none
        wikiScope.waitingForSync(backendId, AutomergeDocumentSyncManager.originOf(serverConfig.domain, serverConfig.port), account)
    }
}
