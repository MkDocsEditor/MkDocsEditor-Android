package de.markusressel.mkdocseditor.feature.auth.common

import de.markusressel.mkdocseditor.auth.FakeAuthApi
import de.markusressel.mkdocseditor.auth.InMemoryTokenStore
import de.markusressel.mkdocseditor.auth.api.AccountInfo
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.auth.token.AuthSession
import de.markusressel.mkdocseditor.feature.auth.FakeAuthBackends
import de.markusressel.mkdocseditor.feature.auth.backendConfig
import de.markusressel.mkdocseditor.feature.auth.common.data.OwnAccounts
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OwnAccountsTest {

    private val api = FakeAuthApi()
    private val store = InMemoryTokenStore()
    private val ownAccounts = OwnAccounts(FakeAuthBackends(backendConfig(1)), AuthRepository(store, { api }, deviceName = "Pixel 8"))

    private fun account(username: String) = AccountInfo(id = "id-$username", username = username, displayName = username, role = "editor")

    private fun accountCalls() = api.calls.count { it.startsWith("account:") }

    @Test
    fun `the own account is asked for once per session`() = runTest {
        store.put(1, AuthSession("token", expiresAt = null, username = "markus"))
        api.onAccount = { account("markus") }

        assertEquals("markus", ownAccounts.load(1)?.username)
        assertEquals("markus", ownAccounts.load(1)?.username)
        assertEquals(1, accountCalls())
        assertEquals("markus", ownAccounts.of(1).first()?.username)
    }

    @Test
    fun `signing in as someone else loads the account again, and signed out there is none`() = runTest {
        store.put(1, AuthSession("token", expiresAt = null, username = "markus"))
        api.onAccount = { account("markus") }
        ownAccounts.load(1)

        store.put(1, AuthSession("token2", expiresAt = null, username = "anna"))
        api.onAccount = { account("anna") }
        assertEquals("anna", ownAccounts.load(1)?.username)

        store.remove(1)
        assertNull(ownAccounts.load(1))
        assertNull(ownAccounts.of(1).first())
    }
}
