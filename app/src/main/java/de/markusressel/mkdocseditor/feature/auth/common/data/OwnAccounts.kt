package de.markusressel.mkdocseditor.feature.auth.common.data

import de.markusressel.mkdocseditor.auth.api.AccountInfo
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.feature.backendconfig.common.data.toBackendRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The account the user is signed in with, per backend, for the profile button and "People". It is asked for once per
 * session; the profile page keeps it up to date when the user changes the name, the color or the picture.
 */
@Singleton
internal class OwnAccounts @Inject constructor(
    private val backends: AuthBackends,
    private val authRepository: AuthRepository,
) {
    private val accounts = MutableStateFlow(emptyMap<Long, AccountInfo>())

    /** the known own account on [backendId], null until [load] found it or while signed out */
    fun of(backendId: Long): Flow<AccountInfo?> = accounts.map { it[backendId] }.distinctUntilChanged()

    /**
     * @return the own account on [backendId], from the server if it is not known for the current session yet; null when
     * signed out or offline
     */
    suspend fun load(backendId: Long): AccountInfo? {
        val session = authRepository.session(backendId)
        if (session == null) {
            forget(backendId)
            return null
        }
        // signing in as someone else changes it
        accounts.value[backendId]?.takeIf { it.username == session.username }?.let { return it }
        val backend = backends.get(backendId)?.toBackendRef() ?: return null
        return try {
            authRepository.authenticated(backend) { account(it) }.also { remember(backendId, it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Could not load the own account")
            null
        }
    }

    fun remember(backendId: Long, account: AccountInfo) = accounts.update { it + (backendId to account) }

    fun forget(backendId: Long) = accounts.update { it - backendId }
}
