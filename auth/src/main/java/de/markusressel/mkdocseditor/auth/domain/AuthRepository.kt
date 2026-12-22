package de.markusressel.mkdocseditor.auth.domain

import de.markusressel.mkdocseditor.auth.api.AccountRole
import de.markusressel.mkdocseditor.auth.api.AuthApi
import de.markusressel.mkdocseditor.auth.api.AuthApiException
import de.markusressel.mkdocseditor.auth.api.AuthApiFactory
import de.markusressel.mkdocseditor.auth.api.AuthStatus
import de.markusressel.mkdocseditor.auth.api.ServerInfo
import de.markusressel.mkdocseditor.auth.link.ConnectPayload
import de.markusressel.mkdocseditor.auth.api.LinkInfo
import de.markusressel.mkdocseditor.auth.api.LoginResponse
import de.markusressel.mkdocseditor.auth.api.PasskeyCeremony
import de.markusressel.mkdocseditor.auth.api.UserInfo
import de.markusressel.mkdocseditor.auth.link.AuthLink
import de.markusressel.mkdocseditor.auth.token.AccountRoleStore
import de.markusressel.mkdocseditor.auth.token.AuthSession
import de.markusressel.mkdocseditor.auth.token.MemoryKeyValueStore
import de.markusressel.mkdocseditor.auth.token.TokenStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import timber.log.Timber
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A backend as the auth layer sees it
 *
 * @param id the id of the backend config, the key of its session
 * @param baseUrl the URL of the backend API
 */
data class BackendRef(
    val id: Long,
    val baseUrl: String,
)

enum class SecondFactorMethod(val apiName: String) {
    Totp("totp"),
    RecoveryCode("recovery-code"),
    Passkey("passkey");

    companion object {
        fun fromApi(names: List<String>): Set<SecondFactorMethod> =
            names.mapNotNull { name -> entries.firstOrNull { it.apiName == name } }.toSet()
    }
}

sealed interface LoginOutcome {
    /**
     * The session is stored
     *
     * @param secondFactorSetupRequired the server requires a second factor before anything else works
     */
    data class SignedIn(
        val user: UserInfo?,
        val secondFactorSetupRequired: Boolean,
    ) : LoginOutcome

    /**
     * The password was right, a second factor must follow
     */
    data class SecondFactorRequired(
        val challenge: String,
        val methods: Set<SecondFactorMethod>,
        val expiresAt: Instant?,
    ) : LoginOutcome {
        override fun toString() = "SecondFactorRequired(methods=$methods, expiresAt=$expiresAt)"
    }
}

/**
 * There is no session for this backend, the user must sign in
 */
class NotSignedInException(val backendId: Long) : IOException("not signed in")

/**
 * Signs in to backends and keeps their sessions, see docs/auth.md of MkDocsEditor-Backend.
 *
 * Sessions are stored per backend config in the [TokenStore]. When the server says a
 * session is not valid anymore, it is dropped and [sessionEnded] emits the backend id,
 * so the UI can show the login. Local data (offline copies, unsynced edits) is never
 * touched here.
 *
 * @param deviceName sent at login, so the session list on the server shows this device, and with uploads
 * @param roleStore the last known role of each signed-in account
 */
class AuthRepository(
    private val tokenStore: TokenStore,
    private val apiFactory: AuthApiFactory,
    val deviceName: String,
    private val clock: () -> Instant = Instant::now,
    private val roleStore: AccountRoleStore = AccountRoleStore(MemoryKeyValueStore()),
) {

    private val apis = mutableMapOf<String, AuthApi>()

    private val beforeSignOut = CopyOnWriteArrayList<suspend (BackendRef) -> Unit>()

    private val _sessionEnded = MutableSharedFlow<Long>(
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * Emits the backend id whenever its session ended unexpectedly (expired, revoked)
     */
    val sessionEnded: Flow<Long> = _sessionEnded.asSharedFlow()

    /**
     * Emits the backend id whenever its session was stored or removed
     */
    val sessionChanges: Flow<Long> = tokenStore.changes

    private val _loginRequired = MutableStateFlow<Set<Long>>(emptySet())

    /**
     * Backends whose server answered "unauthenticated" since the last successful sign-in
     */
    val loginRequired: StateFlow<Set<Long>> = _loginRequired.asStateFlow()

    @Synchronized
    fun api(backend: BackendRef): AuthApi = apis.getOrPut(backend.baseUrl) { apiFactory.create(backend.baseUrl) }

    /**
     * @return the stored, unexpired session of the backend
     */
    fun session(backendId: Long): AuthSession? {
        val session = tokenStore.get(backendId) ?: return null
        if (session.isExpired(clock())) {
            Timber.i("Session of backend $backendId expired")
            tokenStore.remove(backendId)
            return null
        }
        return session
    }

    /**
     * @return the bearer token of the backend, or null when signed out
     */
    fun token(backendId: Long): String? = session(backendId)?.token

    fun isSignedIn(backendId: Long): Boolean = session(backendId) != null

    /**
     * @return the last known role of the signed-in account, see [AccountRole], null when signed out or unknown
     */
    fun role(backendId: Long): String? {
        val session = session(backendId) ?: return null
        return roleStore.get(backendId, session.username)
    }

    /**
     * Asks the server for the role of the signed-in account and remembers it
     *
     * @throws NotSignedInException without session
     */
    suspend fun refreshRole(backend: BackendRef): String {
        val session = session(backend.id) ?: throw NotSignedInException(backend.id)
        val role = authenticated(backend) { account(it).role }
        // the account may have changed while the server answered
        if (session(backend.id)?.username == session.username) roleStore.put(backend.id, session.username, role)
        return role
    }

    /**
     * Called when the server rejected the session (HTTP 401 `unauthenticated`, websocket close 4001)
     *
     * @param token what the server rejected, null when nothing was sent. The answer can be late: a session stored
     * meanwhile, of another account or a newer one of the same, stays.
     */
    fun onUnauthenticated(backendId: Long, token: String?) {
        val stored = tokenStore.get(backendId)
        if (stored != null && stored.token != token) {
            Timber.i("The server of backend $backendId rejected a session that was replaced meanwhile")
            return
        }
        _loginRequired.update { it + backendId }
        if (stored != null) {
            Timber.i("Session of backend $backendId was rejected by the server")
            tokenStore.remove(backendId)
            _sessionEnded.tryEmit(backendId)
        }
    }

    suspend fun status(backend: BackendRef): AuthStatus = api(backend).status()

    suspend fun serverInfo(backend: BackendRef): ServerInfo = api(backend).serverInfo()

    /**
     * Signs in with the token of a connect link (device pairing)
     */
    suspend fun redeemDeviceLink(backend: BackendRef, payload: ConnectPayload): LoginOutcome = handleLogin(
        backend,
        api(backend).redeemDeviceLink(payload.token, payload.username, deviceName),
    )

    suspend fun login(backend: BackendRef, username: String, password: String): LoginOutcome =
        handleLogin(backend, api(backend).login(username.trim(), password, deviceName))

    suspend fun submitTotpCode(backend: BackendRef, challenge: String, code: String): LoginOutcome =
        handleLogin(backend, api(backend).secondFactor(challenge, code = code.filter(Char::isDigit), deviceName = deviceName))

    suspend fun submitRecoveryCode(backend: BackendRef, challenge: String, recoveryCode: String): LoginOutcome =
        handleLogin(
            backend,
            api(backend).secondFactor(challenge, recoveryCode = recoveryCode.trim(), deviceName = deviceName)
        )

    /**
     * @param challenge the login challenge when the passkey is the second factor, null for a passkey login
     */
    suspend fun beginPasskeyLogin(backend: BackendRef, challenge: String? = null): PasskeyCeremony =
        api(backend).beginPasskeyLogin(challenge)

    suspend fun finishPasskeyLogin(backend: BackendRef, ceremonyId: String, credentialJson: String): LoginOutcome =
        handleLogin(backend, api(backend).finishPasskeyLogin(ceremonyId, credentialJson, deviceName))

    suspend fun inspectLink(backend: BackendRef, link: AuthLink): LinkInfo = api(backend).inspectLink(link.token)

    /**
     * Creates the account of a setup or invite link (with [username]), or sets the new password of a reset link
     */
    suspend fun redeemLinkWithPassword(
        backend: BackendRef,
        link: AuthLink,
        username: String?,
        displayName: String?,
        password: String,
    ): LoginOutcome = handleLogin(
        backend,
        api(backend).redeemLink(
            link.token,
            username = username?.trim(),
            displayName = displayName?.trim()?.ifBlank { null },
            password = password,
            deviceName = deviceName,
        )
    )

    suspend fun beginLinkPasskey(
        backend: BackendRef,
        link: AuthLink,
        username: String?,
        displayName: String?,
    ): PasskeyCeremony = api(backend).beginLinkPasskey(
        link.token,
        username = username?.trim(),
        displayName = displayName?.trim()?.ifBlank { null },
    )

    suspend fun finishLinkPasskey(
        backend: BackendRef,
        ceremonyId: String,
        credentialJson: String,
        passkeyName: String?,
    ): LoginOutcome = handleLogin(
        backend,
        api(backend).finishLinkPasskey(ceremonyId, credentialJson, passkeyName, deviceName)
    )

    /**
     * Runs [action] in [signOut] while the session is still valid, for what has to end on the server with it
     */
    fun doBeforeSignOut(action: suspend (backend: BackendRef) -> Unit) {
        beforeSignOut += action
    }

    /**
     * Ends the session on the server (best effort) and forgets it locally
     */
    suspend fun signOut(backend: BackendRef) {
        val token = tokenStore.get(backend.id)?.token
        if (token != null) {
            beforeSignOut.forEach { action ->
                try {
                    action(backend)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // signing out must not fail because of it
                    Timber.w(e, "A step before signing out failed")
                }
            }
        }
        tokenStore.remove(backend.id)
        roleStore.remove(backend.id)
        if (token != null) {
            try {
                api(backend).logout(token)
            } catch (e: Exception) {
                // the local session is gone anyway, the server session expires on its own
                Timber.w(e, "Logout request failed")
            }
        }
    }

    /**
     * Forgets the local session without asking the server, for example when the backend config is deleted
     */
    fun forget(backendId: Long) {
        tokenStore.remove(backendId)
        roleStore.remove(backendId)
    }

    /**
     * Runs an authenticated call with the session of the backend. A rejected session is dropped.
     *
     * @throws NotSignedInException without session
     */
    suspend fun <T> authenticated(backend: BackendRef, block: suspend AuthApi.(token: String) -> T): T {
        val token = token(backend.id) ?: throw NotSignedInException(backend.id)
        try {
            return api(backend).block(token)
        } catch (e: AuthApiException) {
            if (e.isUnauthenticated) {
                onUnauthenticated(backend.id, token)
            }
            throw e
        }
    }

    private fun handleLogin(backend: BackendRef, response: LoginResponse): LoginOutcome {
        return when (response.status) {
            STATUS_SECOND_FACTOR_REQUIRED -> LoginOutcome.SecondFactorRequired(
                challenge = requireNotNull(response.challenge) { "challenge missing" },
                methods = SecondFactorMethod.fromApi(response.methods),
                expiresAt = response.expiresAt,
            )

            else -> {
                val token = response.token
                    ?: throw IOException("the server did not return a bearer token (status ${response.status})")
                _loginRequired.update { it - backend.id }
                val username = response.user?.username.orEmpty()
                // before the session, so whoever reacts to the new session finds the role
                val role = response.user?.role
                if (role != null) roleStore.put(backend.id, username, role) else roleStore.remove(backend.id)
                tokenStore.put(
                    backend.id,
                    AuthSession(
                        token = token,
                        expiresAt = response.session?.expiresAt,
                        username = username,
                    )
                )
                LoginOutcome.SignedIn(
                    user = response.user,
                    secondFactorSetupRequired = response.user?.secondFactorSetupRequired == true,
                )
            }
        }
    }

    companion object {
        const val STATUS_SECOND_FACTOR_REQUIRED = "second-factor-required"
    }
}
