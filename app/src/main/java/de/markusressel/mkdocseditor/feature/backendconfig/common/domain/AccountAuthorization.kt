package de.markusressel.mkdocseditor.feature.backendconfig.common.domain

import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocsrestclient.AuthorizationProvider

/**
 * The session of one account on one server, for a websocket that connects again and again: it never uses the session of
 * another account that signed in there meanwhile, and a late refusal never ends a session it did not use.
 *
 * @param account the username, empty for whoever is signed in: data that belongs to nobody yet goes to the first account
 * that signs in, see `ScopeDirectories`
 */
internal class AccountAuthorization(
    private val authRepository: AuthRepository,
    private val backendId: Long,
    private val account: String,
) : AuthorizationProvider {
    @Volatile
    private var sent: String? = null

    val isSignedIn: Boolean get() = token() != null

    override fun authorization(): String? {
        val token = token()
        sent = token
        return AuthorizationProvider.bearer { token }.authorization()
    }

    /** the server refused the session of the last connection */
    fun onRefused() = authRepository.onUnauthenticated(backendId, sent)

    private fun token(): String? = authRepository.session(backendId)?.takeIf { account.isEmpty() || it.username == account }?.token
}
