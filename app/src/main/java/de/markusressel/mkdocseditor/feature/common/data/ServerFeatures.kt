package de.markusressel.mkdocseditor.feature.common.data

import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.feature.auth.common.data.AuthBackends
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.BackendConfig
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
    suspend fun has(feature: String): Boolean = has(feature, backends.selected())

    /** see [has], for work that stays with its server when another one is selected */
    suspend fun has(feature: String, backend: BackendConfig?): Boolean = feature in (known(backend)?.features ?: emptySet())

    /** the largest file [backend] takes; null while it can't be asked, or if it does not say */
    suspend fun maxUploadBytes(backend: BackendConfig): Long? = known(backend)?.maxUploadBytes

    private suspend fun known(config: BackendConfig?): Known? {
        val backend = config?.toBackendRef() ?: return null
        known[backend.baseUrl]?.let { return it }
        return try {
            val info = authRepository.serverInfo(backend)
            val result = Known(info.features.toSet(), info.maxUploadBytes?.takeIf { it > 0 }).also { known[backend.baseUrl] = it }
            backends.storeWebClientUrl(backend.id, info.webClientUrl)
            result
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Could not read the server features")
            null
        }
    }
}
