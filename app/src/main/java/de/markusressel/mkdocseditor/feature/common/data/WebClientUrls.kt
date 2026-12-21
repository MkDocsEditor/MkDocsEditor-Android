package de.markusressel.mkdocseditor.feature.common.data

import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.feature.auth.common.data.AuthBackends
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.toBackendRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/**
 * Stores the web client a server names in `GET /server-info/`, off the main thread. A server that names none, or no
 * usable web address, keeps the one it has (from onboarding). Never throws: a failed write is only logged.
 */
internal suspend fun AuthBackends.storeWebClientUrl(backendId: Long, reported: String?) {
    if (reported.isNullOrBlank()) return
    val url = WebClientLinks.webClientUrlOrNull(reported) ?: run {
        Timber.w("Server $backendId names a web client that is no http(s) address: $reported")
        return
    }
    try {
        withContext(Dispatchers.IO) { setWebClientUrl(backendId, url) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e, "Could not store the web client of server $backendId")
    }
}

/**
 * Asks the servers without a stored web client for theirs: after the upgrade that added it, it is only known for a
 * server once it was selected. Runs at the start of the app; a server that can't be reached is asked next time.
 */
internal class FillMissingWebClientUrlsUseCase @Inject constructor(
    private val backends: AuthBackends,
    private val authRepository: AuthRepository,
) {
    suspend operator fun invoke() {
        val missing = try {
            backends.all().filter { it.webClientUrl == null }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Could not read the servers")
            return
        }
        missing.forEach { config ->
            val backend = config.toBackendRef() ?: return@forEach
            val info = try {
                authRepository.serverInfo(backend)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Could not ask server ${config.id} for its web client")
                return@forEach
            }
            backends.storeWebClientUrl(config.id, info.webClientUrl)
        }
    }
}
