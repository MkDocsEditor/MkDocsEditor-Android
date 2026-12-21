package de.markusressel.mkdocseditor.feature.common

import de.markusressel.mkdocseditor.auth.FakeAuthApi
import de.markusressel.mkdocseditor.auth.InMemoryTokenStore
import de.markusressel.mkdocseditor.auth.api.ServerInfo
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.feature.auth.FakeAuthBackends
import de.markusressel.mkdocseditor.feature.auth.backendConfig
import de.markusressel.mkdocseditor.feature.common.data.ServerFeatures
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class ServerFeaturesTest {

    private fun features(backends: FakeAuthBackends, info: ServerInfo) = ServerFeatures(
        backends,
        AuthRepository(InMemoryTokenStore(), { FakeAuthApi().apply { onServerInfo = { info } } }, deviceName = "Pixel 8"),
    )

    @Test
    fun `the web client the server names is stored with it, for links when offline`() = runTest {
        val backends = FakeAuthBackends(backendConfig(1).copy(webClientUrl = "https://old.example.com/")).apply { selectedId = 1 }

        features(backends, ServerInfo(webClientUrl = "https://wiki.example.com/")).has("anything")

        assertEquals("https://wiki.example.com/", backends.get(1)?.webClientUrl)
    }

    @Test
    fun `a server that does not know its web client keeps the one found at onboarding`() = runTest {
        val backends = FakeAuthBackends(backendConfig(1).copy(webClientUrl = "https://wiki.example.com/")).apply { selectedId = 1 }

        features(backends, ServerInfo(webClientUrl = null)).has("anything")

        assertEquals("https://wiki.example.com/", backends.get(1)?.webClientUrl)
    }
}
