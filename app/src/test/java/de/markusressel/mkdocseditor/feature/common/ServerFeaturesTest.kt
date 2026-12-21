package de.markusressel.mkdocseditor.feature.common

import de.markusressel.mkdocseditor.auth.FakeAuthApi
import de.markusressel.mkdocseditor.auth.InMemoryTokenStore
import de.markusressel.mkdocseditor.auth.api.ServerInfo
import de.markusressel.mkdocseditor.auth.domain.AuthRepository
import de.markusressel.mkdocseditor.feature.auth.FakeAuthBackends
import de.markusressel.mkdocseditor.feature.auth.backendConfig
import de.markusressel.mkdocseditor.feature.common.data.FillMissingWebClientUrlsUseCase
import de.markusressel.mkdocseditor.feature.common.data.ServerFeatures
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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

    @Test
    fun `a web client that is no http address is not stored`() = runTest {
        val backends = FakeAuthBackends(backendConfig(1).copy(webClientUrl = "https://wiki.example.com/")).apply { selectedId = 1 }

        features(backends, ServerInfo(webClientUrl = "javascript:alert(1)")).has("anything")
        features(backends, ServerInfo(webClientUrl = "wiki.example.org")).has("anything")

        assertEquals("https://wiki.example.com/", backends.get(1)?.webClientUrl)
    }

    @Test
    fun `the features are kept even if the web client can't be stored`() = runTest {
        val backends = FakeAuthBackends(backendConfig(1)).apply { selectedId = 1; failWebClientWrites = true }
        val features = features(backends, ServerInfo(webClientUrl = "https://wiki.example.com/", features = listOf("history")))

        assertTrue(features.has("history"))
    }

    @Test
    fun `servers without a web client are asked for theirs, the others are not`() = runTest {
        val backends = FakeAuthBackends(
            backendConfig(1),
            backendConfig(2, domain = "work.example.com").copy(webClientUrl = "https://work.example.com/"),
        )
        val asked = mutableListOf<String>()
        val repository = AuthRepository(
            InMemoryTokenStore(),
            { url -> FakeAuthApi().apply { onServerInfo = { asked += url; ServerInfo(webClientUrl = "https://wiki.example.com/") } } },
            deviceName = "Pixel 8",
        )

        FillMissingWebClientUrlsUseCase(backends, repository)()

        assertEquals("https://wiki.example.com/", backends.get(1)?.webClientUrl)
        assertEquals("https://work.example.com/", backends.get(2)?.webClientUrl)
        assertEquals(1, asked.size)
    }
}
