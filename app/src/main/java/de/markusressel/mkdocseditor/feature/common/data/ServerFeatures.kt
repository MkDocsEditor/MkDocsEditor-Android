package de.markusressel.mkdocseditor.feature.common.data

import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.feature.auth.common.data.AuthBackends
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.toBackendRef
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The optional API features of the selected server (`features` of `GET /server-info/`, see `ServerFeature`), and its
 * upload limit. The answer is kept for the app's lifetime, so a page opened offline still shows what the server had
 * once it was reached. The web client it names is stored with the server, for links into it also after a restart
 * offline.
 */
@Singleton
internal class ServerFeatures @Inject constructor(
    private val backends: AuthBackends,
    private val authRepository: AuthRepository,
) {
    private data class Known(val features: Set<String>, val maxUploadBytes: Long?)

    private val known = ConcurrentHashMap<String, Known>()

    /** false while the server can't be asked and has not been before */
    suspend fun has(feature: String): Boolean = feature in (known()?.features ?: emptySet())

    /** the largest file the server takes; null while it can't be asked, or if it does not say */
    suspend fun maxUploadBytes(): Long? = known()?.maxUploadBytes

    private suspend fun known(): Known? {
        val backend = backends.selected()?.toBackendRef() ?: return null
        known[backend.baseUrl]?.let { return it }
        return try {
            val info = authRepository.serverInfo(backend)
            // a server that does not know its web client keeps the one found at onboarding
            info.webClientUrl?.takeIf { it.isNotBlank() }?.let { backends.setWebClientUrl(backend.id, it) }
            Known(info.features.toSet(), info.maxUploadBytes?.takeIf { it > 0 }).also { known[backend.baseUrl] = it }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Could not read the server features")
            null
        }
    }
}
