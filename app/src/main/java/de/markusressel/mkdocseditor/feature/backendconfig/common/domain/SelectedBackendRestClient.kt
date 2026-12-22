package de.markusressel.mkdocseditor.feature.backendconfig.common.domain

import com.github.ajalt.timberkt.Timber
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.auth.token.AuthSession
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.BackendConfig
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.baseUrl
import de.markusressel.mkdocseditor.feature.uploads.domain.BoundWikis
import de.markusressel.mkdocsrestclient.AuthorizationProvider
import de.markusressel.mkdocsrestclient.BackendNotConfiguredException
import de.markusressel.mkdocsrestclient.IMkDocsRestClient
import de.markusressel.mkdocsrestclient.MkDocsRestClient
import de.markusressel.mkdocsrestclient.RequestManager
import de.markusressel.mkdocsrestclient.RequestTarget
import de.markusressel.mkdocsrestclient.SignedOutException

/**
 * The REST client of the whole app. It reads the selected backend once for every request (on the
 * thread of the request, startup reads nothing), so there is nothing a screen or a worker has
 * to apply first, and a selected or edited backend counts from the next request on. Without a
 * selected backend, requests fail with a BackendNotConfiguredException.
 *
 * Only for a single request whose answer is shown and nowhere stored. Whatever does more after the answer, another
 * request or a change of the data on the device, takes the client and the data of one wiki together from `BoundWikis`.
 *
 * @param selectedBackend reads the selected backend from the database
 */
internal fun createSelectedBackendRestClient(
    selectedBackend: () -> BackendConfig?,
    authRepository: AuthRepository,
): MkDocsRestClient = MkDocsRestClient(
    requestManager = RequestManager {
        val backend = try {
            selectedBackend()
        } catch (ex: Exception) {
            Timber.e(ex) { "Could not read the selected backend" }
            null
        }
        requestTarget(backend, backend?.let { authRepository.token(it.id) }, authRepository)
    },
)

/**
 * A REST client that stays with one server and account, for work that goes on after the user selected another one: its
 * requests never go to the other server, nor with the session of another account on the same server. After the account
 * signed out on this device they fail with a [SignedOutException] and are not sent.
 *
 * @param session the one of now, null when signed out: requests then go without one until the account signs in
 * @param account the username, empty for whoever is signed in, see [AccountAuthorization]
 */
internal fun createBoundRestClient(
    backend: BackendConfig,
    session: AuthSession?,
    account: String,
    authRepository: AuthRepository,
): MkDocsRestClient = MkDocsRestClient(
    requestManager = RequestManager {
        // read again: the account may have signed in again meanwhile, or signed out
        val stored = authRepository.session(backend.id)
        val token = when {
            stored != null && (account.isEmpty() || stored.username == account) -> stored.token
            stored == null && session == null -> null
            else -> throw SignedOutException()
        }
        requestTarget(backend, token, authRepository)
    },
)

private fun requestTarget(backend: BackendConfig?, token: String?, authRepository: AuthRepository): RequestTarget {
    val server = backend?.serverConfig ?: throw BackendNotConfiguredException()
    return RequestTarget(
        baseUrl = server.baseUrl,
        authorization = token?.let { AuthorizationProvider.bearer { it }.authorization() },
        onUnauthorized = { authRepository.onUnauthenticated(backend.id, token) },
    )
}

/** Makes the REST client of one server and account, see [createBoundRestClient] */
internal fun interface BoundRestClients {
    fun of(backend: BackendConfig, session: AuthSession?, account: String): IMkDocsRestClient
}

/**
 * The clients of [createBoundRestClient], which log their requests while the debug setting says so. Asked for each
 * client: the setting can change while the app runs, and work that is bound to a wiki makes its client when it starts.
 */
internal class LoggingBoundRestClients(
    private val authRepository: AuthRepository,
    private val logRequests: () -> Boolean,
) : BoundRestClients {
    override fun of(backend: BackendConfig, session: AuthSession?, account: String): IMkDocsRestClient =
        createBoundRestClient(backend, session, account, authRepository).also { if (logRequests()) it.enableLogging() }
}
