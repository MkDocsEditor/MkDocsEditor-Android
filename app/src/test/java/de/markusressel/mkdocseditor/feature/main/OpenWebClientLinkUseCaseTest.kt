package de.markusressel.mkdocseditor.feature.main

import de.markusressel.mkdocseditor.feature.auth.FakeAuthBackends
import de.markusressel.mkdocseditor.feature.auth.backendConfig
import de.markusressel.mkdocseditor.feature.common.data.WebClientLinks
import de.markusressel.mkdocseditor.feature.main.data.MainNavigationRequests
import de.markusressel.mkdocseditor.feature.main.domain.OpenWebClientLinkUseCase
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OpenWebClientLinkUseCaseTest {

    private val home = backendConfig(1, name = "Home").copy(webClientUrl = "https://wiki.example.com/")
    private val work = backendConfig(2, name = "Work", domain = "work.example.com").copy(webClientUrl = "https://work.example.com/")
    private val navigation = MainNavigationRequests()

    private fun link(text: String) = requireNotNull(WebClientLinks.parse(text))

    @Test
    fun `a page link opens the page on the server of its web client`() = runTest {
        val backends = FakeAuthBackends(home, work).apply { selectedId = work.id }

        OpenWebClientLinkUseCase(backends, navigation)(link("https://wiki.example.com/document/d1"))

        assertEquals(home.id, backends.selectedId)
        assertEquals("d1", navigation.documentToOpen.value?.documentId)
    }

    @Test
    fun `a link into an unknown web client opens on the selected server`() = runTest {
        val backends = FakeAuthBackends(home, backendConfig(3, name = "Old")).apply { selectedId = 3 }

        OpenWebClientLinkUseCase(backends, navigation)(link("https://elsewhere.example.com/resource/r1"))

        assertEquals(3L, backends.selectedId)
        assertEquals("r1", navigation.resourceToOpen.value?.resourceId)
    }

    @Test
    fun `a folder link shows the folder, and nothing opens without a server`() = runTest {
        val backends = FakeAuthBackends(home)
        OpenWebClientLinkUseCase(backends, navigation)(link("https://wiki.example.com/section/s1"))
        assertEquals("s1", navigation.sectionToShow.value)

        val none = MainNavigationRequests()
        assertFalse(OpenWebClientLinkUseCase(FakeAuthBackends(), none)(link("https://wiki.example.com/document/d1")))
        assertNull(none.documentToOpen.value)
    }

    @Test
    fun `an id the server does not have opens like any other, and the editor says it is not there`() = runTest {
        val backends = FakeAuthBackends(home).apply { selectedId = home.id }

        assertTrue(OpenWebClientLinkUseCase(backends, navigation)(link("https://wiki.example.com/document/no-such-page")))

        assertEquals("no-such-page", navigation.documentToOpen.value?.documentId)
    }
}
