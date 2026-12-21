package de.markusressel.mkdocseditor.feature.uploads.domain

import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.WikiScope
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.GetCurrentBackendConfigFlowUseCase
import de.markusressel.mkdocseditor.feature.backendconfig.common.domain.GetCurrentBackendConfigUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Files another account staged on this device for the selected server
 *
 * @param account the username of that account
 */
data class OtherAccountFiles(val account: String, val count: Int)

/**
 * The files other accounts staged on the selected server. This account sees only how many there are, never registers
 * or sends them, and can discard them only behind a warning (section 16 of docs/offline-resources.md in the backend).
 */
@Singleton
internal class OtherAccountsFiles @Inject constructor(
    private val backend: GetCurrentBackendConfigUseCase,
    selectedBackend: GetCurrentBackendConfigFlowUseCase,
    authRepository: AuthRepository,
    private val owners: UploadOwners,
    private val wikiScope: WikiScope,
) {
    private val discarded = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** read again when the server or the account changes, and after a discard */
    val waiting: Flow<List<OtherAccountFiles>> =
        merge(flow { emitAll(selectedBackend()) }.map { }, authRepository.sessionChanges.map { }, discarded)
            .onStart { emit(Unit) }
            .map { read() }

    private suspend fun read(): List<OtherAccountFiles> = try {
        withContext(Dispatchers.IO) {
            val config = backend() ?: return@withContext emptyList()
            val owner = owners.of(config.id, config.serverConfig ?: return@withContext emptyList()).owner
            wikiScope.otherAccountsFiles(config.id, owner.origin, owner.account)
                .map { (account, count) -> OtherAccountFiles(account, count) }
                .sortedBy { it.account }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e) { "Could not count the files of other accounts" }
        emptyList()
    }

    /** the files are lost for [account]: they never reach the server */
    suspend fun discard(account: String) {
        withContext(Dispatchers.IO) {
            val config = backend() ?: return@withContext
            val owner = owners.of(config.id, config.serverConfig ?: return@withContext).owner
            // never the own files: those have their own discard, which also cancels on the server
            if (account == owner.account) return@withContext
            wikiScope.discardOtherAccountFiles(config.id, owner.origin, account)
        }
        discarded.tryEmit(Unit)
    }
}
